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
  static final class MessageRow extends LiveComponent {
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
  static final class AdminButton extends LiveComponent {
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

  static final class ChatPage extends LiveComponent {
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
  static final class Count extends LiveComponent {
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
  static final class GrantsPage extends LiveComponent {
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
      assertEquals(0, h.engine.stats.heldEvents.get(), "nothing its button was rendered from changed");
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

  /** A click on a button that reads nothing shared runs at once, whatever changed elsewhere meanwhile. */
  @Test
  void aClickOnWhatReadNothingThatChangedDoesNotWait() throws Exception {
    try (Harness h = BrowserStoreTest.harness(ChatPage::new)) {
      BrowserStoreTest.Page alice = open(h, "alice");
      Chat chat = h.engine.sharedStore(Chat.class, "room");
      CountDownLatch release = block(h, alice);
      String click = clickWithoutWaiting(alice, "delete1");
      chat.messages.update(list -> list.get(1).setText("changed"));
      Harness.eventually(() -> "changed".equals(chat.messages.get().get(1).getText()), "the store has it");
      release.countDown();
      assertTrue(ran(alice, click));
      assertEquals(0, h.engine.stats.heldEvents.get());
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
  static final class TogglePage extends LiveComponent {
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
  static final class KeyedChatPage extends LiveComponent {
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

  /**
   * ADR 0037: what a row read is recorded by its message's id. A splice that moves a row leaves its element's place in
   * the list as the index writes it stands for would, so a row that reads again afterwards would record the place it
   * had; by the id, a change of another message where it once stood does not make a click in it wait.
   */
  @Test
  void aChangeWhereARowOnceStoodDoesNotHoldAClickInIt() throws Exception {
    try (Harness h = BrowserStoreTest.harness(KeyedChatPage::new)) {
      BrowserStoreTest.Page bob = open(h, "bob");
      TChat chat = h.engine.sharedStore(TChat.class, "room");
      // A message comes above Bob's, which moves his row by a splice; then his row reads again where it is now.
      chat.messages.update(list -> list.add(0, new TMessage(0, "alice", "zero")));
      Harness.eventually(() -> bob.conn.since(0, m -> m.toString().contains("m0:zero")).size() > 0, "m0 shows");
      int from = bob.conn.size();
      bob.engine.onMessage(bob.conn, Json.object("type", "event", "id", "t1", "handler", Harness.clickOn(bob.html, "tick"),
        "value", ""));
      Harness.eventually(() -> bob.conn.since(from, m -> m.toString().contains("m2:two@1")).size() > 0, "row 2 read again");
      long held = h.engine.stats.heldEvents.get();
      CountDownLatch release = block(h, bob);
      String click = clickWithoutWaiting(bob, "edit2");
      // What changes is what decided Bob's button, the owner, of the message at the place his row had before it moved.
      chat.messages.update(list -> list.get(1).setOwner("carol"));
      Harness.eventually(() -> chat.messages.get().get(1).getOwner().equals("carol"), "the store has it");
      published(h);
      release.countDown();
      assertTrue(ran(bob, click), "message 2 is as Bob's page showed it");
      assertEquals(held, h.engine.stats.heldEvents.get(), "the click did not wait: nothing it was rendered from changed");
    }
  }
}
