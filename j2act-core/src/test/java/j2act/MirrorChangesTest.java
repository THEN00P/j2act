package j2act;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import j2act.internal.json.Json;
import org.junit.jupiter.api.Test;

/**
 * ADR 0037: a page's copy of a shared store applies what changed in each revision, worked out once where the store
 * lives, instead of reconciling with the whole snapshot; a page that missed revisions reconciles.
 */
class MirrorChangesTest {

  public static class Line {
    private long id;
    private String text;

    Line() {
    }

    Line(long id, String text) {
      this.id = id;
      this.text = text;
    }

    public long getId() {
      return id;
    }

    public String getText() {
      return text;
    }

    public void setText(String text) {
      this.text = text;
    }
  }

  @SharedScoped
  public static class Room extends Store {
    final Stored<List<Line>> lines = Reactive.createStore(new ArrayList<Line>());

    void post(String text) {
      lines.update(l -> l.add(new Line(l.isEmpty() ? 1 : l.get(l.size() - 1).getId() + 1, text)));
    }

    void dropFirst() {
      lines.update(l -> l.remove(0));
    }

    void edit(long id, String text) {
      lines.update(l -> l.stream().filter(x -> x.getId() == id).forEach(x -> x.setText(text)));
    }
  }

  static final class Page extends LiveComponent<Page> {
    @Override protected View setup() {
      Room room = Reactive.useSharedStore(Room.class, "room");
      return () -> T.page("room", T.div(KeyedListTest.keyed(room.lines.get(), Line::getId,
        line -> T.div(T.span(line.getText())))).withId("messages"),
        T.button("post").onClick(e -> room.post("own" + room.lines.get().size())));
    }
  }

  static final java.util.concurrent.atomic.AtomicInteger ROWS = new java.util.concurrent.atomic.AtomicInteger();

  static final class CountingPage extends LiveComponent<CountingPage> {
    @Override protected View setup() {
      Room room = Reactive.useSharedStore(Room.class, "counted");
      return () -> T.page("room", T.div(KeyedListTest.keyed(room.lines.get(), Line::getId, line -> {
        ROWS.incrementAndGet();
        return T.div(T.span(line.getText()));
      })).withId("messages"));
    }
  }

  /** A page of a shared store that has lines already runs each line's row once as it loads, not once more after. */
  @Test
  void aPageThatLoadsRunsEachRowOnce() {
    try (Harness h = new Harness(CountingPage::new)) {
      Room room = h.engine.sharedStore(Room.class, "counted");
      for (int i = 1; i <= 3; i++) {
        room.post("m" + i);
      }
      Harness.eventually(() -> room.lines.get().size() == 3, "the room has its lines");
      ROWS.set(0);
      h.load();
      h.connect();
      room.post("m4");
      Harness.eventually(() -> h.page().contains("<span>m4</span>"), "m4 shows");
      assertEquals(4, ROWS.get(), "three rows as the page loads and one for the line that came: " + ROWS.get());
    }
  }

  private static StoreMirror.Copying copying(Harness h) {
    Tab tab = h.engine.liveTab(h.token);
    StoreMirror.Copying[] out = new StoreMirror.Copying[1];
    tab.host.hop(() -> out[0] = tab.host.mirrors.storeMirrors().iterator().next().copying);
    return out[0];
  }

  /**
   * A hidden page shown again gets the store's last few revisions, and applies what it missed instead of comparing its
   * copy with the whole snapshot: the store keeps a short log of what changed.
   */
  @Test
  void aHiddenPageShownAgainAppliesWhatItMissed() throws Exception {
    try (Harness h = new Harness(Page::new)) {
      h.load();
      h.connect();
      Room room = h.engine.sharedStore(Room.class, "room");
      room.post("first");
      Harness.eventually(() -> h.page().contains("<span>first</span>"), "first shows");
      StoreMirror.Copying c = copying(h);
      int reconciled = c.reconciled;
      int applied = c.applied;
      h.engine.onMessage(h.conn, Json.object("type", "visibility", "hidden", true));
      // The message posts the change to the tab's lane, and hop() takes the lane without waiting for what is queued
      // there, so it can run first: the page is hidden once its mirrors say so.
      Tab tab = h.engine.liveTab(h.token);
      Harness.eventually(() -> tab.host.mirrors.paused(), "the page is hidden");
      SharedHub hub = h.engine.shared.values().iterator().next();
      for (int i = 1; i <= 5; i++) {
        room.post("missed" + i);
        int size = i + 1;
        Harness.eventually(() -> room.lines.get().size() == size, "post " + size + " landed");
        // Its own revision: the store's lane ends the job that wrote it before the next post.
        hub.hub.host.hop(() -> { });
      }
      Harness.eventually(() -> room.lines.get().size() == 6, "the room has them");
      Thread.sleep(300);
      assertTrue(!h.page().contains("missed1"), "a hidden page gets nothing");
      h.engine.onMessage(h.conn, Json.object("type", "visibility", "hidden", false));
      Harness.eventually(() -> h.page().contains("<span>missed5</span>"), "what it missed shows");
      assertEquals(reconciled, c.reconciled, "it compared with the whole snapshot");
      assertTrue(c.applied > applied, c.applied + " applied");
      assertEquals(6, KeyedListTest.rows(h.page()).size());
    }
  }

