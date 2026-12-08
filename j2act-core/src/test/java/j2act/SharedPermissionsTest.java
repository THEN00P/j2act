package j2act;

import static j2act.Reactive.createSignal;
import static j2act.Reactive.createStore;
import static j2act.Reactive.useSharedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import j2act.internal.json.Json;

/**
 * ADR 0037: permissions are what was rendered. A button shows when the page's user may use it, and a click on it runs
 * only if what it was rendered from is still so where the store is, even when the page has not heard of a change yet.
 */
class SharedPermissionsTest {

  public static class Message {
    private long id;
    private String owner;
    private String text;

    Message() {
    }

    Message(long id, String owner, String text) {
      this.id = id;
      this.owner = owner;
      this.text = text;
    }

    public long getId() {
      return id;
    }

    public String getOwner() {
      return owner;
    }

    public String getText() {
      return text;
    }

    public void setText(String text) {
      this.text = text;
    }
  }

  @SharedScoped
  public static class Chat extends Store {
    final Stored<List<Message>> messages = createStore(new ArrayList<>(Arrays.asList(
      new Message(1, "alice", "one"), new Message(2, "bob", "two"))));
    final Stored<Set<String>> admins = createStore(new LinkedHashSet<>(Arrays.asList("alice")));

    void delete(long id) {
      messages.update(list -> list.removeIf(m -> m.getId() == id));
    }
  }

  /** A message's buttons: delete for an admin, edit for its owner, each a component of its own. */
  static final class MessageRow extends LiveComponent<MessageRow> {
    private final long id;

    MessageRow(long id) {
      this.id = id;
    }

    @Override protected View setup() {
      Chat chat = useSharedStore(Chat.class, "room");
      String user = Reactive.auth().name();
      return () -> {
        Message m = chat.messages.get().stream().filter(x -> x.getId() == id).findFirst().orElse(null);
        if (m == null) {
          return T.span("gone" + id + ";");
        }
        return T.div(
          T.span("m" + id + ":" + m.getText() + ";"),
          new AdminButton(id),
          user.equals(m.getOwner()) ? T.button("edit" + id).onClick(e -> chat.messages.update(list -> {
            for (Message x : list) {
              if (x.getId() == id) {
                x.setText(x.getText() + "!");
              }
            }
          })) : null);
      };
    }
  }

  /** What decides the delete button is read here: whether this page's user is an admin. */
  static final class AdminButton extends LiveComponent<AdminButton> {
    private final long id;

    AdminButton(long id) {
      this.id = id;
    }

    @Override protected View setup() {
      Chat chat = useSharedStore(Chat.class, "room");
      String user = Reactive.auth().name();
      return () -> chat.admins.get().contains(user) ? T.div(T.button("delete" + id).onClick(e -> chat.delete(id)))
        : T.div();
    }
  }

  static final class ChatPage extends LiveComponent<ChatPage> {
    @Override protected View setup() {
      Chat chat = useSharedStore(Chat.class, "room");
      return () -> T.page("c", T.div(
        T.each(chat.messages.get().stream().map(Message::getId).collect(Collectors.toList()),
          id -> new MessageRow(id).withKey(id)),
        new Count()));
    }
  }

  /**
   * How many messages, in a region of its own, as an enhanced build cuts a text child: a size read where the rows are
   * would make a click in one wait for any post, as how many there are may decide what shows.
   */
  static final class Count extends LiveComponent<Count> {
    @Override protected View setup() {
      Chat chat = useSharedStore(Chat.class, "room");
      return () -> T.span("count:" + chat.messages.get().size() + ";");
    }
  }

  private static BrowserStoreTest.Page open(Harness h, String user) {
    return new BrowserStoreTest.Page(h.engine, "/", BrowserStoreTest.withCookieAs(null, user)).connect();
  }

