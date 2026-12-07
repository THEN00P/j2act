package j2act;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Where blocking work runs (ADR 0037): async(...) bodies, action bodies and transfers. It shares the executor with the
 * lanes, which have to run where the container's context is, so it may use only part of it, and the rest is always
 * there for rendering and stores. Within that part, each tab or store gets its turn: one user's slow database calls
 * wait behind each other, not in front of everyone else's.
 *
 * <p>Work never waits for work that cannot start. Work started from inside work starts at once, over the limits, and
 * a body that waits for an async(...) that has not started yet runs it itself, on its own thread (Task.runHere), so a
 * chain of loads each waiting for the next needs no thread of the pool beyond its first. And when everything that
 * holds a limit is parked, as a body waiting for queued work is, the oldest task waiting half a second starts over that
 * limit, one per owner and check; tasks running, as in a call, are going on, and keep the rest of the pool for
 * rendering.
 */
final class Work {

  private static final ThreadLocal<Boolean> IN_WORK = new ThreadLocal<>();

  private final Executor executor;
  private final int max;
  private final int perOwner;
  private final J2Act engine;

  /** Each owner's queue and its tasks counted as running. Guarded by Work. */
  private static final class Owner {
    final Object key;
    final ArrayDeque<Task> queue = new ArrayDeque<>();
    final Set<Task> running = new LinkedHashSet<>();

    Owner(Object key) {
      this.key = key;
    }
  }

  /** One piece of blocking work: it runs once, on a pool thread or on a thread that waits for it (runHere). */
  final class Task {
    final Runnable body;
    final Runnable rejected;
    final long queuedAt = System.nanoTime();
    /** Taken by whoever runs the body or hears that it was refused: exactly one of them. */
    private final AtomicBoolean claimed = new AtomicBoolean();
    /** Its owner. Guarded by Work. */
    private Owner owner;
    /** Whether it counts as running, from its start until it ends or another thread ran it. Guarded by Work. */
    private boolean counted;
    /** The thread running its body, while one does. */
    private volatile Thread thread;

    Task(Owner owner, Runnable body, Runnable rejected) {
      this.owner = owner;
      this.body = body;
      this.rejected = rejected;
    }

    /**
     * Runs the body on this thread if nothing has started it, for a thread about to wait for it: what waits for work
     * that cannot get a thread does the work. False when it started or was refused elsewhere.
     */
    boolean runHere() {
      if (!claimed.compareAndSet(false, true)) {
        return false;
      }
      Runnable pause = afterClaim;
      if (pause != null) {
        pause.run();
      }
      List<Task> start = new ArrayList<>();
      synchronized (Work.this) {
        if (counted) {
          // Handed to the executor, which has not run it: its room goes back now, and the executor's run does nothing.
          release(this, start);
        } else {
          owner.queue.remove(this);
          forgetIfIdle(owner);
        }
      }
      submitAll(start);
      Ambient outer = Ambient.clear();
      boolean interrupted = Thread.interrupted();
      try {
        runBody(this);
      } finally {
        outer.restore();
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
      return true;
    }
  }

  /** What the thread a task runs on here carries for its own work, put aside while it runs another's (runHere). */
  private static final class Ambient {
    final Tab current;
    final Tab runningFor;
    final Tab loading;
    final Action.Call call;
    final Scope scope;

    private Ambient(Tab current, Tab runningFor, Tab loading, Action.Call call, Scope scope) {
      this.current = current;
      this.runningFor = runningFor;
      this.loading = loading;
      this.call = call;
      this.scope = scope;
    }

    static Ambient clear() {
      Ambient a = new Ambient(Tab.swapCurrent(null), Tab.RUNNING_FOR.get(), Tab.LOADING.get(), Action.Call.swap(null),
        Tracking.swapScope(null));
      Tab.RUNNING_FOR.remove();
      Tab.LOADING.remove();
      return a;
    }

