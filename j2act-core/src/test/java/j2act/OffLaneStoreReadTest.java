package j2act;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Code outside any tab or hub, such as a message listener or a scheduled job, reads a shared store while its hub
 * changes it (ADR 0037): each read is one moment of the store, never a list half changed.
 */
class OffLaneStoreReadTest {

  @SharedScoped
  public static class Pairs extends Store {
    final Stored<List<String>> items = Reactive.createStore(new ArrayList<>());
  }

  static final class Empty extends LiveComponent<Empty> {
    @Override protected View setup() {
      return () -> T.page("e", T.span("e"));
    }
  }

  @Test
  void aReadFromNoLaneSeesOneMomentOfTheStore() throws Exception {
    try (Harness h = new Harness(Empty::new)) {
      Pairs pairs = h.engine.sharedStore(Pairs.class, "p");
      AtomicReference<Throwable> failure = new AtomicReference<>();
      int[] reads = new int[1];
      Thread reader = new Thread(() -> {
        try {
          while (!Thread.currentThread().isInterrupted()) {
            List<String> now = pairs.items.get();
            // Every write adds or removes two, so a whole read always has an even count, and contains what it lists.
            List<String> copy = new ArrayList<>();
            for (String s : now) {
              copy.add(s);
            }
            if (copy.size() % 2 != 0) {
              throw new AssertionError("half a write: " + copy);
            }
            for (String s : copy) {
              if (!now.contains(s)) {
                throw new AssertionError(s + " went from the list being read: " + now);
              }
            }
            reads[0]++;
          }
        } catch (Throwable t) {
          failure.compareAndSet(null, t);
        }
      });
      reader.start();
      try {
        long until = System.nanoTime() + 1_500_000_000L;
        for (int i = 0; (i % 2 != 0 || System.nanoTime() < until) && failure.get() == null; i++) {
          int n = i;
          if (n % 2 == 0) {
            pairs.items.update(list -> {
              list.add("a" + n);
              list.add("b" + n);
            });
          } else {
            pairs.items.update(list -> {
              list.remove(0);
              list.remove(0);
            });
          }
          // Paced, so the reader reads all along.
          java.util.concurrent.locks.LockSupport.parkNanos(200_000);
        }
        Harness.eventually(() -> pairs.items.get().isEmpty(), "the writes landed");
      } finally {
        reader.interrupt();
        reader.join(5000);
      }
      if (failure.get() != null) {
        throw new AssertionError(failure.get());
      }
      assertTrue(reads[0] > 0);
      assertEquals(List.of(), pairs.items.get());
    }
  }
}