  /** Holds the tab's lane until released, so what is sent to it meanwhile waits in order behind this. */
  private static CountDownLatch block(Harness h, BrowserStoreTest.Page page) throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch blocked = new CountDownLatch(1);
    h.engine.tab(page.tab).post(() -> {
      blocked.countDown();
      try {
        release.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    assertTrue(blocked.await(5, TimeUnit.SECONDS));
    return release;
  }

  /**
   * Waits until the store's lane ended the job that wrote: a click is checked against what the store published, which
   * it does when that job ends, not when its value changed.
   */
  private static void published(Harness h) {
    for (SharedHub hub : h.engine.shared.values()) {
      hub.hub.host.hop(() -> { });
    }
  }

  private static int acks;

  /** Clicks, and answers whether the server ran the handler. */
  private static String clickWithoutWaiting(BrowserStoreTest.Page page, String label) {
    String id = "c" + (++acks);
    page.engine.onMessage(page.conn, Json.object("type", "event", "id", id, "handler", Harness.clickOn(page.html, label),
      "value", ""));
    return id;
  }

  private static boolean ran(BrowserStoreTest.Page page, String ack) {
    java.util.Map<String, String> reply = page.conn.await(0, m -> "ack".equals(m.get("type")) && ack.equals(m.get("id")));
    return "true".equals(reply.get("ok"));
  }

  private static List<Long> ids(Chat chat) {
    return chat.messages.get().stream().map(Message::getId).collect(Collectors.toList());
  }

  @SharedScoped
  public static class Switch extends Store {
    final Signal<Boolean> on = createSignal(true);
    final Signal<Integer> version = createSignal(0);
  }

  static final java.util.concurrent.atomic.AtomicInteger SWITCHED = new java.util.concurrent.atomic.AtomicInteger();
  static final java.util.concurrent.atomic.AtomicInteger SAW_OFF = new java.util.concurrent.atomic.AtomicInteger();

  /** A button shown while the switch is on, under a large text, so a patch can fill what the client may be behind by. */
  static final class SwitchPage extends LiveComponent<SwitchPage> {
    @Override protected View setup() {
      Switch sw = useSharedStore(Switch.class, "s");
      return () -> T.page("s", T.span(sw.version.get() + ";" + "x".repeat(40_000)),
        sw.on.get() ? T.button("act").onClick(e -> SWITCHED.incrementAndGet()) : T.span("off"));
    }
  }

  private static long lastNumber(Harness.FakeConnection conn) {
    long last = 0;
    for (java.util.Map<String, String> m : conn.since(0, x -> x.get("n") != null)) {
      last = Math.max(last, Long.parseLong(m.get("n")));
    }
    return last;
  }

  /** Runs on the tab's lane and waits for it: what was posted before has run. */
  private static void drain(Tab tab) {
    java.util.concurrent.CompletableFuture<Void> lane = new java.util.concurrent.CompletableFuture<>();
    tab.post(() -> lane.complete(null));
    lane.join();
  }

  /**
   * A revocation the page rendered while its socket was full, so the patch removing the button waits for room: a click
   * on that button is refused, the latest render deciding, though a page's own change keeps a button working until its
   * patch goes (ADR 0032).
   */
  @Test
  void aButtonAnotherRevokedIsRefusedThoughItsPatchWaitsForRoom() {
    SWITCHED.set(0);
    try (Harness h = new Harness(SwitchPage::new, b -> b.withMaxUnacknowledged(1000))) {
      h.load();
      h.connect();
      h.engine.onMessage(h.conn, "{\"type\":\"seen\",\"n\":" + lastNumber(h.conn) + "}");
      Tab tab = h.engine.liveTab(h.token);
      Harness.eventually(() -> tab.unacknowledged() == 0, "everything so far is acknowledged");
      String button = Harness.clickOn(h.html, "act");
      Switch sw = h.engine.sharedStore(Switch.class, "s");
      int from = h.conn.size();
      sw.version.set(1);
      h.awaitPatch(from, p -> p.contains("1;"));
      sw.on.set(false);
      Harness.eventually(() -> {
        boolean[] caught = new boolean[1];
        tab.host.hop(() -> caught[0] = tab.host.mirrors.behind() == null && tab.host.mirrors.othersApplied >= 2);
        return caught[0];
      }, "the page has the revocation");
      drain(tab);
      assertEquals(0, h.conn.since(from, m -> "patch".equals(m.get("type")) && m.get("html").contains("off")).size(),
        "the patch waits for room");
      h.click(button);
      assertEquals(0, SWITCHED.get(), "the latest render has no such button");
    }
  }

  /**
   * A state the page already has, said again, as a page that shows again gets its values, is no revision by another:
   * a button the page's own change removed keeps working until its patch goes (Handlers.eligible).
   */
  @Test
  void aStateSaidAgainIsNoNewRevision() {
    try (Harness h = new Harness(SwitchPage::new)) {
      h.load();
      h.connect();
      Tab tab = h.engine.liveTab(h.token);
      Switch sw = h.engine.sharedStore(Switch.class, "s");
      int from = h.conn.size();
      sw.version.set(1);
      h.awaitPatch(from, p -> p.contains("1;"));
      long[] counts = new long[2];
      tab.host.hop(() -> {
        counts[0] = tab.host.mirrors.othersApplied;
        for (Cell cell : tab.host.mirrors.readCells()) {
          Published.State state = cell.tab.host.lastState(cell);
          tab.host.mirrors.apply(cell.tab.host, state.revision,
            java.util.Collections.singletonList(new Published.Update(cell, state)));
        }
        counts[1] = tab.host.mirrors.othersApplied;
      });
      assertTrue(counts[0] > 0, "the write was another's");
      assertEquals(counts[0], counts[1], "the same states again are nothing new");
    }
  }

  /** A client module's callback waits for the page to catch up as a click does, and runs on what is true now. */
  @Test
  void aClientCallbackWaitsForThePageToCatchUp() throws Exception {
    SWITCHED.set(0);
    SAW_OFF.set(0);
    try (Harness h = new Harness(CallbackPage::new)) {
      h.load();
      h.connect();
      String fn = Harness.find(h.html, "&quot;\\$fn&quot;:&quot;([^&]+)&quot;");
      Tab tab = h.engine.liveTab(h.token);
      Switch sw = h.engine.sharedStore(Switch.class, "s");
      CountDownLatch release = new CountDownLatch(1);
      CountDownLatch blocked = new CountDownLatch(1);
      tab.post(() -> {
        blocked.countDown();
        try {
          release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      assertTrue(blocked.await(5, TimeUnit.SECONDS));
      h.send("type", "callback", "handler", fn, "args", "[1]");
      sw.on.set(false);
      Harness.eventually(() -> !sw.on.get(), "the store has it");
      published(h);
      release.countDown();
      Harness.eventually(() -> SWITCHED.get() + SAW_OFF.get() == 1, "the callback ran");
      assertEquals(1, SAW_OFF.get(), "it ran on what the store has");
    }
  }

  static final class CallbackPage extends LiveComponent<CallbackPage> {
    @Override protected View setup() {
      Switch sw = useSharedStore(Switch.class, "s");
      var meter = Reactive.createClient(ClientTest.Meter.class);
      var export = Reactive.createUpload();
      return () -> T.page("cb", T.div().withId("meter").withClient(meter.mount("v", v -> {
        if (sw.on.get()) {
          SWITCHED.incrementAndGet();
        } else {
          SAW_OFF.incrementAndGet();
        }
      }, T.span("legend"), export)), T.span(sw.on.get() ? "on" : "off"));
    }
  }

  @SharedScoped
  public static class Ratio extends Store {
    final Signal<Integer> n = createSignal(0);
    final Stored<List<String>> words = createStore(new ArrayList<>());
  }

  static final class RatioPage extends LiveComponent<RatioPage> {
    @Override protected View setup() {
      Ratio r = useSharedStore(Ratio.class, "r");
      return () -> T.page("r", T.span("n:" + r.n.get() + ";words:" + String.join(",", r.words.get()) + ";"),
        T.button("go").onClick(e -> {
          r.n.set(10);
          r.n.update(x -> 1000 / x);
          r.words.set(new ArrayList<>(List.of("a")));
          r.words.update(list -> list.set(0, list.get(0) + "b"));
        }));
    }
  }

  /**
   * The check that runs a shared value's update twice gives it what the update itself gets: what the same handler
   * wrote before it, not what was there before the handler.
   */
  @Test
  void anUpdateAfterAWriteRunsTwiceOnWhatItGets() {
    try (Harness h = new Harness(RatioPage::new)) {
      h.load();
      h.connect();
      int from = h.conn.size();
      h.click(Harness.clickOn(h.html, "go"));
      h.awaitPatch(from, p -> p.contains("n:100;words:ab;"));
    }
  }

  static final java.util.concurrent.atomic.AtomicInteger FAIL_IDENTITY = new java.util.concurrent.atomic.AtomicInteger();

  /**
   * An event that fails before its handler runs, as when the identity provider throws, is refused, and the events
   * queued behind it still run.
   */
  @Test
  void anEventFailingBeforeItsHandlerLetsTheOnesBehindItRun() throws Exception {
    SWITCHED.set(0);
    FAIL_IDENTITY.set(0);
    try (Harness h = new Harness(SwitchPage::new, b -> b.withIdentity(ex -> {
      if (FAIL_IDENTITY.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        throw new IllegalStateException("identity provider down");
      }
      return AuthCtx.of("alice", java.util.Collections.emptySet());
    }))) {
      h.load();
      h.connect();
      Tab tab = h.engine.liveTab(h.token);
      Switch sw = h.engine.sharedStore(Switch.class, "s");
      String button = Harness.clickOn(h.html, "act");
      CountDownLatch release = new CountDownLatch(1);
      CountDownLatch blocked = new CountDownLatch(1);
      tab.post(() -> {
        blocked.countDown();
        try {
          release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      assertTrue(blocked.await(5, TimeUnit.SECONDS));
      int from = h.conn.size();
      h.send("type", "event", "id", "e1", "handler", button, "value", "");
      h.send("type", "event", "id", "e2", "handler", button, "value", "");
      // The page is behind when they come, so they queue behind the first one's catching up.
      sw.version.set(1);
      Harness.eventually(() -> sw.version.get() == 1, "the store has it");
      published(h);
      FAIL_IDENTITY.set(1);
      release.countDown();
      java.util.Map<String, String> first = h.conn.await(from, m -> "ack".equals(m.get("type")) && "e1".equals(m.get("id")));
      java.util.Map<String, String> second = h.conn.await(from, m -> "ack".equals(m.get("type")) && "e2".equals(m.get("id")));
      assertEquals("false", first.get("ok"), "the first one failed");
      assertEquals("true", second.get("ok"), "the second one ran");
      assertEquals(1, SWITCHED.get());
    }
  }

  @Test
  void aClickFromBeforeARevocationTheStoreHasIsRefused() throws Exception {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      assertTrue(alice.html.contains("delete1") && alice.html.contains("delete2"), alice.html);
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      CountDownLatch release = block(h, alice);
      String click = clickWithoutWaiting(alice, "delete2");
      // Alice stops being an admin, at the store, while her page still shows her the button.
      chat.admins.update(set -> set.remove("alice"));
      Harness.eventually(() -> !chat.admins.get().contains("alice"), "the store has it");
      published(h);
      release.countDown();
      assertFalse(ran(alice, click), "the click waited for the page to catch up, and its button was gone");
      // It waited once, or the page caught up before it reached the page's lane, the click and the store's revision
      // coming from two threads: refused either way.
      assertTrue(h.engine.stats.heldEvents.get() <= 1, h.engine.stats.heldEvents.get() + " waits");
      assertEquals(Arrays.asList(1L, 2L), ids(chat), "nothing was deleted");
      Harness.eventually(() -> alice.conn.since(0, m -> "patch".equals(m.get("type"))).size() >= 2,
        "the page catches up: both delete buttons go");
    }
  }

  @SharedScoped
  public static class Grants extends Store {
    final Stored<java.util.Map<String, String>> permissions = createStore(new java.util.LinkedHashMap<>(
      java.util.Map.of("alice", "admin")));
    final Signal<Integer> resets = createSignal(0);
    final Stored<List<String>> blocked = createStore(new ArrayList<>());
    final Signal<Integer> posts = createSignal(0);
  }

  /** The button shows while the page's user has a key in the map: asking whether it is there decides it. */
  static final class GrantsPage extends LiveComponent<GrantsPage> {
    @Override protected View setup() {
      Grants grants = useSharedStore(Grants.class, "room");
      String user = Reactive.auth().name();
      return () -> T.page("g", T.div(grants.permissions.get().containsKey(user)
        ? T.button("reset").onClick(e -> grants.resets.update(n -> n + 1)) : T.span("no reset"),
        !grants.blocked.get().contains(user)
        ? T.button("post").onClick(e -> grants.posts.update(n -> n + 1)) : T.span("blocked")));
    }
  }

  /** A button that shows because a list does not hold the user is refused once it does: the search read its end. */
  @Test
  void aClickFromBeforeTheUserWasBlockedIsRefused() throws Exception {
    try (Harness h = BrowserStoreTest.harness(GrantsPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      assertTrue(alice.html.contains("post"), alice.html);
      Grants grants = h.engine.sharedStore(Grants.class, "room");
      CountDownLatch release = block(h, alice);
      String click = clickWithoutWaiting(alice, "post");
      grants.blocked.update(list -> list.add("alice"));
      Harness.eventually(() -> grants.blocked.get().contains("alice"), "the store has it");
      published(h);
      release.countDown();
      assertFalse(ran(alice, click), "the click waited for the page to catch up, and its button was gone");
      assertEquals(0, grants.posts.get().intValue(), "nothing ran");
    }
  }

  /** A button that shows because a map has a key is refused once the key went, as one read with get(...) is. */
  @Test
  void aClickFromBeforeAKeyWentIsRefused() throws Exception {
    try (Harness h = BrowserStoreTest.harness(GrantsPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      assertTrue(alice.html.contains("reset"), alice.html);
      Grants grants = h.engine.sharedStore(Grants.class, "room");
      CountDownLatch release = block(h, alice);
      String click = clickWithoutWaiting(alice, "reset");
      grants.permissions.update(map -> map.remove("alice"));
      Harness.eventually(() -> !grants.permissions.get().containsKey("alice"), "the store has it");
      published(h);
      release.countDown();
      assertFalse(ran(alice, click), "the click waited for the page to catch up, and its button was gone");
      assertEquals(0, grants.resets.get().intValue(), "nothing ran");
    }
  }

  @Test
  void aNewMessageDoesNotRefuseAClickOnAnother() throws Exception {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      CountDownLatch release = block(h, alice);
      String click = clickWithoutWaiting(alice, "delete2");
      chat.messages.update(list -> list.add(new Message(3, "bob", "three")));
      Harness.eventually(() -> chat.messages.get().size() == 3, "the store has it");
      release.countDown();
      assertTrue(ran(alice, click), "the click ran");
      Harness.eventually(() -> ids(chat).equals(Arrays.asList(1L, 3L)), "message 2 went: " + ids(chat));
      // It waited for the page to have the new message, or the page had it first: it ran either way.
      assertTrue(h.engine.stats.heldEvents.get() <= 1, h.engine.stats.heldEvents.get() + " waits");
    }
  }

  @SharedScoped
  public static class Gate extends Store {
    final Signal<Boolean> allow = Reactive.createSignal(true);
    final Stored<List<String>> members = Reactive.createStore(new ArrayList<>(List.of("alice")));

    boolean allows() {
      return BY_STORE ? members.get().contains("alice") : allow.get();
    }

    void revoke() {
      if (BY_STORE) {
        members.update(list -> list.remove("alice"));
      } else {
        allow.set(false);
      }
    }
  }

  static volatile CountDownLatch LOADING;
  static volatile boolean REGIONS;
  static volatile boolean BY_STORE;
  static final java.util.concurrent.atomic.AtomicInteger GATED = new java.util.concurrent.atomic.AtomicInteger();

  /** A button the store's flag allows, beside a label whose load the revocation starts. */
  static final class HeldPage extends LiveComponent<HeldPage> {
    @Override protected View setup() {
      Gate gate = useSharedStore(Gate.class, "g");
      var label = Reactive.createMemo(() -> {
        boolean allowed = gate.allows();
        return Reactive.async(() -> {
          CountDownLatch loading = LOADING;
          if (!allowed && loading != null) {
            loading.await(5, TimeUnit.SECONDS);
          }
          return allowed ? "allowed" : "revoked";
        });
      });
      if (REGIONS) {
        return () -> T.page("h", T.div(j2act.internal.regions.Regions.of(() -> T.span("label:" + label.get() + ";")),
          j2act.internal.regions.Regions.of(() -> gate.allows() ? T.button("act").onClick(e -> GATED.incrementAndGet()) : null),
          T.button("release").onClick(e -> {
            CountDownLatch loading = LOADING;
            if (loading != null) {
              loading.countDown();
            }
          })));
      }
      return () -> T.page("h", T.div(T.span("label:" + label.get() + ";"),
        gate.allows() ? T.button("act").onClick(e -> GATED.incrementAndGet()) : null));
    }
  }

  /**
   * A revocation that starts a load holds the page's render, so the page keeps its old button though it has the new
   * revision: a click on it waits until the render goes, and is refused then, its button gone.
   */
  @Test
  void aClickWaitsForARenderHeldBackByALoadTheRevocationStarted() throws Exception {
    clickDuringAHeldRender(false, false, false);
  }

  /** The same with the button and the label in regions of their own: the button's region waits in the same hold. */
  @Test
  void aClickInARegionWaitsForARenderHeldBackByALoadTheRevocationStarted() throws Exception {
    clickDuringAHeldRender(true, false, false);
  }

  /** The same with the right in a store's list: the hold takes in what the store's copy wrote. */
  @Test
  void aClickWaitsForARenderHeldBackByALoadAStoresRevisionStarted() throws Exception {
    clickDuringAHeldRender(true, true, false);
  }

  /**
   * A load that waits on a click after the one waiting for it: that click runs meanwhile, so the load lands, and the
   * first click is decided on what the page then shows.
   */
  @Test
  void aClickWaitingForAHeldRenderLetsTheClicksAfterItRun() throws Exception {
    clickDuringAHeldRender(true, false, true);
  }

  /**
   * Clicks waiting for a render a load holds count toward the events a tab may have waiting: a client that keeps
   * clicking while the load never ends has the clicks over the bound refused, and the tab keeps no more of them.
   */
  @Test
  void clicksWaitingForAHeldRenderAreBounded() throws Exception {
    GATED.set(0);
    try (Harness h = new Harness(HeldPage::new, b -> b
      .withReconnectGrace(java.time.Duration.ofMillis(150))
      .withMaxQueuedEvents(5)
      .withIdentity(ex -> ex.cookie("user").map(u -> AuthCtx.of(u, java.util.Collections.emptySet()))
        .orElse(AuthCtx.anonymous())))) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Gate gate = h.engine.sharedStore(Gate.class, "g");
      CountDownLatch loading = new CountDownLatch(1);
      LOADING = loading;
      try {
        gate.revoke();
        Harness.eventually(() -> !gate.allows(), "the store has it");
        published(h);
        Tab tab = h.engine.liveTab(alice.token);
        Harness.eventually(() -> {
          boolean[] held = new boolean[1];
          tab.host.hop(() -> held[0] = tab.rt.holding());
          return held[0];
        }, "the render is held");
        List<String> clicks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
          clicks.add(clickWithoutWaiting(alice, "act"));
          int n = i + 1;
          long[] waiting = new long[1];
          Harness.eventually(() -> {
            tab.host.hop(() -> waiting[0] = tab.awaitingRender());
            return waiting[0] == n;
          }, "the click waits for the render");
        }
        String over = clickWithoutWaiting(alice, "act");
        assertFalse(ran(alice, over), "a click over the bound is refused at once");
        long[] waiting = new long[1];
        tab.host.hop(() -> waiting[0] = tab.awaitingRender());
        assertEquals(5, waiting[0], "the tab keeps no more than the bound");
        loading.countDown();
        for (String click : clicks) {
          assertFalse(ran(alice, click), "refused once the render went: its button is gone");
        }
        assertEquals(0, tab.waitingEvents(), "none left counted");
        assertEquals(0, GATED.get());
      } finally {
        LOADING = null;
        loading.countDown();
      }
    }
  }

  static volatile CountDownLatch SLOW_STARTED;
  static volatile CountDownLatch SLOW_RELEASE;

  /** A handler that runs until the test lets it go, and one beside it. */
  static final class SlowPage extends LiveComponent<SlowPage> {
    @Override protected View setup() {
      return () -> T.page("h", T.div(
        T.button("slow").onClick(e -> {
          SLOW_STARTED.countDown();
          try {
            SLOW_RELEASE.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
          }
        }),
        T.button("next").onClick(e -> GATED.incrementAndGet())));
    }
  }

  /**
   * The bound is on the events that wait: the one whose handler runs is not one of them, so with room for one, a
   * click while a handler runs waits for it and runs, as the lane's queue would hold it.
   */
  @Test
  void aClickWhileAHandlerRunsIsTheOneThatWaits() throws Exception {
    GATED.set(0);
    SLOW_STARTED = new CountDownLatch(1);
    SLOW_RELEASE = new CountDownLatch(1);
    try (Harness h = new Harness(SlowPage::new, b -> b
      .withMaxQueuedEvents(1)
      .withIdentity(ex -> ex.cookie("user").map(u -> AuthCtx.of(u, java.util.Collections.emptySet()))
        .orElse(AuthCtx.anonymous())))) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Tab tab = h.engine.liveTab(alice.token);
      // With room for one, nothing else may be queued when the first click comes: what the page did on connecting ran.
      Harness.eventually(() -> {
        tab.host.hop(() -> { });
        return tab.lane.backlog() == 0;
      }, "the lane is idle");
      String slow = clickWithoutWaiting(alice, "slow");
      assertTrue(SLOW_STARTED.await(5, TimeUnit.SECONDS), "the slow handler runs");
      assertEquals(0, tab.waitingEvents(), "the click whose handler runs is not waiting");
      String next = clickWithoutWaiting(alice, "next");
      SLOW_RELEASE.countDown();
      assertTrue(ran(alice, slow));
      assertTrue(ran(alice, next), "the click that came while it ran waited, and ran");
      assertEquals(1, GATED.get());
      assertEquals(0, tab.waitingEvents());
    } finally {
      SLOW_RELEASE.countDown();
    }
  }

  /**
   * A click the lane took off its queue, waiting for a task another thread runs as the lane's, is still waiting: with
   * room for one, the click after it is refused.
   */
  @Test
  void aClickWaitingForTheLaneCountsAgainstTheBound() throws Exception {
    GATED.set(0);
    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread holder = null;
    try (Harness h = new Harness(SlowPage::new, b -> b
      .withMaxQueuedEvents(1)
      .withIdentity(ex -> ex.cookie("user").map(u -> AuthCtx.of(u, java.util.Collections.emptySet()))
        .orElse(AuthCtx.anonymous())))) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Tab tab = h.engine.liveTab(alice.token);
      // A first click, which resolves the page's user as the rate limit asks for it, a task of the lane's itself.
      assertTrue(ran(alice, clickWithoutWaiting(alice, "next")));
      Harness.eventually(() -> {
        tab.host.hop(() -> { });
        return tab.lane.backlog() == 0;
      }, "the lane is idle");
      holder = new Thread(() -> tab.lane.runInline(() -> {
        holding.countDown();
        try {
          release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        }
      }));
      holder.start();
      assertTrue(holding.await(5, TimeUnit.SECONDS), "another thread runs a task as the lane's");
      long refused = h.engine.stats().rateLimited.get();
      String first = clickWithoutWaiting(alice, "next");
      Harness.eventually(() -> !tab.lane.hasQueued(), "the lane took the click off its queue");
      clickWithoutWaiting(alice, "next");
      assertEquals(refused + 1, h.engine.stats().rateLimited.get(), "the second click is refused");
      release.countDown();
      assertTrue(ran(alice, first), "the first runs once the lane is free");
      assertEquals(2, GATED.get());
    } finally {
      release.countDown();
      if (holder != null) {
        holder.join(5000);
      }
    }
  }

  private static void clickDuringAHeldRender(boolean regions, boolean byStore, boolean releasedByALaterClick) throws Exception {
    REGIONS = regions;
    BY_STORE = byStore;
    GATED.set(0);
    try (Harness h = BrowserStoreTest.harness(HeldPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      assertTrue(alice.html.contains("act"), alice.html);
      Gate gate = h.engine.sharedStore(Gate.class, "g");
      CountDownLatch loading = new CountDownLatch(1);
      LOADING = loading;
      try {
        gate.revoke();
        Harness.eventually(() -> !gate.allows(), "the store has it");
        published(h);
        // The page has the revision, and its render waits for the load.
        Tab tab = h.engine.liveTab(alice.token);
        Harness.eventually(() -> {
          boolean[] held = new boolean[1];
          tab.host.hop(() -> held[0] = tab.rt.holding());
          return held[0];
        }, "the render is held");
        String click = clickWithoutWaiting(alice, "act");
        if (releasedByALaterClick) {
          String release = clickWithoutWaiting(alice, "release");
          assertTrue(ran(alice, release), "the later click ran while the first one waited");
          assertFalse(ran(alice, click), "refused once the render the load held showed: its button is gone");
          assertEquals(0, GATED.get());
          return;
        }
        long[] jobs = new long[1];
        Harness.eventually(() -> {
          tab.host.hop(() -> jobs[0] = tab.awaitingRender());
          return jobs[0] == 1;
        }, "the click waits for the render");
        tab.host.hop(() -> jobs[0] = tab.host.jobsDone);
        long before = jobs[0];
        Thread.sleep(200);
        tab.host.hop(() -> jobs[0] = tab.host.jobsDone);
        assertTrue(jobs[0] - before < 20, "the waiting click keeps the tab busy: " + (jobs[0] - before) + " jobs");
        assertEquals(0, GATED.get(), "it ran while its button was revoked");
        loading.countDown();
        assertFalse(ran(alice, click), "refused once the render went: its button is gone");
        assertEquals(0, GATED.get());
      } finally {
        LOADING = null;
        REGIONS = false;
        BY_STORE = false;
        loading.countDown();
      }
    }
  }

  static final java.util.concurrent.atomic.AtomicInteger ACTS = new java.util.concurrent.atomic.AtomicInteger();

  /** A page that reads the room, with a button that hides another. */
  static final class HidingPage extends LiveComponent<HidingPage> {
    @Override protected View setup() {
      Chat chat = useSharedStore(Chat.class, "room");
      var shown = Reactive.createSignal(true);
      return () -> T.page("h", T.div(T.span("count:" + chat.messages.get().size() + ";"),
        T.button("hide").onClick(e -> shown.set(false)),
        shown.get() ? T.button("act").onClick(e -> ACTS.incrementAndGet()) : null));
    }
  }

  /**
   * Events that waited for the page run one after another, each after what the one before rendered: a button the
   * first removed is gone for the second, which is refused.
   */
  @Test
  void eventsThatWaitedRunEachAfterTheOneBeforeRendered() throws Exception {
    ACTS.set(0);
    try (Harness h = BrowserStoreTest.harness(HidingPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      // Hidden, the page gets no revisions: it is behind when the clicks come, so the first waits and the second
      // waits behind it.
      alice.engine.onMessage(alice.conn, Json.object("type", "visibility", "hidden", true));
      chat.messages.update(list -> list.add(new Message(3, "bob", "three")));
      Harness.eventually(() -> chat.messages.get().size() == 3, "the store has it");
      published(h);
      String hide = clickWithoutWaiting(alice, "hide");
      String act = clickWithoutWaiting(alice, "act");
      assertTrue(ran(alice, hide), "hide ran");
      assertFalse(ran(alice, act), "act's button was gone when it came to run");
      assertEquals(0, ACTS.get());
    }
  }

  static final java.util.concurrent.atomic.AtomicInteger HIGHLIGHTS = new java.util.concurrent.atomic.AtomicInteger();

  /** A button everyone sees, whose handler checks the user's rights itself before it acts. */
  static final class CheckingPage extends LiveComponent<CheckingPage> {
    @Override protected View setup() {
      Chat chat = useSharedStore(Chat.class, "room");
      String user = Reactive.auth().name();
      return () -> T.page("c", T.div(T.span("count:" + chat.messages.get().size() + ";"),
        T.button("highlight").onClick(e -> {
          if (chat.admins.get().contains(user)) {
            HIGHLIGHTS.incrementAndGet();
          }
        })));
    }
  }

  /**
   * A check inside a handler decides on what is true when the click came: the page catches up on every shared value
   * it reads first, so a right taken away at the store before the page heard of it is gone for the handler too.
   */
  @Test
  void aCheckInsideTheHandlerSeesARevocationThePageHadNotHeardOf() throws Exception {
    HIGHLIGHTS.set(0);
    try (Harness h = BrowserStoreTest.harness(CheckingPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      CountDownLatch release = block(h, alice);
      String click = clickWithoutWaiting(alice, "highlight");
      chat.admins.update(set -> set.remove("alice"));
      Harness.eventually(() -> !chat.admins.get().contains("alice"), "the store has it");
      published(h);
      release.countDown();
      assertTrue(ran(alice, click), "the button still renders, so the click runs");
      assertEquals(0, HIGHLIGHTS.get(), "the handler saw Alice is no admin any more");
    }
  }

  @Test
  void anEditOfAMessageNoLongerItsOwnersIsRefused() throws Exception {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      assertTrue(alice.html.contains("edit1") && !alice.html.contains("edit2"), alice.html);
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      CountDownLatch release = block(h, alice);
      String click = clickWithoutWaiting(alice, "edit1");
      // Message 1 is replaced by one of bob's with the same id: its owner changed.
      chat.messages.update(list -> list.set(0, new Message(1, "bob", "taken")));
      Harness.eventually(() -> "bob".equals(chat.messages.get().get(0).getOwner()), "the store has it");
      release.countDown();
      assertFalse(ran(alice, click), "the click waited, and the edit button was gone");
      assertEquals("taken", chat.messages.get().get(0).getText());
    }
  }

  /** Alice's own last click changed what her next click's button was rendered from: it waits, and runs. */
  @Test
  void aPageBehindOnlyOnItsOwnWritesIsNotRefused() throws Exception {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      CountDownLatch release = block(h, alice);
      String first = clickWithoutWaiting(alice, "edit1");
      String second = clickWithoutWaiting(alice, "edit1");
      release.countDown();
      ran(alice, first);
      ran(alice, second);
      Harness.eventually(() -> "one!!".equals(chat.messages.get().get(0).getText()),
        "both edits landed: " + chat.messages.get().get(0).getText());
    }
  }

  /** A click while a message it does not touch changes runs once the page has the change: it waits, and is not refused. */
  @Test
  void aClickRunsOnceThePageHasWhatChangedElsewhere() throws Exception {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      CountDownLatch release = block(h, alice);
      String click = clickWithoutWaiting(alice, "delete1");
      chat.messages.update(list -> list.get(1).setText("changed"));
      Harness.eventually(() -> "changed".equals(chat.messages.get().get(1).getText()), "the store has it");
      release.countDown();
      assertTrue(ran(alice, click));
      assertTrue(h.engine.stats.heldEvents.get() <= 1, h.engine.stats.heldEvents.get() + " waits");
    }
  }

  @Test
  void aKeyedRowsOldButtonDiesWhenTheRowShowsAnotherMessage() throws Exception {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      String before = Harness.clickOn(alice.html, "delete1");
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      int from = alice.conn.size();
      chat.delete(1);
      alice.awaitPatch(from, "count:1;");
      String id = "k1";
      alice.engine.onMessage(alice.conn, Json.object("type", "event", "id", id, "handler", before, "value", ""));
      assertFalse(ran(alice, id), "the old id is gone with its row");
      assertEquals(Arrays.asList(2L), ids(chat), "message 2 is still there");
    }
  }

  /** Reads the admins while it shows them, and stops when told to. */
  static final class TogglePage extends LiveComponent<TogglePage> {
    @Override protected View setup() {
      Chat chat = useSharedStore(Chat.class, "room");
      var show = Reactive.createSignal(true);
      return () -> T.page("t", show.get() ? T.span("admins:" + chat.admins.get().size() + ";") : T.span("none;"),
        T.button("toggle").onClick(e -> show.set(!show.get())));
    }
  }

  /**
   * ADR 0037: a click waits for the revisions of what it was rendered from, and a value the page no longer reads
   * counts as had. So when the page stops reading it, what waited goes on: it never waits for a revision of a value
   * no revision of reaches the page any more.
   */
  @Test
  void whatWaitsForAValueThePageStopsReadingGoesOn() throws Exception {
    try (Harness h = BrowserStoreTest.harness(TogglePage::new)) {
      BrowserStoreTest.Page bob = open(h, "bob");
      Tab tab = h.engine.tab(bob.tab);
      CountDownLatch ran = new CountDownLatch(1);
      tab.host.hop(() -> {
        java.util.Map<Cell, Long> far = new java.util.IdentityHashMap<>();
        for (Cell cell : tab.host.mirrors.readCells()) {
          far.put(cell, Long.MAX_VALUE - 1);
        }
        assertFalse(far.isEmpty(), "the page reads the admins");
        tab.host.mirrors.whenCaughtUp(far, ran::countDown);
      });
      assertEquals(1, ran.getCount(), "it waits while the page reads them");
      bob.engine.onMessage(bob.conn, Json.object("type", "event", "id", "toggle", "handler",
        Harness.clickOn(bob.html, "toggle"), "value", ""));
      assertTrue(ran.await(5, TimeUnit.SECONDS), "it went on once the page stopped reading them");
    }
  }

  /** A message as the enhancer leaves a store bean: each read of a field is the store's (ADR 0036). */
  public static class TMessage implements j2act.internal.store.Tracked {
    private long id;
    private String owner;
    private String text;
    private Object j2act$record;

    TMessage() {
    }

    TMessage(long id, String owner, String text) {
      this.id = id;
      this.owner = owner;
      this.text = text;
    }

    @Override public Object j2act$record() {
      return j2act$record;
    }

    @Override public void j2act$record(Object record) {
      j2act$record = record;
    }

    public long getId() {
      return (Long) j2act.internal.store.StoreReads.value(this, id, "id", long.class);
    }

    public String getOwner() {
      return (String) j2act.internal.store.StoreReads.value(this, owner, "owner", String.class);
    }

    public String getText() {
      return (String) j2act.internal.store.StoreReads.value(this, text, "text", String.class);
    }

    public void setText(String text) {
      this.text = text;
    }

    public void setOwner(String owner) {
      this.owner = owner;
    }
  }

  @SharedScoped
  public static class TChat extends Store {
    final Stored<List<TMessage>> messages = createStore(new ArrayList<>(Arrays.asList(
      new TMessage(1, "alice", "one"), new TMessage(2, "bob", "two"))));
  }

  /** The messages as a keyed list, each row reading its message's fields and a signal of the page's own. */
  static final class KeyedChatPage extends LiveComponent<KeyedChatPage> {
    @Override protected View setup() {
      TChat chat = useSharedStore(TChat.class, "room");
      String user = Reactive.auth().name();
      var tick = Reactive.createSignal(0);
      return () -> T.page("c", T.div(KeyedListTest.keyed(chat.messages.get(), TMessage::getId, m -> T.div(
        j2act.internal.regions.Regions.of(() -> T.span("m" + m.getId() + ":" + m.getText() + "@" + tick.get() + ";")),
        user.equals(m.getOwner()) ? T.button("edit" + m.getId()).onClick(e -> chat.messages.update(list -> {
          for (TMessage x : list) {
            if (x.getId() == m.getId()) {
              x.setText(x.getText() + "!");
            }
          }
        })) : null))), T.button("tick").onClick(e -> tick.set(tick.get() + 1)));
    }
  }

}
