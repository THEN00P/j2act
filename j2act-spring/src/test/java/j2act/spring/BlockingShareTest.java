package j2act.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;

import org.junit.jupiter.api.Test;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** How much of Spring's task executor blocking work may use (ADR 0037). */
class BlockingShareTest {

  private static ThreadPoolTaskExecutor pool(int core, int max, int queue) {
    ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
    pool.setCorePoolSize(core);
    pool.setMaxPoolSize(max);
    pool.setQueueCapacity(queue);
    return pool;
  }

  @Test
  void aPoolGrowsPastItsCoreOnlyWhenItsQueueIsFull() {
    ThreadPoolTaskExecutor unbounded = pool(8, 64, Integer.MAX_VALUE);
    ThreadPoolTaskExecutor bounded = pool(4, 64, 100);
    ThreadPoolTaskExecutor handing = pool(4, 64, 0);
    for (ThreadPoolTaskExecutor p : new ThreadPoolTaskExecutor[] {unbounded, bounded, handing}) {
      assertEquals(p == handing ? 48 : p == bounded ? 3 : 6, J2ActAutoConfiguration.blockingShare(p), "before it starts");
      p.initialize();
      try {
        assertEquals(p == handing ? 48 : p == bounded ? 3 : 6, J2ActAutoConfiguration.blockingShare(p), "started");
      } finally {
        p.shutdown();
      }
    }
  }

  /** A subclass may make its own queue: what it says goes, not the capacity it was given. */
  @Test
  void theQueueThePoolHasDecides() {
    ThreadPoolTaskExecutor handing = new ThreadPoolTaskExecutor() {
      @Override protected BlockingQueue<Runnable> createQueue(int queueCapacity) {
        return new SynchronousQueue<>();
      }
    };
    handing.setCorePoolSize(4);
    handing.setMaxPoolSize(64);
    handing.setQueueCapacity(100);
    handing.initialize();
    try {
      assertEquals(48, J2ActAutoConfiguration.blockingShare(handing));
    } finally {
      handing.shutdown();
    }
  }

  @Test
  void aThreadPerTaskExecutorHasNoLimit() {
    SimpleAsyncTaskExecutor unlimited = new SimpleAsyncTaskExecutor();
    assertFalse(J2ActAutoConfiguration.cannotUse(unlimited));
    assertEquals(Integer.MAX_VALUE, J2ActAutoConfiguration.blockingShare(unlimited));
  }

  /** One with a concurrency limit makes its caller wait for room, which a lane handing it work could be waiting for. */
  @Test
  void aThreadPerTaskExecutorWithALimitIsNotUsed() {
    for (int limit : new int[] {0, 2, 8}) {
      SimpleAsyncTaskExecutor limited = new SimpleAsyncTaskExecutor();
      limited.setConcurrencyLimit(limit);
      assertTrue(J2ActAutoConfiguration.cannotUse(limited), "limit " + limit);
    }
  }

  /**
   * A pool that runs a task on its caller when full makes the caller do it, and one that discards loses work nothing
   * hears of: neither is used, as Spring's ThreadPoolTaskExecutor or as a plain ThreadPoolExecutor. One that refuses is.
   */
  @Test
  void aPoolThatDoesNotRefuseIsNotUsed() {
    java.util.concurrent.RejectedExecutionHandler[] bad = {new ThreadPoolExecutor.CallerRunsPolicy(),
      new ThreadPoolExecutor.DiscardPolicy(), new ThreadPoolExecutor.DiscardOldestPolicy()};
    for (java.util.concurrent.RejectedExecutionHandler policy : bad) {
      ThreadPoolTaskExecutor spring = pool(2, 2, 0);
      spring.setRejectedExecutionHandler(policy);
      spring.initialize();
      ThreadPoolExecutor plain = new ThreadPoolExecutor(2, 2, 1, java.util.concurrent.TimeUnit.SECONDS,
        new java.util.concurrent.ArrayBlockingQueue<>(4), policy);
      try {
        assertTrue(J2ActAutoConfiguration.cannotUse(spring), policy.getClass().getSimpleName());
        assertTrue(J2ActAutoConfiguration.cannotUse(plain), policy.getClass().getSimpleName());
      } finally {
        spring.shutdown();
        plain.shutdownNow();
      }
    }
    ThreadPoolTaskExecutor aborts = pool(2, 2, 0);
    aborts.initialize();
    ThreadPoolExecutor plain = new ThreadPoolExecutor(2, 2, 1, java.util.concurrent.TimeUnit.SECONDS,
      new java.util.concurrent.ArrayBlockingQueue<>(4));
    try {
      assertFalse(J2ActAutoConfiguration.cannotUse(aborts));
      assertFalse(J2ActAutoConfiguration.cannotUse(plain));
    } finally {
      aborts.shutdown();
      plain.shutdownNow();
    }
  }

  @Test
  void aHugePoolDoesNotOverflow() {
    assertEquals(750_000_000, J2ActAutoConfiguration.blockingShare(pool(1, 1_000_000_000, 0)));
  }
}