    void restore() {
      Tab.swapCurrent(current);
      set(Tab.RUNNING_FOR, runningFor);
      set(Tab.LOADING, loading);
      Action.Call.swap(call);
      Tracking.swapScope(scope);
    }

    private static <T> void set(ThreadLocal<T> local, T value) {
      if (value == null) {
        local.remove();
      } else {
        local.set(value);
      }
    }
  }

  /** How long work waits for its turn before it may start over a limit that is held by parked tasks only. */
  private static final long OVERDUE_MILLIS = 500;
  private static final long OVERDUE_NANOS = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(OVERDUE_MILLIS);

  private final Map<Object, Owner> owners = new HashMap<>();
  /** Owners with work waiting, in turn order. Guarded by this. */
  private final ArrayDeque<Owner> turns = new ArrayDeque<>();
  private int running;

  Work(J2Act engine, Executor executor, int max, int perOwner) {
    this.engine = engine;
    this.executor = executor;
    this.max = Math.max(1, max);
    this.perOwner = Math.max(1, perOwner);
  }

  /**
   * Runs body for owner, a tab or a store's hub, when its turn comes; rejected runs instead when the executor refuses
   * it, so what waits on body hears of it. A thread that is going to wait for it can run it itself (Task.runHere).
   */
  Task execute(Object owner, Runnable body, Runnable rejected) {
    List<Task> start = new ArrayList<>();
    Task task;
    synchronized (this) {
      Owner o = owners.computeIfAbsent(owner, Owner::new);
      task = new Task(o, body, rejected);
      if (Boolean.TRUE.equals(IN_WORK.get())) {
        // Work its work waits for: it starts now, counted, so the owner's next turn waits for it too.
        count(task);
        start.add(task);
      } else {
        o.queue.add(task);
        if (!turns.contains(o)) {
          turns.add(o);
        }
        startWhatFits(start);
        if (!o.queue.isEmpty()) {
          checkOverdueLater();
        }
      }
    }
    submitAll(start);
    return task;
  }

  /** Holding this: task counts as running from now. */
  private void count(Task task) {
    task.counted = true;
    task.owner.running.add(task);
    running++;
  }

  /**
   * Not holding this: hands what was counted as running to the executor, no lock held across execute. What the executor
   * refuses gives its room back, which may start more, and hears of it, unless a thread waiting for it ran it: in a
   * loop, so an executor refusing thousands of tasks in a row neither overflows the stack nor loses a refusal.
   */
  private void submitAll(List<Task> start) {
    ArrayDeque<Task> todo = new ArrayDeque<>(start);
    while (!todo.isEmpty()) {
      Task task = todo.poll();
      RuntimeException refused = submit(task);
      if (refused == null) {
        continue;
      }
      List<Task> more = new ArrayList<>();
      synchronized (this) {
        if (task.counted) {
          release(task, more);
        }
      }
      todo.addAll(more);
      if (!task.claimed.compareAndSet(false, true)) {
        continue; // A thread waiting for it ran it.
      }
      if (!(refused instanceof RejectedExecutionException)) {
        engine.log(System.Logger.Level.WARNING, "the executor failed to take blocking work", refused);
      }
      try {
        task.rejected.run();
      } catch (RuntimeException failure) {
        engine.log(System.Logger.Level.WARNING, "blocking work was refused by the executor", failure);
      }
    }
  }

  /** Hands task to the executor: null when it took it, else what it threw, a refusal or anything else it failed with. */
  private RuntimeException submit(Task task) {
    Runnable run = () -> {
      try {
        if (task.claimed.compareAndSet(false, true)) {
          runBody(task);
        }
      } finally {
        done(task);
      }
    };
    try {
      executor.execute(run);
      return null;
    } catch (RuntimeException e) {
      return e;
    }
  }

