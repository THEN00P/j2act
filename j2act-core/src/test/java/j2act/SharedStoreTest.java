package j2act;

import static j2act.Reactive.auth;
import static j2act.Reactive.createEffect;
import static j2act.Reactive.createRetained;
import static j2act.Reactive.createSignal;
import static j2act.Reactive.useSharedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/** ADR 0037: @SharedScoped stores, one per key for everyone who reads them. */
class SharedStoreTest {

  static final AtomicInteger made = new AtomicInteger();

  @SharedScoped
  public static class Room extends Store {
    final String name = "room " + sharedKey();
    final Signal<List<String>> messages = createSignal(new ArrayList<>());
    final Signal<Integer> visits = createRetained(0);
    final Signal<String> reached = createSignal("-");

    public Room() {
      made.incrementAndGet();
      createEffect(() -> 1, once -> {
        try {
          auth();
          reached.set("read a user");
        } catch (IllegalStateException e) {
          reached.set("refused");
        }
        return null;
      });
    }

    void post(String text) {
      messages.update(list -> {
        List<String> next = new ArrayList<>(list);
        next.add(text);
        return next;
      });
    }
  }

  /** A room page: the room is the query's "room", and a toggle takes the room off the page. */
  static final class RoomPage extends LiveComponent<RoomPage> {
    @Override protected View setup() {
      var shown = createSignal(true);
      return () -> T.page("r", T.div(
        shown.get() ? new RoomView() : T.span("away;"),
        T.input().withId("post").onChange(e -> useSharedStore(Room.class, Reactive.queryParam("room")).post(e.value())),
        T.button("leave").onClick(e -> shown.set(false)),
        T.button("visit").onClick(e -> {
          Room room = useSharedStore(Room.class, Reactive.queryParam("room"));
          room.visits.update(n -> n + 1);
        })));
    }
  }

  static final class RoomView extends LiveComponent<RoomView> {
    @Override protected View setup() {
      Room room = useSharedStore(Room.class, Reactive.queryParam("room"));
      return () -> T.span(room.name + ":" + String.join(",", room.messages.get()) + ";visits:" + room.visits.get()
        + ";reached:" + room.reached.get() + ";");
    }
  }

  private static BrowserStoreTest.Page open(Harness h, String room, String user) {
    return new BrowserStoreTest.Page(h.engine, "/?room=" + room, BrowserStoreTest.withCookieAs(null, user)).connect();
  }

  /** A helper a store's initializer calls, which reads the user: what a shared store must not get. */
  static final class Who {
    static String name() {
      try {
        return Reactive.auth().name();
      } catch (IllegalStateException e) {
        return "refused";
      }
    }
  }

  @SharedScoped
  public static class Greeting extends Store {
    final Signal<String> who = createSignal(Who.name());
  }

  static final class GreetingPage extends LiveComponent<GreetingPage> {
    @Override protected View setup() {
      Greeting greeting = useSharedStore(Greeting.class, "g");
      return () -> T.page("g", T.div(T.span("who:" + greeting.who.get() + ";")));
    }
  }

