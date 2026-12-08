package j2act;

import static j2act.Reactive.action;
import static j2act.Reactive.createSignal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import j2act.internal.json.Json;

/** ADR 0037: one user's blocking work neither starves rendering nor everyone else's work. */
class LoadIsolationTest {

  static final List<String> started = new CopyOnWriteArrayList<>();
  /** One latch per started run, in the order they started. */
  static final List<CountDownLatch> runs = new CopyOnWriteArrayList<>();

  static final class SlowPage extends LiveComponent<SlowPage> {
    @Override protected View setup() {
      var count = createSignal(0);
      String who = Reactive.queryParam("who");
      var slow = action(() -> {
        CountDownLatch mine = new CountDownLatch(1);
        synchronized (runs) {
          started.add(who);
          runs.add(mine);
        }
        mine.await(5, TimeUnit.SECONDS);
        return null;
      });
      return () -> T.page("s", T.div(
        T.span("count:" + count.get() + ";"),
        T.button("slow").onClick(e -> slow.run()),
        T.button("local").onClick(e -> count.update(n -> n + 1))));
    }
  }

  private static int acks;

  private static void click(BrowserStoreTest.Page page, String label) {
    page.engine.onMessage(page.conn, Json.object("type", "event", "id", "l" + (++acks), "handler",
      Harness.clickOn(page.html, label), "value", ""));
  }

  /**
   * A share given with an executor belongs to it: an adapter's unlimited share for its virtual threads does not carry
   * over to a pool a customizer hands over instead, the same executor handed over again keeps it, and an explicit
   * withBlockingWork wins over both.
   */
  @Test
  void aShareGivenWithAnExecutorStaysWithIt() {
    ExecutorService own = Executors.newCachedThreadPool();
    ExecutorService fixed = Executors.newFixedThreadPool(4);
    try {
      try (Harness h = new Harness(() -> new SlowPage(), b -> b.withExecutor(own, Integer.MAX_VALUE))) {
        assertEquals(Integer.MAX_VALUE, h.engine.work.max(), "the adapter's share");
      }
      try (Harness h = new Harness(() -> new SlowPage(), b -> b.withExecutor(own, Integer.MAX_VALUE).withExecutor(fixed))) {
        assertEquals(3, h.engine.work.max(), "the pool handed over instead gets three quarters of its four threads");
      }
      try (Harness h = new Harness(() -> new SlowPage(), b -> b.withExecutor(fixed, 2).withExecutor(fixed))) {
        assertEquals(2, h.engine.work.max(), "the same executor handed over again keeps its share");
      }
      try (Harness h = new Harness(() -> new SlowPage(),
          b -> b.withBlockingWork(2).withExecutor(own, Integer.MAX_VALUE))) {
        assertEquals(2, h.engine.work.max(), "the app's own setting wins");
      }
    } finally {
      own.shutdownNow();
      fixed.shutdownNow();
    }
  }