  private static void runBody(Task task) {
    Boolean outer = IN_WORK.get();
    IN_WORK.set(Boolean.TRUE);
    task.thread = Thread.currentThread();
    try {
      task.body.run();
    } finally {
      task.thread = null;
      if (outer == null) {
        IN_WORK.remove();
      }
    }
  }

  /** Not holding this: a task the executor ran ended, or did nothing as another thread ran it; what waited may start. */
  private void done(Task task) {
    List<Task> start = new ArrayList<>();
    synchronized (this) {
      if (task.counted) {
        release(task, start);
      }
    }
    submitAll(start);
  }

  /** Holding this: task no longer counts as running; counts what may start in its room into start. */
  private void release(Task task, List<Task> start) {
    task.counted = false;
    Owner owner = task.owner;
    owner.running.remove(task);
    running--;
    if (!owner.queue.isEmpty() && !turns.contains(owner)) {
      turns.add(owner);
    }
    forgetIfIdle(owner);
    startWhatFits(start);
  }

  /**
   * Holding this: an owner with nothing running or waiting is forgotten, if it is still the one its key maps to: a task
   * that ran elsewhere can come back to an owner already forgotten and replaced by a new one, which is not idle.
   */
  private void forgetIfIdle(Owner owner) {
    if (owner.running.isEmpty() && owner.queue.isEmpty()) {
      owners.remove(owner.key, owner);
      turns.remove(owner);
    }
  }

  /** Holding this: counts queued tasks as running while there is room, one owner's at a time, in turn, into start. */
  private void startWhatFits(List<Task> start) {
    int skipped = 0;
    while (running < max && !turns.isEmpty() && skipped < turns.size()) {
      Owner o = turns.poll();
      if (o.queue.isEmpty()) {
        continue;
      }
      if (o.running.size() >= perOwner) {
        turns.add(o);
        skipped++;
        continue;
      }
      skipped = 0;
      Task task = o.queue.poll();
      if (!o.queue.isEmpty()) {
        turns.add(o);
      }
      count(task);
      start.add(task);
    }
  }

  /** Whether a check for overdue work is scheduled: one at a time, however much waits. */
  private boolean overdueCheck;

  /** Runs in runHere between its claim and its lock, for tests to stop it there; null otherwise. */
  static volatile Runnable afterClaim;

  /** Checks for overdue work scheduled: for tests. */
  static final java.util.concurrent.atomic.AtomicLong overdueChecks = new java.util.concurrent.atomic.AtomicLong();

  /** Holding this: schedules the check for overdue work, unless one is scheduled already. */
  private void checkOverdueLater() {
    if (!overdueCheck) {
      overdueCheck = true;
      overdueChecks.incrementAndGet();
      engine.afterMillis(OVERDUE_MILLIS, this::startOverdue);
    }
  }

  /** Starts the oldest task waiting too long whose limits are held by parked tasks only, over those limits. */
  private void startOverdue() {
    List<Task> start = new ArrayList<>();
    synchronized (this) {
      overdueCheck = false;
      takeOverdue(System.nanoTime(), start);
      boolean waiting = false;
      for (Owner o : owners.values()) {
        waiting |= !o.queue.isEmpty();
      }
      if (waiting) {
        checkOverdueLater();
      }
    }
    submitAll(start);
  }

