package j2act;

import static j2act.Reactive.*;
import static j2act.RetainedStateTest.harness;
import static j2act.RetainedStateTest.remount;
import static j2act.RetainedStateTest.type;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import j2act.RetainedStateTest.CountingStorage;
import j2act.RetainedStateTest.Form;

/** ADR 0026: withCheckpointInterval saves live tabs that changed; without closed-tab retention, bye deletes their checkpoint. */
class RetainedCheckpointTest {

  static Harness checkpointing(CountingStorage storage) {
    return checkpointing(storage, Clock.systemUTC());
  }

  static Harness checkpointing(CountingStorage storage, Clock clock) {
    return harness(Form::new, storage, b -> b
      .withClock(clock)
      .withCheckpointInterval(Duration.ofMillis(100)));
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  static final class KeepsDraft extends LiveComponent<KeepsDraft> {
    static volatile RetainedSignal<String> draft;

    @Override protected View setup() {
      var kept = createRetained("draft", "old");
      draft = kept;
      return () -> T.page("t", T.span("draft:" + kept.get() + ";"));
    }
  }

  /** Random timing rarely gets this order: a checkpoint already queued when another thread writes. */
  @Test
  void aWriteFromAnotherThreadBehindACheckpointIsLeftForTheNext() throws Exception {
    CountingStorage storage = new CountingStorage();
    try (Harness h = harness(KeepsDraft::new, storage, b -> { })) {
      h.load();
      h.connect();
      Tab tab = h.engine.liveTab(h.token);
      CountDownLatch blocked = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      tab.post(() -> {
        blocked.countDown();
        try {
          release.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      blocked.await();
      tab.post(() -> {
        if (tab.snapshot.dirty) {
          h.engine.snapshots.persist(tab);
        }
      });
      KeepsDraft.draft.set("new");
      release.countDown();
      java.util.concurrent.CompletableFuture<Boolean> dirty = new java.util.concurrent.CompletableFuture<>();
      tab.post(() -> dirty.complete(tab.snapshot.dirty));
      assertTrue(dirty.get(5, TimeUnit.SECONDS), "the checkpoint cannot have had this write");
    }
  }

  @Test
  void aCheckpointSavesALiveTabThatAnotherServerRestoresAfterACrash() {
    CountingStorage storage = new CountingStorage();
    // The expiry contains "36" before the age does, so a raw JSON substring is not a valid wait.
    Clock clock = Clock.fixed(Instant.ofEpochMilli(3_600_000_000_000L), ZoneOffset.UTC);
    try (Harness h = checkpointing(storage, clock); Harness next = checkpointing(storage, clock)) {
      h.load();
      h.connect();
      type(h, "name", "Ada");
      Harness.eventually(() -> storage.has(h.token), "a checkpoint");
      assertEquals(1, h.engine.tabCount(), "a checkpoint does not discard the tab");

      type(h, "age", "36");
      Harness.eventually(() -> Retained.decode(storage.inner.load(Retained.id(h.token)).get()).entries.containsValue("36"),
        "the next checkpoint");
      int saves = storage.saves.get();
      sleep(400);
      assertEquals(saves, storage.saves.get(), "an unchanged tab is not saved again");

      // The first server dies without saving; the page remounts on the next one.
      String html = next.load("/", remount(h.token));
      assertTrue(html.contains("name=Ada;") && html.contains("age=36;"), html);
    }
  }

  /** A retained value whose initial value differs from run to run, and which nobody writes. */
  static final class Rolled extends LiveComponent<Rolled> {
    @Override protected View setup() {
      var pick = createRetained("pick", "r" + java.util.UUID.randomUUID());
      return () -> T.page("r", T.span("pick=" + pick.get() + ";"));
    }
  }

  /**
   * A checkpoint saves a value that started from its initial value, as a shutdown would: storage does not hold it, and
   * an initial value that differs from run to run would otherwise come back as another after a crash.
   */
  @Test
  void aCheckpointSavesAnInitialValueNobodyWrote() {
    CountingStorage storage = new CountingStorage();
    try (Harness h = harness(Rolled::new, storage, b -> b.withCheckpointInterval(Duration.ofMillis(100)));
        Harness next = harness(Rolled::new, storage, b -> b.withCheckpointInterval(Duration.ofMillis(100)))) {
      String first = h.load();
      h.connect();
      String pick = first.substring(first.indexOf("pick="), first.indexOf(';', first.indexOf("pick=")) + 1);
      Harness.eventually(() -> storage.has(h.token), "a checkpoint with no write");
      int saves = storage.saves.get();
      sleep(400);
      assertEquals(saves, storage.saves.get(), "and once only");
      String html = next.load("/", remount(h.token));
      assertTrue(html.contains(pick), pick + " after a crash: " + html);
    }
  }

  @Test
  void aRestoredTabIsCheckpointedAgainSinceItsSnapshotWasUsedUp() {
    CountingStorage storage = new CountingStorage();
    try (Harness h = checkpointing(storage)) {
      h.load();
      h.connect();
      type(h, "name", "Ada");
      Harness.eventually(() -> storage.has(h.token), "a checkpoint");
      String old = h.token;
      h.load("/", remount(old));
      assertFalse(storage.has(old), "the restore used it up");
      Harness.eventually(() -> storage.has(h.token), "the restored tab's own checkpoint, unchanged since the restore");
    }
  }

  @Test
  void withoutClosedTabRetentionByeDeletesTheCheckpointOfAPageThatIsGoneForGood() {
    CountingStorage storage = new CountingStorage();
    try (Harness h = harness(Form::new, storage,
        b -> b.withCheckpointInterval(Duration.ofMillis(100)).withClosedTabRetention(Duration.ZERO))) {
      h.load();
      h.connect();
      type(h, "name", "Ada");
      Harness.eventually(() -> storage.has(h.token), "a checkpoint");
      h.send("type", "bye");
      Harness.eventually(() -> !storage.has(h.token) && h.engine.tabCount() == 0, "bye deleting it");
    }
  }

  static final class Clearable extends LiveComponent<Clearable> {

  @Override protected View setup() {
    var note = createRetained("note", "");
    return () -> T.page("c", T.div(T.span("note=" + note.get() + ";"),
        T.input().withId("note").onChange(e -> note.set(e.value().isEmpty() ? null : e.value()))));
  }
  }

  @Test
  void aCheckpointWithNothingLeftToSaveDeletesTheOldOne() {
    CountingStorage storage = new CountingStorage();
    try (Harness h = harness(Clearable::new, storage, b -> b.withCheckpointInterval(Duration.ofMillis(100)))) {
      h.load();
      h.connect();
      type(h, "note", "kept");
      Harness.eventually(() -> storage.has(h.token), "a checkpoint");
      type(h, "note", "");
      Harness.eventually(() -> !storage.has(h.token), "the stale checkpoint deleted, so a remount cannot bring it back");
    }
  }

  /** The first save is slow, so a later snapshot written in parallel would land first. */
  static final class SlowFirstSave extends CountingStorage {
    final java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger();
    final CountDownLatch release = new CountDownLatch(1);

    @Override public void save(String id, String snapshot, Instant expiresAt) {
      if (started.getAndIncrement() == 0) {
        try {
          assertTrue(release.await(Harness.TIMEOUT_MS, TimeUnit.MILLISECONDS), "the first save was released");
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError("interrupted waiting to save", e);
        }
      }
      super.save(id, snapshot, expiresAt);
    }
  }

  @Test
  void aTabsSavesLandInTheOrderTheirSnapshotsWereTaken() throws Exception {
    SlowFirstSave storage = new SlowFirstSave();
    try (Harness h = harness(Form::new, storage, b -> b.withCheckpointInterval(Duration.ofMillis(100)))) {
      h.load();
      h.connect();
      type(h, "name", "first");
      Harness.eventually(() -> storage.started.get() == 1, "the slow checkpoint started");
      Tab tab = h.engine.liveTab(h.token);
      java.util.concurrent.CompletableFuture<Void> firstWrite = tab.call(() -> tab.snapshot.writes)
        .get(Harness.TIMEOUT_MS, TimeUnit.MILLISECONDS);
      type(h, "name", "second");
      String token = h.token;
      h.engine.onClose(h.conn);
      Harness.eventually(() -> h.engine.tabCount() == 0, "the eviction");
      Harness.eventually(() -> tab.call(() -> tab.snapshot.writes != firstWrite).join(),
        "a newer snapshot queued while the first save is blocked");
      storage.release.countDown();
      tab.ended.get(Harness.TIMEOUT_MS, TimeUnit.MILLISECONDS);
      assertTrue(storage.saves.get() >= 2, "both the checkpoint and eviction reached storage");
      assertTrue(storage.inner.load(Retained.id(token)).get().contains("second"), "the newer snapshot landed last");
    } finally {
      storage.release.countDown();
    }
  }

  @Test
  void checkpointsAreOffByDefault() {
    CountingStorage storage = new CountingStorage();
    try (Harness h = harness(Form::new, storage)) {
      h.load();
      h.connect();
      type(h, "name", "Ada");
      sleep(400);
      assertEquals(0, storage.saves.get(), "as in .NET, a live tab is not saved");
    }
  }
}
