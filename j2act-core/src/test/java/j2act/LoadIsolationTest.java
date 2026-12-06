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

  static final class SlowPage extends LiveComponent {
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

  /** However much waits for its turn, one check for overdue work is scheduled at a time, every half second. */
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
}