  /**
   * Holding this: of the tasks at the heads of their owners' queues that waited too long, oldest first, counts each that
   * may go over its limits as running, into start: each limit it waits for, the app's and its owner's, is held by tasks
   * that are all parked, the way a body waiting for queued work is. What starts holds its limits until it runs and
   * parks too, so each check starts one task more per limit, and only while what holds it stays parked.
   */
  private void takeOverdue(long now, List<Task> start) {
    List<Owner> waiting = new ArrayList<>();
    for (Owner o : owners.values()) {
      if (!o.queue.isEmpty() && now - o.queue.peek().queuedAt >= OVERDUE_NANOS) {
        waiting.add(o);
      }
    }
    waiting.sort((a, b) -> Long.compare(a.queue.peek().queuedAt, b.queue.peek().queuedAt));
    Boolean allParked = null;
    for (Owner o : waiting) {
      if (o.running.size() >= perOwner && !parked(o.running)) {
        continue;
      }
      if (running >= max) {
        if (allParked == null) {
          List<Task> all = new ArrayList<>();
          for (Owner each : owners.values()) {
            all.addAll(each.running);
          }
          allParked = parked(all);
        }
        if (!allParked) {
          continue;
        }
      }
      Task task = o.queue.poll();
      if (o.queue.isEmpty()) {
        turns.remove(o);
      }
      count(task);
      start.add(task);
      // Not started yet, so neither limit it counts in is held by parked tasks only until it runs and parks too.
      allParked = Boolean.FALSE;
    }
  }

  /**
   * Whether every one of tasks runs on a thread that is parked: waiting for a future, a latch or a lock, with a deadline
   * or not, which may be work queued behind them. One not started yet, or running, as in a call to a database or a
   * service, is going on: work behind it waits for its turn, and the pool's other threads stay with rendering.
   */
  private static boolean parked(Iterable<Task> tasks) {
    boolean any = false;
    for (Task task : tasks) {
      Thread thread = task.thread;
      if (thread == null) {
        return false;
      }
      Thread.State state = thread.getState();
      if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING && state != Thread.State.BLOCKED) {
        return false;
      }
      any = true;
    }
    return any;
  }

  /** How many tasks may run at once, for tests. */
  int max() {
    return max;
  }

  /** How many tasks run now, for tests. */
  synchronized int running() {
    return running;
  }

  /**
   * How much of executor blocking work may use: three quarters of the threads a pool is sure to run (its core, or its
   * maximum when it hands tasks over and never queues them), so a quarter is always there for the lanes; 8 threads of
   * one whose size is not known, which an adapter or the application sets when it knows.
   */
  static int share(Executor executor) {
    if (executor instanceof java.util.concurrent.ThreadPoolExecutor) {
      java.util.concurrent.ThreadPoolExecutor pool = (java.util.concurrent.ThreadPoolExecutor) executor;
      // A pool starts threads past its core only when its queue refuses a task. A queue with room for any, bounded or
      // not, takes a render while blocking work holds every core thread, and that render waits: only the core threads
      // are sure to run. A SynchronousQueue holds nothing, so the pool grows to its maximum at once.
      int threads = pool.getQueue() instanceof java.util.concurrent.SynchronousQueue ? pool.getMaximumPoolSize()
        : pool.getCorePoolSize();
      return threeQuarters(threads);
    }
    if (executor instanceof java.util.concurrent.ForkJoinPool) {
      return threeQuarters(((java.util.concurrent.ForkJoinPool) executor).getParallelism());
    }
    return 8;
  }

  /**
   * Why j2act cannot use executor, or null: a pool whose rejection policy runs a task on its caller makes the caller
   * do it, and one that discards a task, or an older one, loses work nothing hears of. j2act needs a refusal it sees.
   */
  static String unusable(Executor executor) {
    if (!(executor instanceof java.util.concurrent.ThreadPoolExecutor)) {
      return null;
    }
    java.util.concurrent.RejectedExecutionHandler handler =
      ((java.util.concurrent.ThreadPoolExecutor) executor).getRejectedExecutionHandler();
    if (handler instanceof java.util.concurrent.ThreadPoolExecutor.AbortPolicy) {
      return null;
    }
    return "its rejection policy is " + handler.getClass().getName() + ", and j2act needs one that refuses a task"
      + " (AbortPolicy): running it on the caller makes j2act's own threads wait, and discarding loses work silently";
  }

  /** Three quarters of threads, at least 1, without overflowing for a pool of a billion threads. */
  static int threeQuarters(int threads) {
    return (int) Math.max(1, threads * 3L / 4);
  }
}