  /**
   * A shared store is made with no page's scope around it, though the first page to look it up makes it: a helper its
   * initializer calls cannot read that page's user, which every later reader would get too.
   */
  @Test
  void aSharedStoresInitializerCannotReadTheUserOfThePageThatMadeIt() {
    try (Harness h = BrowserStoreTest.harness(GreetingPage::new)) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(h.engine, "/", BrowserStoreTest.withCookieAs(null, "alice"));
      assertTrue(alice.html.contains("who:refused;"), alice.html);
    }
  }

  static final AtomicInteger SAVES = new AtomicInteger();

  public static class Note {
    private String text;

    Note() {
    }

    Note(String text) {
      this.text = text;
    }

    public String getText() {
      return text;
    }
  }

  @SharedScoped
  public static class Counter extends Store {
    final Signal<Integer> count = createSignal(0);
    final Stored<List<Note>> notes = Reactive.createStore(new ArrayList<>());
  }

  static final class CounterPage extends LiveComponent<CounterPage> {
    @Override protected View setup() {
      Counter counter = useSharedStore(Counter.class, "c");
      return () -> T.page("c", T.div(T.span("count:" + counter.count.get() + ";notes:" + counter.notes.get().size() + ";"),
        T.button("add").onClick(e -> counter.count.update(n -> {
          SAVES.incrementAndGet();
          return n + 1;
        })),
        T.button("note").onClick(e -> counter.notes.update(list -> {
          SAVES.incrementAndGet();
          list.add(new Note("n"));
        }))));
    }
  }

  /**
   * update(fn) on a shared store runs fn once more first, on a copy (ADR 0037): a write between servers may run again,
   * so what fn does besides computing the value, as this counter of saves, shows twice, on one server, today. The value
   * changes once.
   */
  @Test
  void anUpdateOfASharedStoreRunsItsFunctionTwiceAndWritesOnce() {
    SAVES.set(0);
    try (Harness h = new Harness(CounterPage::new)) {
      h.load();
      h.connect();
      int from = h.conn.size();
      h.click(Harness.clickOn(h.page(), "add"));
      h.awaitPatch(from, p -> p.contains("count:1;"));
      assertEquals(2, SAVES.get(), "fn ran twice");
      from = h.conn.size();
      h.click(Harness.clickOn(h.page(), "note"));
      h.awaitPatch(from, p -> p.contains("notes:1;"));
      assertEquals(4, SAVES.get(), "the change ran twice");
      Counter counter = h.engine.sharedStore(Counter.class, "c");
      assertEquals(1, counter.notes.get().size(), "and wrote once");
    }
  }

  /**
   * The shared store checks are on where an app is written and tested, and off where it is deployed: the first store
   * class decides, by whether it loads from a class folder, as these tests' classes do, or from a jar. A setting wins.
   */
  @Test
  void theChecksAreOnForStoreClassesFromAClassFolderUnlessSetOff() {
    assertTrue(J2Act.fromClassFolder(SharedStoreTest.class), "test classes load from a class folder");
    assertTrue(!J2Act.fromClassFolder(String.class), "the JDK's do not");
    assertTrue(!J2Act.fromClassFolder(Test.class), "nor a jar's");
    try (J2Act engine = J2Act.builder(p -> new PageMatch(CounterPage::new, java.util.Collections.emptyMap())).build()) {
      assertTrue(!engine.storeChecks(), "off until a store class decides");
      engine.sharedStore(Counter.class, "auto");
      assertTrue(engine.storeChecks(), "a store class from a class folder turned them on");
    }
    try (J2Act engine = J2Act.builder(p -> new PageMatch(CounterPage::new, java.util.Collections.emptyMap()))
        .withSharedStoreChecks(false).build()) {
      engine.sharedStore(Counter.class, "off");
      assertTrue(!engine.storeChecks(), "set off, they stay off");
    }
  }

  /** A bean the basic JSON binding cannot write, as an app's class with no Jackson or JSON-B around. */
  public static class Opaque {
    private String text = "opaque";
  }

  @SharedScoped
  public static class Holder extends Store {
    final Signal<Opaque> value = createSignal(new Opaque());
  }

  static final class HolderPage extends LiveComponent<HolderPage> {
    @Override protected View setup() {
      Holder holder = useSharedStore(Holder.class, "h");
      return () -> T.page("w", T.div(Reactive.errored(() -> T.span("text:" + holder.value.get().text))
        .withFallback((err, reset) -> T.span("wire:" + (err.getMessage().contains("make the trip") ? "refused"
          : err.getMessage())))));
    }
  }

  /**
   * A shared value that could not cross between two servers as JSON reaches the page as an error, on one server
   * too, when the wire check is on as in every core test: a store kept so is ready to live on several servers one day.
   */
  @Test
  void aSharedValueThatCannotCrossAsJsonReachesThePageAsAnError() {
    try (Harness h = new Harness(HolderPage::new, b -> b.withJson(JsonBinding.basic()))) {
      String html = h.load();
      assertTrue(html.contains("wire:refused"), html);
    }
  }

  @Test
  void twoUsersInTwoBrowsersShareARoomAndAnotherRoomIsItsOwn() {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      BrowserStoreTest.Page alice = open(h, "a", "alice");
      BrowserStoreTest.Page bob = open(h, "a", "bob");
      BrowserStoreTest.Page carol = open(h, "b", "carol");
      assertTrue(bob.html.contains("room a:;"), bob.html);
      assertTrue(carol.html.contains("room b:;"), carol.html);
      int fromBob = bob.conn.size();
      int fromCarol = carol.conn.size();
      int fromAlice = alice.conn.size();
      post(alice, "hi");
      bob.awaitPatch(fromBob, "room a:hi;");
      alice.awaitPatch(fromAlice, "room a:hi;");
      Harness.eventually(() -> h.engine.shared.size() == 2, "one store per key");
      // Her own page may still be settling (its wire check lands late); what matters is that room a's post never
      // reaches it.
      List<Map<String, String>> heard = carol.conn.since(fromCarol, m -> "patch".equals(m.get("type")));
      assertTrue(heard.stream().noneMatch(m -> m.get("html").contains("hi")), "room b heard nothing: " + heard);
    }
  }

  @Test
  void itsCodeCannotReadAUser() {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      BrowserStoreTest.Page alice = open(h, "a", "alice");
      // From the first message on: the store's effect can run, and its patch go, before the page is done connecting.
      Harness.eventually(() -> {
        String html = alice.html;
        return html.contains("reached:refused;") || !alice.conn.since(0,
          m -> "patch".equals(m.get("type")) && m.get("html").contains("reached:refused;")).isEmpty();
      }, "auth() in the store is refused");
    }
  }

  @Test
  void aRoomNobodyHoldsEndsAndKeepsOnlyItsRetainedValues() {
    made.set(0);
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      BrowserStoreTest.Page alice = open(h, "c", "alice");
      int from = alice.conn.size();
      post(alice, "hello");
      alice.awaitPatch(from, "room c:hello;");
      from = alice.conn.size();
      alice.click("visit");
      alice.awaitPatch(from, "visits:1;");
      Store before = h.engine.shared.values().iterator().next().store;
      // The page's handlers hold it too, for as long as the tab lives: the tab goes.
      alice.bye();
      Harness.eventually(() -> h.engine.shared.isEmpty(), "the room ended after the grace window");
      BrowserStoreTest.Page again = open(h, "c", "bob");
      assertTrue(again.html.contains("room c:;visits:1;"), "only the retained value came back: " + again.html);
      Store after = h.engine.shared.values().iterator().next().store;
      assertNotSame(before, after, "a new instance");
      assertEquals(2, made.get());
    }
  }

  @Test
  void aComponentThatLeavesLetsGo() {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      BrowserStoreTest.Page alice = open(h, "d", "alice");
      SharedHub entry = h.engine.shared.values().iterator().next();
      Harness.eventually(() -> holders(entry) == 1, "the view holds it: " + holders(entry));
      int from = alice.conn.size();
      alice.click("leave");
      alice.awaitPatch(from, "away;");
      Harness.eventually(() -> holders(entry) == 0, "nothing holds it: " + holders(entry));
      Harness.eventually(() -> h.engine.shared.isEmpty(), "and it ends");
    }
  }

  /**
   * A store a component opened and let go, which then ended, is not kept by the tab that goes on: a tab that visits
   * many rooms keeps none of those that ended.
   */
  @Test
  void aStoreThatEndedIsNotKeptByTheTabThatUsedIt() {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      BrowserStoreTest.Page alice = open(h, "e", "alice");
      java.lang.ref.WeakReference<SharedHub> entry = new java.lang.ref.WeakReference<>(h.engine.shared.values().iterator().next());
      int from = alice.conn.size();
      alice.click("leave");
      alice.awaitPatch(from, "away;");
      Harness.eventually(() -> h.engine.shared.isEmpty(), "it ends");
      Harness.eventually(() -> {
        System.gc();
        return entry.get() == null;
      }, "nothing keeps the store that ended, while the tab goes on");
    }
  }

  static CountDownLatch saveGate = new CountDownLatch(0);
  static java.util.concurrent.CompletableFuture<String> saveResult = new java.util.concurrent.CompletableFuture<>();

  /** A room's visits, with an action that sets them once let through. */
  static final class SavingView extends LiveComponent<SavingView> {
    @Override protected View setup() {
      Room room = useSharedStore(Room.class, "f");
      var save = Reactive.action(() -> {
        saveGate.await(5, java.util.concurrent.TimeUnit.SECONDS);
        room.visits.set(42);
        return "saved";
      });
      return () -> T.div(T.span("visits:" + room.visits.get() + ";"),
        T.button("save").onClick(e -> save.run(null).whenComplete((v, error) -> saveResult.complete(
          error == null ? v : "failed"))));
    }
  }

  static final class SavingPage extends LiveComponent<SavingPage> {
    @Override protected View setup() {
      var shown = createSignal(true);
      return () -> T.page("s", T.div(shown.get() ? new SavingView() : T.span("away;"),
        T.button("leave").onClick(e -> shown.set(false))));
    }
  }

  /** An action whose write reaches a store that ended meanwhile fails: the write is lost, and it says so. */
  @Test
  void anActionWhoseStoreEndedBeforeItsWriteFails() throws Exception {
    saveGate = new CountDownLatch(1);
    saveResult = new java.util.concurrent.CompletableFuture<>();
    try (Harness h = BrowserStoreTest.harness(SavingPage::new)) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(h.engine, "/", BrowserStoreTest.withCookieAs(null, "alice"))
        .connect();
      assertTrue(alice.html.contains("visits:0;"), alice.html);
      alice.click("save");
      int from = alice.conn.size();
      alice.click("leave");
      alice.awaitPatch(from, "away;");
      Harness.eventually(() -> h.engine.shared.isEmpty(), "the room ended");
      saveGate.countDown();
      assertEquals("failed", saveResult.get(5, java.util.concurrent.TimeUnit.SECONDS));
    } finally {
      saveGate.countDown();
    }
  }

  /** Keeps snapshots in memory, and holds a save until let through. */
  static final class HeldStorage implements RetainedStateStorage {
    final java.util.Map<String, String> saved = new java.util.concurrent.ConcurrentHashMap<>();
    final CountDownLatch saving = new CountDownLatch(1);
    final CountDownLatch letThrough = new CountDownLatch(1);

    @Override public java.util.Optional<String> load(String id) {
      return java.util.Optional.ofNullable(saved.get(id));
    }

    @Override public void save(String id, String snapshot, java.time.Instant expiresAt) {
      saving.countDown();
      try {
        letThrough.await(5, java.util.concurrent.TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      saved.put(id, snapshot);
    }

    @Override public void delete(String id) {
      saved.remove(id);
    }
  }

  static volatile Room handle;

  /** Reads a room it got from elsewhere, holding nothing. */
  static final class HandlePage extends LiveComponent<HandlePage> {
    @Override protected View setup() {
      return () -> T.page("hp", T.span("msgs:" + String.join(",", handle.messages.get()) + ";"));
    }
  }

  /** A page that starts reading a store while it saves to end keeps it: it does not end under the page. */
  @Test
  void aStoreReadWhileItSavesToEndLivesOn() throws Exception {
    HeldStorage storage = new HeldStorage();
    try (Harness h = new Harness(HandlePage::new, b -> b.withReconnectGrace(java.time.Duration.ofMillis(150))
      .withRetainedStateStorage(storage))) {
      handle = h.engine.sharedStore(Room.class, "z");
      handle.visits.set(1);
      SharedHub entry = h.engine.shared.values().iterator().next();
      try {
        assertTrue(storage.saving.await(5, java.util.concurrent.TimeUnit.SECONDS), "nothing holds it: it saves to end");
        h.load();
        h.connect();
        assertTrue(h.html.contains("msgs:;"), h.html);
        Harness.eventually(() -> {
          int[] n = new int[1];
          entry.hub.host.hop(() -> n[0] = entry.hub.host.published().size());
          return n[0] > 0;
        }, "the page reads it");
      } finally {
        storage.letThrough.countDown();
      }
      int from = h.conn.size();
      handle.post("still here");
      h.awaitPatch(from, p -> p.contains("msgs:still here;"));
      assertTrue(!entry.ended && h.engine.shared.containsValue(entry), "it lives on");
    }
  }

  /** Keeps snapshots in memory; once holding, holds each save until its own latch lets it through. */
  static final class QueuedStorage implements RetainedStateStorage {
    final java.util.Map<String, String> saved = new java.util.concurrent.ConcurrentHashMap<>();
    volatile boolean holding;
    final List<CountDownLatch> entered = List.of(new CountDownLatch(1), new CountDownLatch(1));
    final List<CountDownLatch> letThrough = List.of(new CountDownLatch(1), new CountDownLatch(1));
    final AtomicInteger held = new AtomicInteger();

    @Override public java.util.Optional<String> load(String id) {
      return java.util.Optional.ofNullable(saved.get(id));
    }

    @Override public void save(String id, String snapshot, java.time.Instant expiresAt) {
      if (holding) {
        int n = held.getAndIncrement();
        if (n < 2) {
          entered.get(n).countDown();
          try {
            letThrough.get(n).await(5, java.util.concurrent.TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }
      saved.put(id, snapshot);
    }

    @Override public void delete(String id) {
      saved.remove(id);
    }
  }

  /**
   * A write while a store saves to end, which a checkpoint saves after that save: the store ends after the last save,
   * so the next start of its key has the write.
   */
  @Test
  void aStoreEndsAfterTheLastSaveQueued() throws Exception {
    QueuedStorage storage = new QueuedStorage();
    try (Harness h = new Harness(HandlePage::new, b -> b.withReconnectGrace(java.time.Duration.ofMillis(150))
      .withCheckpointInterval(java.time.Duration.ofMillis(20))
      .withRetainedStateStorage(storage))) {
      Room room = h.engine.sharedStore(Room.class, "q");
      room.visits.set(1);
      SharedHub entry = h.engine.shared.values().iterator().next();
      Harness.eventually(() -> !storage.saved.isEmpty(), "a checkpoint saved it");
      storage.holding = true;
      try {
        assertTrue(storage.entered.get(0).await(5, java.util.concurrent.TimeUnit.SECONDS), "it saves to end");
        room.visits.set(2);
        Harness.eventually(() -> {
          boolean[] queued = new boolean[1];
          entry.hub.host.hop(() -> queued[0] = room.visits.get() == 2 && !entry.hub.snapshot.dirty);
          return queued[0];
        }, "a checkpoint queued a save of the write, after the one it ends with");
        storage.letThrough.get(0).countDown();
        assertTrue(storage.entered.get(1).await(5, java.util.concurrent.TimeUnit.SECONDS), "the checkpoint's save runs");
        // Its own save is done, the checkpoint's is not: a lookup now gets the store as it is.
        Thread.sleep(100);
        Room again = h.engine.sharedStore(Room.class, "q");
        Harness.eventually(() -> again.visits.get() == 2, "the write is there: " + again.visits.get());
      } finally {
        storage.letThrough.get(0).countDown();
        storage.letThrough.get(1).countDown();
      }
    }
  }

  /** A store that runs an action of its own, as one that saves somewhere when asked: its write is held meanwhile. */
  @SharedScoped
  public static class Saver extends Store {
    static volatile java.util.concurrent.CompletableFuture<Void> gate;
    final Signal<Integer> visits = createRetained(0);
    final Signal<Integer> asked = createSignal(0);
    final Action<Integer, Void> save = Reactive.action((Integer v) -> {
      visits.set(v);
      gate.join();
    });

    public Saver() {
      createEffect(asked::get, v -> {
        if (v > 0) {
          save.run(v);
        }
        return null;
      });
    }
  }

  /** Counts its saves, keeping the last of each in memory. */
  static final class CountingStorage implements RetainedStateStorage {
    final java.util.Map<String, String> saved = new java.util.concurrent.ConcurrentHashMap<>();
    final AtomicInteger saves = new AtomicInteger();

    @Override public java.util.Optional<String> load(String id) {
      return java.util.Optional.ofNullable(saved.get(id));
    }

    @Override public void save(String id, String snapshot, java.time.Instant expiresAt) {
      saves.incrementAndGet();
      saved.put(id, snapshot);
    }

    @Override public void delete(String id) {
      saved.remove(id);
    }
  }

  /**
   * A store nothing reads, with a write of its own held by an action still running: it stays until the write lands,
   * as the write would be lost with it, and saves once more then, not again each time nothing has read it for a while.
   */
  @Test
  void aStoreWithAWriteHeldEndsOnceTheWriteLanded() throws Exception {
    Saver.gate = new java.util.concurrent.CompletableFuture<>();
    CountingStorage storage = new CountingStorage();
    try (Harness h = new Harness(HandlePage::new, b -> b.withReconnectGrace(java.time.Duration.ofMillis(30))
      .withRetainedStateStorage(storage))) {
      Saver saver = h.engine.sharedStore(Saver.class, "s");
      SharedHub entry = h.engine.shared.values().iterator().next();
      saver.asked.set(7);
      Harness.eventually(() -> {
        boolean[] holding = new boolean[1];
        entry.hub.host.hop(() -> holding[0] = entry.hub.rt.holding());
        return holding[0];
      }, "the action holds its write");
      Thread.sleep(400);
      assertTrue(h.engine.shared.containsValue(entry), "it lives while its write is held");
      assertTrue(storage.saves.get() <= 1, "saved " + storage.saves.get() + " times while it waited for the write");
      Saver.gate.complete(null);
      Harness.eventually(() -> !h.engine.shared.containsValue(entry), "it ends once the write landed");
      Saver again = h.engine.sharedStore(Saver.class, "s");
      Harness.eventually(() -> again.visits.get() == 7, "the write was saved: " + again.visits.get());
    } finally {
      Saver.gate.complete(null);
    }
  }

  /**
   * Checkpoints while a store's own write is held save what the store has once, not again at each interval, and save
   * again once the write landed.
   */
  @Test
  void checkpointsWhileAWriteIsHeldSaveOnceAndAgainWhenItLands() throws Exception {
    Saver.gate = new java.util.concurrent.CompletableFuture<>();
    CountingStorage storage = new CountingStorage();
    try (Harness h = new Harness(HandlePage::new, b -> b.withReconnectGrace(java.time.Duration.ofSeconds(30))
      .withCheckpointInterval(java.time.Duration.ofMillis(20))
      .withRetainedStateStorage(storage))) {
      Saver saver = h.engine.sharedStore(Saver.class, "s");
      SharedHub entry = h.engine.shared.values().iterator().next();
      saver.asked.set(7);
      Harness.eventually(() -> {
        boolean[] holding = new boolean[1];
        entry.hub.host.hop(() -> holding[0] = entry.hub.rt.holding());
        return holding[0];
      }, "the action holds its write");
      Thread.sleep(400);
      assertTrue(storage.saves.get() <= 1, "saved " + storage.saves.get() + " times while it waited for the write");
      int before = storage.saves.get();
      Saver.gate.complete(null);
      Harness.eventually(() -> storage.saves.get() > before && String.valueOf(storage.saved.values()).contains("7"),
        "the write is saved once it landed: " + storage.saved);
    } finally {
      Saver.gate.complete(null);
    }
  }

  /** A key whose equals compares its id alone: two of them with other names are equal. */
  public static final class RoomKey {
    private final long id;
    private final String name;

    RoomKey(long id, String name) {
      this.id = id;
      this.name = name;
    }

    public long getId() {
      return id;
    }

    public String getName() {
      return name;
    }

    @Override public boolean equals(Object o) {
      return o instanceof RoomKey && ((RoomKey) o).id == id;
    }

    @Override public int hashCode() {
      return Long.hashCode(id);
    }

    @Override public String toString() {
      return "RoomKey(" + id + ", " + name + ")";
    }
  }

  /**
   * Retained State is found by a key's fields, so a key equal to an earlier one whose fields differ, which would find
   * other state once the store started again, fails under the checks: while the store lives and after it ended.
   */
  @Test
  void anEqualKeyWithOtherFieldsFails() {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      h.engine.sharedStore(Room.class, new RoomKey(1, "first")).visits.set(3);
      h.engine.sharedStore(Room.class, new RoomKey(1, "first"));
      IllegalArgumentException live = assertThrows(IllegalArgumentException.class,
        () -> h.engine.sharedStore(Room.class, new RoomKey(1, "renamed")));
      assertTrue(live.getMessage().contains("their fields differ"), live.getMessage());
      Harness.eventually(() -> h.engine.shared.isEmpty(), "the room ended");
      assertThrows(IllegalArgumentException.class, () -> h.engine.sharedStore(Room.class, new RoomKey(1, "renamed")),
        "and after it ended");
      Room again = h.engine.sharedStore(Room.class, new RoomKey(1, "first"));
      Harness.eventually(() -> again.visits.get() == 3, "the key as it was finds its state: " + again.visits.get());
    }
  }

  /** Keys that are equal find the same retained state, though their entries came in another order. */
  @Test
  void equalKeysRestoreTheSameRetainedState() {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      java.util.Map<String, Object> first = new java.util.LinkedHashMap<>();
      first.put("team", "red");
      first.put("tags", new java.util.LinkedHashSet<>(List.of("x", "y")));
      java.util.Map<String, Object> second = new java.util.LinkedHashMap<>();
      second.put("tags", new java.util.LinkedHashSet<>(List.of("y", "x")));
      second.put("team", "red");
      assertEquals(first, second);
      h.engine.sharedStore(Room.class, first).visits.set(42);
      Harness.eventually(() -> h.engine.shared.isEmpty(), "the room ended, saving its visits");
      Room again = h.engine.sharedStore(Room.class, second);
      Harness.eventually(() -> again.visits.get() == 42, "the equal key has them back: " + again.visits.get());
    }
  }

  @Test
  void codeOutsideAnyTabWritesToARoom() {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      BrowserStoreTest.Page alice = open(h, "e", "alice");
      int from = alice.conn.size();
      Room room = h.engine.sharedStore(Room.class, "e");
      assertSame(h.engine.shared.values().iterator().next().store, room);
      Thread writer = new Thread(() -> room.post("from a listener"));
      writer.start();
      alice.awaitPatch(from, "room e:from a listener;");
    }
  }

  private static int acks;

  /** Types text into the page's post field, without waiting for a patch of its own. */
  private static void post(BrowserStoreTest.Page page, String text) {
    String ack = "p" + (++acks);
    int from = page.conn.size();
    page.engine.onMessage(page.conn, j2act.internal.json.Json.object("type", "event", "id", ack, "handler",
      Harness.handlerOn(page.html, "change", "post"), "value", text));
    page.conn.await(from, m -> "ack".equals(m.get("type")) && ack.equals(m.get("id")));
  }

  private static int holders(SharedHub entry) {
    synchronized (entry) {
      return entry.holders;
    }
  }

  /** Looks up another key from its constructor, once the other key's maker is inside its own. */
  @SharedScoped
  public static class Linked extends Store {
    static volatile J2Act engine;
    static volatile CountDownLatch bothIn;
    final Signal<Integer> n = createSignal(0);

    public Linked() {
      int key = (Integer) sharedKey();
      if (key >= 64) {
        bothIn.countDown();
        try {
          bothIn.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        engine.sharedStore(Linked.class, key - 64);
      }
    }
  }

  /**
   * Two stores made at once, each looking up a store of another key from its constructor, in no cycle: neither waits
   * for the other, as each key is made under its own lock, never one it shares with other keys.
   */
  @Test
  void storesMadeAtOnceThatLookUpOtherKeysNeverWaitForEachOther() throws Exception {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      for (int round = 0; round < 64; round++) {
        Linked.engine = h.engine;
        Linked.bothIn = new CountDownLatch(2);
        int a = 64 + 2 * round;
        int b = a + 1;
        java.util.concurrent.CompletableFuture<?> first = java.util.concurrent.CompletableFuture.runAsync(
          () -> h.engine.sharedStore(Linked.class, a));
        java.util.concurrent.CompletableFuture<?> second = java.util.concurrent.CompletableFuture.runAsync(
          () -> h.engine.sharedStore(Linked.class, b));
        java.util.concurrent.CompletableFuture.allOf(first, second).get(10, java.util.concurrent.TimeUnit.SECONDS);
      }
    }
  }

  /** Fails its constructor while failNext is set. */
  @SharedScoped
  public static class Fragile extends Store {
    static volatile boolean failNext;
    final Signal<Integer> kept = createRetained(0);

    public Fragile() {
      if (failNext) {
        failNext = false;
        throw new IllegalStateException("fails on purpose");
      }
    }
  }

  /** A store whose making failed leaves its Retained State where it was, for the next lookup to restore. */
  @Test
  void aStoreThatFailedToStartKeepsItsRetainedState() {
    CountingStorage storage = new CountingStorage();
    try (Harness h = new Harness(RoomPage::new, b -> b.withReconnectGrace(Duration.ofMillis(150))
        .withRetainedStateStorage(storage))) {
      h.engine.sharedStore(Fragile.class, "f").kept.set(5);
      Harness.eventually(() -> h.engine.shared.isEmpty() && !storage.saved.isEmpty(), "it ended and saved");
      Fragile.failNext = true;
      assertThrows(RuntimeException.class, () -> h.engine.sharedStore(Fragile.class, "f"));
      Fragile again = h.engine.sharedStore(Fragile.class, "f");
      Harness.eventually(() -> again.kept.get() == 5, "its state came back: " + again.kept.get());
    } finally {
      Fragile.failNext = false;
    }
  }

  /**
   * Where the checks are on because the first store class loads from a class folder, as a test's do, the very first
   * keyed lookup is checked too: a key equal to it with other fields fails, rather than becoming what others compare to.
   */
  @Test
  void theFirstKeyedLookupIsCheckedWhenAStoreClassTurnsTheChecksOn() {
    try (J2Act engine = J2Act.builder(p -> new PageMatch(CounterPage::new, java.util.Collections.emptyMap())).build()) {
      engine.sharedStore(Room.class, new RoomKey(1, "first"));
      assertThrows(IllegalArgumentException.class, () -> engine.sharedStore(Room.class, new RoomKey(1, "second")));
    }
  }

  /** Keys Java tells apart are told apart in storage: -0.0 and 0.0 are not equal, so they find different state. */
  @Test
  void negativeAndPositiveZeroKeysFindDifferentState() {
    try (Harness h = BrowserStoreTest.harness(RoomPage::new)) {
      assertTrue(!SharedHub.storageId(h.engine, Room.class, -0.0).equals(SharedHub.storageId(h.engine, Room.class, 0.0)));
      assertTrue(!SharedHub.storageId(h.engine, Room.class, -0.0f).equals(SharedHub.storageId(h.engine, Room.class, 0.0f)));
      assertEquals(SharedHub.storageId(h.engine, Room.class, 1.5), SharedHub.storageId(h.engine, Room.class, 1.5));
    }
  }
}