  @Test
  void postsDeletesAndEditsAreApplied() {
    try (Harness h = new Harness(Page::new)) {
      h.load();
      h.connect();
      KeyedRows.followed.set(0);
      KeyedRows.read.set(0);
      Tab.movedPatches.set(0);
      Room room = h.engine.sharedStore(Room.class, "room");
      for (int i = 1; i <= 30; i++) {
        room.post("m" + i);
        String shown = "<span>m" + i + "</span>";
        Harness.eventually(() -> h.page().contains(shown), "m" + i + " shows");
        if (i > 10) {
          room.dropFirst();
          String gone = "<span>m" + (i - 10) + "</span>";
          Harness.eventually(() -> !h.page().contains(gone), "m" + (i - 10) + " goes");
        }
      }
      room.edit(25, "edited");
      Harness.eventually(() -> h.page().contains("<span>edited</span>"), "the edit shows");
      List<String> rows = KeyedListTest.rows(h.page());
      assertEquals(10, rows.size(), rows.toString());
      assertEquals("m21", rows.get(0));
      StoreMirror.Copying c = copying(h);
      assertTrue(c.applied >= 40, c.applied + " applied, " + c.reconciled + " reconciled");
      assertTrue(c.reconciled <= 2, c.applied + " applied, " + c.reconciled + " reconciled");
      // And the keyed list followed what the copy's changes did to the list, reading none of its other lines.
      assertTrue(KeyedRows.followed.get() >= 40 && KeyedRows.read.get() <= 2,
        KeyedRows.followed.get() + " runs followed, " + KeyedRows.read.get() + " read the list");
      // And its pass and its patch were the moves alone.
      assertTrue(Tab.movedPatches.get() >= 40, Tab.movedPatches.get() + " patches from the moves");
      // Posts and deletes move no row: those that stayed are not sent to where they are.
      assertEquals(0, h.conn.since(0, m -> "list".equals(m.get("type")) && m.get("ops").contains("{\"m\":")).size(),
        String.valueOf(h.conn.since(0, m -> "list".equals(m.get("type")))));
    }
  }

  /** ADR 0037: posts of the page's own, between others', move no row that stays: the chat demo's two users. */
  @Test
  void ownPostsBetweenOthersMoveNoRow() {
    try (Harness h = new Harness(Page::new)) {
      h.load();
      h.connect();
      Room room = h.engine.sharedStore(Room.class, "room");
      for (int i = 1; i <= 6; i++) {
        int n = room.lines.get().size();
        h.click(Harness.clickOn(h.page(), "post"));
        Harness.eventually(() -> h.page().contains("<span>own" + n + "</span>"), "own post " + n + " shows");
        room.post("other" + i);
        String shown = "<span>other" + i + "</span>";
        Harness.eventually(() -> h.page().contains(shown), "other" + i + " shows");
      }
      assertEquals(12, KeyedListTest.rows(h.page()).size());
      assertEquals(0, h.conn.since(0, m -> "list".equals(m.get("type")) && m.get("ops").contains("{\"m\":")).size(),
        String.valueOf(h.conn.since(0, m -> "list".equals(m.get("type")))));
    }
  }

  static volatile java.util.concurrent.CompletableFuture<List<Line>> FIRST;

  @SharedScoped
  public static class Slow extends Store {
    final Memo<List<Line>> loaded = Reactive.createMemo(() -> FIRST);
    final Signal<String> extra = Reactive.createSignal("");
    final Projection<Line> lines = Reactive.createProjection(() -> {
      List<Line> out = new ArrayList<>(loaded.get());
      if (!extra.get().isEmpty()) {
        out.add(new Line(99, extra.get()));
      }
      return out;
    }, Line::getId);

    void add(String text) {
      extra.set(text);
    }
  }

  static final class SlowPage extends LiveComponent<SlowPage> {
    @Override protected View setup() {
      Slow slow = Reactive.useSharedStore(Slow.class, "slow");
      return () -> T.page("slow", Reactive.loading(() -> T.div(KeyedListTest.keyed(slow.lines.get(), Line::getId,
        line -> T.div(T.span(line.getText())))).withId("messages")).withFallback(T.span("waiting")));
    }
  }

  /**
   * A page that first reads a shared store while it loads takes the first answer as its own copy, as it takes any
   * other, and so applies only what changed in the next one.
   */
  @Test
  void aCopyWhoseFirstAnswerCameLaterAppliesTheNext() {
    FIRST = new java.util.concurrent.CompletableFuture<>();
    try (Harness h = new Harness(SlowPage::new)) {
      h.load();
      h.connect();
      Harness.eventually(() -> h.page().contains("waiting"), "the page waits for the store");
      FIRST.complete(List.of(new Line(1, "one")));
      Harness.eventually(() -> h.page().contains("<span>one</span>"), "the first answer shows");
      StoreMirror.Copying c = copying(h);
      int reconciled = c.reconciled;
      int applied = c.applied;
      h.engine.sharedStore(Slow.class, "slow").add("two");
      Harness.eventually(() -> h.page().contains("<span>two</span>"), "the next shows");
      assertEquals(reconciled, c.reconciled, "it compared with the whole snapshot");
      assertTrue(c.applied > applied, c.applied + " applied");
    }
  }
}
