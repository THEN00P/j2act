package j2act;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

  @SharedScoped
  public static class Nested extends Store {
    static final List<Object> SHARED = new ArrayList<>(List.of("x"));
    final Stored<List<Object>> lists = Reactive.createStore(selfAndShared());

    private static List<Object> selfAndShared() {
      List<Object> outer = new ArrayList<>();
      outer.add(SHARED);
      outer.add(SHARED);
      outer.add(outer);
      return outer;
    }
  }

  /** A row a shallow store serves by reference. */
  public static final class Row {
    public String name = "r";
  }

  @SharedScoped
  public static class Rows extends Store {
    static final Row FIRST = new Row();
    final Stored<List<Row>> rows = Reactive.createShallowStore(new ArrayList<>(List.of(FIRST)));
  }

  static final class Empty extends LiveComponent<Empty> {
    @Override protected View setup() {
      return () -> T.page("e", T.span("e"));
    }
  }

  @Test
  void aReadFromNoLaneIsClosedToWritesAndServesAShallowStoresRowsByReference() {
    try (Harness h = new Harness(Empty::new)) {
      Pairs pairs = h.engine.sharedStore(Pairs.class, "p");
      pairs.items.update(list -> list.add("a"));
      Harness.eventually(() -> pairs.items.get().size() == 1, "the write landed");
      assertThrows(UnsupportedOperationException.class, () -> pairs.items.get().clear(),
        "a write goes through update(...), not through what a read handed out");
      assertEquals(List.of("a"), pairs.items.get());
      Rows rows = h.engine.sharedStore(Rows.class, "r");
      assertSame(Rows.FIRST, rows.rows.get().get(0));
    }
  }

  @Test
  void aReadFromNoLaneKeepsACollectionHeldTwiceOrInItselfAsOne() {
    try (Harness h = new Harness(Empty::new)) {
      List<Object> outer = h.engine.sharedStore(Nested.class, "n").lists.get();
      assertSame(outer.get(0), outer.get(1), "held twice, one copy");
      assertSame(outer, outer.get(2), "held in itself, the copy itself");
      assertEquals(List.of("x"), outer.get(0));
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