  /**
   * A pool starts threads past its core only when its queue refuses a task, so blocking work takes three quarters of the
   * core whatever the queue holds or can hold, and of the maximum only when the queue hands tasks over at once.
   */
  @Test
  void blockingWorkTakesItsShareOfTheThreadsAPoolIsSureToRun() throws Exception {
    java.util.concurrent.ThreadPoolExecutor unbounded = new java.util.concurrent.ThreadPoolExecutor(4, 64, 1,
      TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
    java.util.concurrent.ThreadPoolExecutor bounded = new java.util.concurrent.ThreadPoolExecutor(4, 64, 1,
      TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(100));
    java.util.concurrent.ThreadPoolExecutor handing = new java.util.concurrent.ThreadPoolExecutor(4, 64, 1,
      TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>());
    CountDownLatch hold = new CountDownLatch(1);
    try {
      assertEquals(3, Work.share(unbounded), "an unbounded queue");
      for (int i = 0; i < 5; i++) {
        unbounded.execute(() -> {
          try {
            hold.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
      }
      assertEquals(3, Work.share(unbounded), "an unbounded queue with a task waiting in it");
      assertEquals(3, Work.share(bounded), "a bounded queue: a render waits in it while the core threads are taken");
      assertEquals(48, Work.share(handing), "a queue that hands tasks over grows the pool to its maximum");
    } finally {
      hold.countDown();
      unbounded.shutdown();
      bounded.shutdown();
      handing.shutdown();
    }
  }

  /**
   * An executor that refuses task after task: each refusal gives its room back and starts the next, in a loop, so ten
   * thousand of them neither overflow the stack nor lose a refusal, and nothing stays counted as running.
   */
  @Test
  void refusalAfterRefusalLosesNoneAndLeavesNothingRunning() throws Exception {
    java.util.concurrent.atomic.AtomicBoolean took = new java.util.concurrent.atomic.AtomicBoolean();
    java.util.concurrent.Executor once = task -> {
      if (!took.compareAndSet(false, true)) {
        throw new java.util.concurrent.RejectedExecutionException("full");
      }
      Thread t = new Thread(task);
      t.setDaemon(true);
      t.start();
    };
    try (Harness h = new Harness(() -> new SlowPage())) {
      Work work = new Work(h.engine, once, 1, 1);
      CountDownLatch go = new CountDownLatch(1);
      CountDownLatch first = new CountDownLatch(1);
      work.execute("a", () -> {
        try {
          go.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        first.countDown();
      }, () -> { });
      int queued = 10_000;
      java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
      for (int i = 0; i < queued; i++) {
        work.execute("a", () -> { }, refused::incrementAndGet);
      }
      go.countDown();
      assertTrue(first.await(5, TimeUnit.SECONDS), "the first ran");
      Harness.eventually(() -> refused.get() == queued, "every refusal heard: " + refused.get());
      assertEquals(0, work.running(), "nothing counted as running");
    }
  }

  /** An executor failing with something other than a refusal, as Spring's does when an interrupted caller waited: it is one. */
  @Test
  void anyFailureToTakeWorkIsARefusal() {
    java.util.concurrent.Executor broken = task -> {
      throw new IllegalStateException("interrupted while waiting");
    };
    try (Harness h = new Harness(() -> new SlowPage())) {
      Work work = new Work(h.engine, broken, 2, 2);
      java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
      work.execute("a", () -> { }, refused::incrementAndGet);
      work.execute("b", () -> { }, refused::incrementAndGet);
      assertEquals(2, refused.get());
      assertEquals(0, work.running());
    }
  }

  @Test
  void threeQuartersOfAHugePoolDoNotOverflow() {
    assertEquals(750_000_000, Work.threeQuarters(1_000_000_000));
    assertEquals(1_610_612_735, Work.threeQuarters(Integer.MAX_VALUE));
    assertEquals(1, Work.threeQuarters(1));
  }

  @Test
  void waitingWorkSchedulesOneOverdueCheckAtATime() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(4);
    CountDownLatch release = new CountDownLatch(1);
    try (Harness h = new Harness(SlowPage::new, b -> b.withExecutor(pool))) {
      long before = Work.overdueChecks.get();
      Object owner = new Object();
      for (int i = 0; i < 300; i++) {
        h.engine.work.execute(owner, () -> {
          try {
            release.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }, () -> { });
      }
      Thread.sleep(1200);
      long checks = Work.overdueChecks.get() - before;
      assertTrue(checks >= 1 && checks <= 4, checks + " checks for 300 waiting runs in 1.2 s");
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void blockingWorkTakesItsShareAndTakesTurns() throws Exception {
    started.clear();
    runs.clear();
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try (Harness h = new Harness(SlowPage::new, b -> b.withExecutor(pool))) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(h.engine, "/?who=alice", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(h.engine, "/?who=bob", Exchange.empty()).connect();
      for (int i = 0; i < 6; i++) {
        click(alice, "slow");
      }
      Harness.eventually(() -> started.size() == 3, "three of four threads take blocking work: " + started);
      assertEquals(3, h.engine.work.running());

      // The fourth thread is the lanes': Alice's page still answers at once.
      int from = alice.conn.size();
      click(alice, "local");
      alice.awaitPatch(from, "count:1;");

      // Turns alternate: Alice was waiting first, then Bob, then Alice's backlog again.
      click(bob, "slow");
      Thread.sleep(100);
      assertEquals(3, started.size(), "it waits for a turn");
      runs.get(0).countDown();
      Harness.eventually(() -> started.size() == 4, "a turn came");
      runs.get(1).countDown();
      Harness.eventually(() -> started.size() == 5, "another came");
      assertEquals("bob", started.get(4), "Bob's came before Alice's backlog: " + started);
    } finally {
      runs.forEach(CountDownLatch::countDown);
      pool.shutdownNow();
    }
  }

  /** A lane whose drain the pool refused once runs what it holds when the next task comes, not never. */
  @Test
  void aLaneWhoseDrainWasRefusedRunsWhenThePoolTakesWorkAgain() throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      java.util.concurrent.atomic.AtomicBoolean refuse = new java.util.concurrent.atomic.AtomicBoolean(true);
      Lane lane = new Lane(task -> {
        if (refuse.getAndSet(false)) {
          throw new java.util.concurrent.RejectedExecutionException("full");
        }
        pool.execute(task);
      });
      CountDownLatch ran = new CountDownLatch(2);
      org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.RejectedExecutionException.class,
        () -> lane.execute(ran::countDown));
      lane.execute(ran::countDown);
      assertTrue(ran.await(5, TimeUnit.SECONDS), "both ran");
    } finally {
      pool.shutdownNow();
    }
  }

  /** The engine's own work the executor refuses goes again until it is taken: a page still loads and answers. */
  @Test
  void theEnginesOwnWorkGoesAgainWhenTheExecutorRefusesIt() {
    ExecutorService pool = Executors.newFixedThreadPool(4);
    java.util.concurrent.atomic.AtomicInteger refusals = new java.util.concurrent.atomic.AtomicInteger(20);
    java.util.concurrent.Executor flaky = task -> {
      if (refusals.getAndDecrement() > 0) {
        throw new java.util.concurrent.RejectedExecutionException("full");
      }
      pool.execute(task);
    };
    try (Harness h = new Harness(SlowPage::new, b -> b.withExecutor(flaky))) {
      h.load();
      h.connect();
      int from = h.conn.size();
      h.click(Harness.clickOn(h.html, "local"));
      h.awaitPatch(from, p -> p.contains("count:1;"));
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * Work waiting for its turn while what holds the limit runs, as in a call to a database, is not overdue: it waits, and
   * the pool's other threads stay with rendering, however long it waits.
   */
  @Test
  void workBehindTasksThatAreGoingOnLeavesThePoolToRendering() throws Exception {
    java.util.concurrent.ThreadPoolExecutor pool = (java.util.concurrent.ThreadPoolExecutor) Executors.newFixedThreadPool(4);
    try (Harness h = new Harness(() -> new SlowPage())) {
      Work work = new Work(h.engine, pool, 3, 8);
      for (int i = 0; i < 8; i++) {
        work.execute("one", () -> {
          long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
          while (System.nanoTime() < until) {
            Thread.onSpinWait();
          }
        }, () -> { });
      }
      Thread.sleep(1100);
      assertEquals(3, work.running(), "only its share runs");
      CountDownLatch rendered = new CountDownLatch(1);
      pool.execute(rendered::countDown);
      assertTrue(rendered.await(300, TimeUnit.MILLISECONDS), "a render still gets a thread");
    } finally {
      pool.shutdownNow();
    }
  }

  /** When everything holding the limit is parked, as a body waiting for queued work is, the oldest waiting starts. */
  @Test
  void workThatWhatHoldsTheLimitWaitsForStartsOverIt() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try (Harness h = new Harness(() -> new SlowPage())) {
      Work work = new Work(h.engine, pool, 1, 1);
      CountDownLatch released = new CountDownLatch(1);
      CountDownLatch waiterDone = new CountDownLatch(1);
      work.execute("a", () -> {
        try {
          released.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        waiterDone.countDown();
      }, () -> { });
      work.execute("b", released::countDown, () -> { });
      assertTrue(waiterDone.await(3, TimeUnit.SECONDS), "the queued work started over the limit and released it");
    } finally {
      pool.shutdownNow();
    }
  }

  /** Work started from inside work counts as its owner's: the owner's next task waits for it, even past its parent. */
  @Test
  void workStartedFromInsideWorkCountsAsItsOwners() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try (Harness h = new Harness(() -> new SlowPage())) {
      Work work = new Work(h.engine, pool, 1, 1);
      CountDownLatch child = new CountDownLatch(1);
      CountDownLatch childStarted = new CountDownLatch(1);
      CountDownLatch parentDone = new CountDownLatch(1);
      work.execute("a", () -> {
        work.execute("a", () -> {
          childStarted.countDown();
          try {
            child.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }, () -> { });
        parentDone.countDown();
      }, () -> { });
      assertTrue(parentDone.await(2, TimeUnit.SECONDS) && childStarted.await(2, TimeUnit.SECONDS));
      Harness.eventually(() -> work.running() == 1, "the child counts: " + work.running());
      CountDownLatch next = new CountDownLatch(1);
      work.execute("a", next::countDown, () -> { });
      assertTrue(!next.await(200, TimeUnit.MILLISECONDS), "the next waits for the child");
      child.countDown();
      assertTrue(next.await(2, TimeUnit.SECONDS), "and runs once it ended");
      Harness.eventually(() -> work.running() == 0, "nothing left running");
    } finally {
      pool.shutdownNow();
    }
  }

  /** An action waiting for a load that waits for another: on two threads, the waiting bodies run the loads. */
  static final class NestedPage extends LiveComponent<NestedPage> {
    @Override protected View setup() {
      var result = createSignal("none");
      var go = action(() -> {
        String deep = Reactive.async(() -> Reactive.async(() -> Reactive.async(() -> "deep").join()).join()).join();
        result.set(deep);
        return null;
      });
      return () -> T.page("n", T.div(T.span("result:" + result.get() + ";"), T.button("go").onClick(e -> go.run())));
    }
  }

  @Test
  void aBodyWaitingForALoadThatHasNotStartedRunsItItself() {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (Harness h = new Harness(NestedPage::new, b -> b.withExecutor(pool).withBlockingWork(1))) {
      h.load();
      h.connect();
      int from = h.conn.size();
      h.click(Harness.clickOn(h.html, "go"));
      h.awaitPatch(from, p -> p.contains("result:deep;"));
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * A waiter claims a task the pool was handed; before it takes Work's lock, the pool's run of it does nothing, which
   * forgets its idle owner, and another task of the same key gets a new owner. When the waiter goes on, it must not
   * forget the new owner, or a third task would start beside the second past the owner's limit of one.
   */
  @Test
  void aTaskRunByItsWaiterNeverForgetsTheOwnerThatReplacedItsOwn() throws Exception {
    List<Runnable> handed = new CopyOnWriteArrayList<>();
    ExecutorService waiter = Executors.newSingleThreadExecutor();
    CountDownLatch claimed = new CountDownLatch(1);
    CountDownLatch goOn = new CountDownLatch(1);
    try (Harness h = new Harness(() -> new SlowPage())) {
      Work work = new Work(h.engine, handed::add, 8, 1);
      Work.Task first = work.execute("a", () -> { }, () -> { });
      assertEquals(1, handed.size());
      Work.afterClaim = () -> {
        claimed.countDown();
        try {
          goOn.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      };
      java.util.concurrent.Future<Boolean> ran = waiter.submit(first::runHere);
      assertTrue(claimed.await(5, TimeUnit.SECONDS));
      Work.afterClaim = null;
      handed.get(0).run(); // The pool's run: claimed already, so it does nothing, and the owner is forgotten.
      work.execute("a", () -> { }, () -> { });
      assertEquals(2, handed.size(), "the second starts under a new owner");
      goOn.countDown();
      assertTrue(ran.get(5, TimeUnit.SECONDS), "the waiter ran the first");
      work.execute("a", () -> { }, () -> { });
      assertEquals(2, handed.size(), "the third waits for the second: the new owner is still its owner");
    } finally {
      Work.afterClaim = null;
      waiter.shutdownNow();
    }
  }

  /** A page whose action waits for a load with get() and is interrupted while it waits. */
  static final class InterruptedPage extends LiveComponent<InterruptedPage> {
    static volatile String outcome;
    static volatile boolean ranOnWaiter;
    static volatile CountDownLatch release;

    @Override protected View setup() {
      var go = action(() -> {
        Thread waiter = Thread.currentThread();
        java.util.concurrent.CompletableFuture<String> load = Reactive.async(() -> {
          ranOnWaiter |= Thread.currentThread() == waiter;
          release.await(5, TimeUnit.SECONDS);
          return "loaded";
        });
        new Thread(() -> {
          try {
            Thread.sleep(100);
          } catch (InterruptedException ignored) {
            // the test ends either way
          }
          waiter.interrupt();
        }).start();
        try {
          load.get();
          outcome = "returned";
        } catch (InterruptedException e) {
          outcome = "interrupted";
        }
        release.countDown();
        return null;
      });
      return () -> T.page("i", T.div(T.button("go").onClick(e -> go.run())));
    }
  }

  /**
   * get() stays the interruptible wait it is: it never runs the load on its caller, so an interrupt reaches the wait,
   * not the load, which everyone else waiting on it still gets.
   */
  @Test
  void aWaitInGetIsInterruptibleAndNeverRunsTheLoad() {
    InterruptedPage.outcome = null;
    InterruptedPage.ranOnWaiter = false;
    InterruptedPage.release = new CountDownLatch(1);
    try (Harness h = new Harness(InterruptedPage::new)) {
      h.load();
      h.connect();
      h.click(Harness.clickOn(h.html, "go"));
      Harness.eventually(() -> InterruptedPage.outcome != null, "the action ended");
      assertEquals("interrupted", InterruptedPage.outcome);
      assertTrue(!InterruptedPage.ranOnWaiter, "the load did not run on the waiting thread");
    }
  }

  /** A page whose action joins a load that ends once its thread is interrupted, and is interrupted while it waits. */
  static final class JoinInterruptedPage extends LiveComponent<JoinInterruptedPage> {
    static volatile Boolean stillInterrupted;
    static volatile boolean ranOnWaiter;

    @Override protected View setup() {
      var go = action(() -> {
        Thread waiter = Thread.currentThread();
        java.util.concurrent.CompletableFuture<String> load = Reactive.async(() -> {
          ranOnWaiter = Thread.currentThread() == waiter;
          long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
          while (!Thread.currentThread().isInterrupted() && System.nanoTime() < until) {
            Thread.onSpinWait();
          }
          return "ok";
        });
        new Thread(() -> {
          try {
            Thread.sleep(100);
          } catch (InterruptedException ignored) {
            // the test ends either way
          }
          waiter.interrupt();
        }).start();
        load.join();
        stillInterrupted = Thread.interrupted();
        return null;
      });
      return () -> T.page("j", T.div(T.button("go").onClick(e -> go.run())));
    }
  }

  /** An interrupt that reaches a caller while join() runs its load on the caller's thread stays for the caller. */
  @Test
  void anInterruptWhileJoinRunsTheLoadStaysForTheCaller() {
    JoinInterruptedPage.stillInterrupted = null;
    JoinInterruptedPage.ranOnWaiter = false;
    java.util.concurrent.ScheduledExecutorService later = Executors.newScheduledThreadPool(4);
    // Every task waits a little before it runs, so the join claims the load before the pool does.
    java.util.concurrent.Executor slow = task -> later.schedule(task, 50, TimeUnit.MILLISECONDS);
    try (Harness h = new Harness(JoinInterruptedPage::new, b -> b.withExecutor(slow))) {
      h.load();
      h.connect();
      h.click(Harness.clickOn(h.html, "go"));
      Harness.eventually(() -> JoinInterruptedPage.stillInterrupted != null, "the action ended");
      assertTrue(JoinInterruptedPage.ranOnWaiter, "the join ran the load");
      assertTrue(JoinInterruptedPage.stillInterrupted, "the caller is still interrupted");
    } finally {
      later.shutdownNow();
    }
  }

  /** A pool that runs refused tasks on the caller, or discards them, is refused when it is handed over. */
  @Test
  void aPoolThatRunsOnItsCallerOrDiscardsIsNotTaken() {
    for (java.util.concurrent.RejectedExecutionHandler policy : new java.util.concurrent.RejectedExecutionHandler[] {
        new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy(),
        new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy(),
        new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()}) {
      java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(2, 2, 1, TimeUnit.SECONDS,
        new java.util.concurrent.ArrayBlockingQueue<>(4), policy);
      try {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
          () -> J2Act.builder(p -> null).withExecutor(pool));
      } finally {
        pool.shutdownNow();
      }
    }
    java.util.concurrent.ThreadPoolExecutor aborts = new java.util.concurrent.ThreadPoolExecutor(2, 2, 1, TimeUnit.SECONDS,
      new java.util.concurrent.ArrayBlockingQueue<>(4));
    try {
      J2Act.builder(p -> null).withExecutor(aborts);
    } finally {
      aborts.shutdownNow();
    }
  }
}
