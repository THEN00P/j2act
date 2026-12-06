package j2act;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Where blocking work runs (ADR 0037): async(...) bodies, action bodies and transfers. It shares the executor with the
 * lanes, which have to run where the container's context is, so it may use only part of it, and the rest is always
 * there for rendering and stores. Within that part, each tab or store gets its turn: one user's slow database calls
 * wait behind each other, not in front of everyone else's. Work started from inside work runs at once, so a load that
 * waits for a load it started never waits for a turn its own wait holds; and work that waited half a second starts
 * whatever the limits say, so a body blocked on work queued behind it can never hold everything up.
 */
final class Work {

  private static final ThreadLocal<Boolean> IN_WORK = new ThreadLocal<>();

  private final Executor executor;
  private final int max;
  private final int perOwner;
  private final J2Act engine;

  /** Each owner's queue and how many of its tasks run. Guarded by this. */
  private static final class Owner {
    final Object key;
    final ArrayDeque<Task> queue = new ArrayDeque<>();
    int running;

    Owner(Object key) {
      this.key = key;
    }
  }

  private static final class Task {
    final Runnable body;
    final Runnable rejected;
    final long queuedAt = System.nanoTime();

    Task(Runnable body, Runnable rejected) {
      this.body = body;
      this.rejected = rejected;
    }
  }

  /** How long work waits for its turn before it starts anyway. */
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
   * Runs body for owner, a tab, when its turn comes; rejected runs instead when the executor refuses it, so what
   * waits on body hears of it.
   */
  void execute(Object owner, Runnable body, Runnable rejected) {
    if (Boolean.TRUE.equals(IN_WORK.get())) {
      java.util.List<Started> now = new java.util.ArrayList<>();
      now.add(new Started(null, new Task(body, rejected)));
      submitAll(now);
      return;
    }
    java.util.List<Started> start = new java.util.ArrayList<>();
    synchronized (this) {
      Owner o = owners.computeIfAbsent(owner, Owner::new);
      o.queue.add(new Task(body, rejected));
      if (o.queue.size() == 1 && !turns.contains(o)) {
        turns.add(o);
      }
      startWhatFits(start);
      if (!o.queue.isEmpty()) {
        checkOverdueLater();
      }
    }
    submitAll(start);
  }

  /** A task counted as running, to hand to the executor once this is no longer held. */
  private static final class Started {
    final Owner owner;
    final Task task;

    Started(Owner owner, Task task) {
      this.owner = owner;
      this.task = task;
    }
  }

  /**
   * Not holding this: hands what was counted as running to the executor, no lock held across execute. What the executor
   * refuses gives its room back, which may start more, and hears of it: in a loop, so an executor refusing thousands of
   * tasks in a row neither overflows the stack nor loses a refusal.
   */
  private void submitAll(java.util.List<Started> start) {
    ArrayDeque<Started> todo = new ArrayDeque<>(start);
    while (!todo.isEmpty()) {
      Started s = todo.poll();
      RuntimeException refused = submit(s.owner, s.task);
      if (refused == null) {
        continue;
      }
      if (s.owner != null) {
        java.util.List<Started> more = new java.util.ArrayList<>();
        synchronized (this) {
          release(s.owner, more);
        }
        todo.addAll(more);
      }
      if (!(refused instanceof RejectedExecutionException)) {
        engine.log(System.Logger.Level.WARNING, "the executor failed to take blocking work", refused);
      }
      try {
        s.task.rejected.run();
      } catch (RuntimeException failure) {
        engine.log(System.Logger.Level.WARNING, "blocking work was refused by the executor", failure);
      }
    }
  }

  /** Whether a check for overdue work is scheduled: one at a time, however much waits. */
  private boolean overdueCheck;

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

  /** Starts what waited too long for its turn, over the limits if it has to. */
  private void startOverdue() {
    java.util.List<Started> start = new java.util.ArrayList<>();
    synchronized (this) {
      takeOverdue(start);
    }
    submitAll(start);
  }

  /** Holding this: counts what waited too long as running, into start. */
  private void takeOverdue(java.util.List<Started> start) {
    overdueCheck = false;
    long now = System.nanoTime();
    for (Owner o : new java.util.ArrayList<>(owners.values())) {
      while (!o.queue.isEmpty() && now - o.queue.peek().queuedAt >= OVERDUE_NANOS) {
        Task task = o.queue.poll();
        if (o.queue.isEmpty()) {
          turns.remove(o);
        }
        o.running++;
        running++;
        start.add(new Started(o, task));
      }
    }
    boolean waiting = false;
    for (Owner o : owners.values()) {
      waiting |= !o.queue.isEmpty();
    }
    if (waiting) {
      checkOverdueLater();
    }
  }

  /** Holding this: counts queued tasks as running while there is room, one owner's at a time, in turn, into start. */
  private void startWhatFits(java.util.List<Started> start) {
    int skipped = 0;
    while (running < max && !turns.isEmpty() && skipped < turns.size()) {
      Owner o = turns.poll();
      if (o.running >= perOwner) {
        turns.add(o);
        skipped++;
        continue;
      }
      skipped = 0;
      Task task = o.queue.poll();
      if (!o.queue.isEmpty()) {
        turns.add(o);
      }
      o.running++;
      running++;
      start.add(new Started(o, task));
    }
  }

  /** Hands task to the executor: null when it took it, else what it threw, a refusal or anything else it failed with. */
  private RuntimeException submit(Owner owner, Task task) {
    Runnable run = () -> {
      Boolean outer = IN_WORK.get();
      IN_WORK.set(Boolean.TRUE);
      try {
        task.body.run();
      } finally {
        if (outer == null) {
          IN_WORK.remove();
        }
        if (owner != null) {
          done(owner);
        }
      }
    };
    try {
      executor.execute(run);
      return null;
    } catch (RuntimeException e) {
      return e;
    }
  }

  /** Not holding this: one of owner's tasks ended; what waited for its room starts. */
  private void done(Owner owner) {
    java.util.List<Started> start = new java.util.ArrayList<>();
    synchronized (this) {
      release(owner, start);
    }
    submitAll(start);
  }

  /** Holding this: one of owner's tasks ended or never started; counts what may start in its room into start. */
  private void release(Owner owner, java.util.List<Started> start) {
    owner.running--;
    running--;
    if (owner.running == 0 && owner.queue.isEmpty()) {
      owners.remove(owner.key);
      turns.remove(owner);
    } else if (!owner.queue.isEmpty() && !turns.contains(owner)) {
      turns.add(owner);
    }
    startWhatFits(start);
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

  /** Three quarters of threads, at least 1, without overflowing for a pool of a billion threads. */
  static int threeQuarters(int threads) {
    return (int) Math.max(1, threads * 3L / 4);
  }
}
