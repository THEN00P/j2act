package j2act;

import static j2act.Reactive.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import j2act.internal.json.Json;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A layout that hands its child to a component of its own, as a Prop (ADR 0031): pages under it route as usual. */
class LayoutChildTest {

  static final List<String> firstReads = new CopyOnWriteArrayList<>();
  static volatile CompletableFuture<Void> gate = CompletableFuture.completedFuture(null);

  /** The layout's frame, around whatever page it is given. */
  static final class Frame extends ComponentTag<Frame> {
    private final Prop<DomContent> child = prop();

    Frame withChild(DomContent c) {
      child.set(c);
      return this;
    }

    @Override protected View setup() {
      return () -> T.div(T.span("frame;"), child.get());
    }
  }

  /** The page's body itself as a component directly in the html, holding the child. */
  static final class Body extends ComponentTag<Body> {
    private final Prop<DomContent> child = prop();

    Body withChild(DomContent c) {
      child.set(c);
      return this;
    }

    @Override protected View setup() {
      return () -> T.tag("body", T.span("body;"), child.get());
    }
  }

  static final class InFrame extends Layout<InFrame> {
    @Override protected LayoutView setup() {
      return child -> T.page("t", new Frame().withChild(child));
    }
  }

  static final class InBody extends Layout<InBody> {
    @Override protected LayoutView setup() {
      return child -> T.tag("html", T.tag("head", T.tag("title", "t")), new Body().withChild(child));
    }
  }

  /** A layout that hides its child and shows it again, directly or through its frame component. */
  static final class Toggling extends Layout<Toggling> {
    static volatile boolean throughFrame;

    @Override protected LayoutView setup() {
      var visible = createSignal(true);
      return child -> T.page("t", T.button("toggle").onClick(e -> visible.set(!visible.get())),
        visible.get() ? (throughFrame ? new Frame().withChild(child) : child) : T.span("hidden;"));
    }
  }

  /** A layout that wraps only the a pages in its frame component, and places the others directly. */
  static final class WrapsA extends Layout<WrapsA> {
    @Override protected LayoutView setup() {
      return child -> T.page("t", child instanceof Item && "a".equals(((Item) child).kind)
        ? new Frame().withChild(child) : child);
    }
  }

  /** A layout that starts and stops wrapping its child in its frame component, showing it all along. */
  static final class Rewraps extends Layout<Rewraps> {
    @Override protected LayoutView setup() {
      var wrapped = createSignal(false);
      return child -> T.page("t", T.button("rewrap").onClick(e -> wrapped.set(!wrapped.get())),
        wrapped.get() ? new Frame().withChild(child) : child);
    }
  }

  /** A page whose first load records the id it read. */
  static final class Item extends LiveComponent<Item> {
    final String kind;

    Item(String kind) {
      this.kind = kind;
    }

    @Override protected View setup() {
      var first = new boolean[] {true};
      var guard = createMemo((AsyncSupplier<String>) () -> {
        String id = pathParam("id");
        return gate.thenApply(x -> {
          if ("nf".equals(id)) {
            throw RouteException.notFound();
          }
          return id;
        });
      });
      var loaded = createMemo((AsyncSupplier<String>) () -> {
        String id = pathParam("id");
        if (first[0]) {
          first[0] = false;
          firstReads.add(kind + "=" + id);
        }
        return gate.thenApply(x -> id);
      });
      return () -> T.page("t", T.span("[" + kind + " " + guard.get() + " " + loaded.get() + "]"),
        T.button("refresh " + kind).onClick(e -> refresh(loaded)));
    }
  }

  static final class NotFound extends LiveComponent<NotFound> {
    @Override protected View setup() {
      return () -> T.page("nf", T.span("[not found]"));
    }
  }

  private static PageResolver routes(java.util.function.Supplier<ComponentTag<?>> layout) {
    return new PageResolver() {
      @Override public PageMatch resolve(String path) {
        String[] parts = path.split("/");
        return PageMatch.of(Arrays.asList(new PageMatch.Frame("layout", layout),
          new PageMatch.Frame(parts[1], () -> new Item(parts[1]))), Collections.singletonMap("id", parts[2]),
          Collections.emptyList());
      }

      @Override public PageMatch fallback() {
        return PageMatch.fallback(Collections.singletonList(new PageMatch.Frame("notfound", NotFound::new)));
      }
    };
  }

  @BeforeEach
  void reset() {
    firstReads.clear();
    gate = CompletableFuture.completedFuture(null);
  }

  @Test
  void aPageInAComponentOfTheLayoutRoutes() {
    navigates(routes(InFrame::new));
  }

  @Test
  void aPageInTheLayoutsBodyComponentRoutes() {
    navigates(routes(InBody::new));
  }

  @Test
  void aSlowPageInAComponentOfTheLayoutRoutes() {
    navigatesSlowly(routes(InFrame::new));
  }

  @Test
  void aSlowPageInTheLayoutsBodyComponentRoutes() {
    navigatesSlowly(routes(InBody::new));
  }

  @Test
  void aPreloadedPageInAComponentOfTheLayoutIsAdopted() {
    preloads(routes(InFrame::new), "frame;");
  }

  @Test
  void aPreloadedPageInTheLayoutsBodyComponentIsAdopted() {
    preloads(routes(InBody::new), "body;");
  }

  @Test
  void aHiddenChildShowsAgain() {
    Toggling.throughFrame = false;
    togglesBack();
  }

  @Test
  void aHiddenChildInAComponentShowsAgain() {
    Toggling.throughFrame = true;
    togglesBack();
  }

  /** The router still has the page while its layout hides it, so it is set up anew when shown again. */
  private static void togglesBack() {
    try (Harness h = new Harness(routes(Toggling::new), b -> { })) {
      h.load("/b/2", Exchange.empty());
      h.connect();
      assertTrue(h.page().contains("[b 2 2]"), h.page());
      h.click(Harness.clickOn(h.page(), "toggle"));
      Harness.eventually(() -> h.page().contains("hidden;") && !h.page().contains("[b "), "hidden: " + h.page());
      h.click(Harness.clickOn(h.page(), "toggle"));
      Harness.eventually(() -> h.page().contains("[b 2 2]"), "shown again: " + h.page());
      go(h, "/a/3");
      Harness.eventually(() -> h.page().contains("[a 3 3]"), "and it still routes: " + h.page());
    }
  }

  /** The page is its layout's, not the frame component's: it keeps its state wherever the layout places it. */
  @Test
  void aPageKeepsItsStateWhenItsLayoutStartsOrStopsWrappingIt() {
    try (Harness h = new Harness(routes(Rewraps::new), b -> { })) {
      h.load("/b/2", Exchange.empty());
      h.connect();
      assertTrue(h.page().contains("[b 2 2]") && !h.page().contains("frame;"), h.page());
      h.click(Harness.clickOn(h.page(), "rewrap"));
      Harness.eventually(() -> h.page().contains("frame;") && h.page().contains("[b 2 2]"), "wrapped: " + h.page());
      h.click(Harness.clickOn(h.page(), "rewrap"));
      Harness.eventually(() -> !h.page().contains("frame;") && h.page().contains("[b 2 2]"), "unwrapped: " + h.page());
      h.click(Harness.clickOn(h.page(), "rewrap"));
      Harness.eventually(() -> h.page().contains("frame;") && h.page().contains("[b 2 2]"), "again: " + h.page());
      assertEquals(Collections.singletonList("b=2"), firstReads, "moved, never set up again");
      go(h, "/a/3");
      Harness.eventually(() -> h.page().contains("[a 3 3]") && !h.page().contains("[b "), "and it routes: " + h.page());
    }
  }

  @Test
  void aPreloadedPageThatLandsElsewhereMovesThere() {
    try (Harness h = new Harness(routes(WrapsA::new), b -> { })) {
      h.load("/a/1", Exchange.empty());
      h.connect();
      assertTrue(h.page().contains("frame;") && h.page().contains("[a 1 1]"), h.page());
      h.send("type", "preload", "url", "/b/4");
      settle(h);
      go(h, "/b/4");
      Harness.eventually(() -> h.page().contains("[b 4 4]"), "the preloaded page shows: " + h.page());
      assertTrue(!h.page().contains("frame;") && !h.page().contains("[a "), h.page());
      assertEquals(Arrays.asList("a=1", "b=4"), firstReads, "adopted, not set up again");
    }
  }

  /** A page preloaded on hover is built where the layout's component places the child, and adopted there (ADR 0011). */
  private static void preloads(PageResolver routes, String around) {
    try (Harness h = new Harness(routes, b -> { })) {
      h.load("/b/2", Exchange.empty());
      h.connect();
      h.send("type", "preload", "url", "/a/3");
      settle(h);
      assertEquals(Arrays.asList("b=2", "a=3"), firstReads, "the preload loads ahead");
      go(h, "/a/3");
      Harness.eventually(() -> h.page().contains("[a 3 3]"), "the preloaded page shows: " + h.page());
      String page = h.page();
      assertTrue(page.indexOf(around) < page.indexOf("[a 3 3]") && !page.contains("[b "), page);
      assertEquals(Arrays.asList("b=2", "a=3"), firstReads, "adopted, not made again");
    }
  }

  /** The next page loads while the one being left stays up (ADR 0011). */
  private static void navigatesSlowly(PageResolver routes) {
    try (Harness h = new Harness(routes, b -> b.withPendingTimes(java.time.Duration.ofMinutes(5), java.time.Duration.ZERO))) {
      h.load("/b/2", Exchange.empty());
      h.connect();
      assertTrue(h.page().contains("[b 2 2]"), h.page());
      CompletableFuture<Void> slow = new CompletableFuture<>();
      gate = slow;
      go(h, "/a/nf");
      assertTrue(h.page().contains("[b 2 2]"), "the page being left stays: " + h.page());
      h.click(Harness.clickOn(h.page(), "refresh b"));
      slow.complete(null);
      Harness.eventually(() -> h.page().contains("[not found]"), "a page not found: " + h.page());
      assertTrue(!h.page().contains("[b "), h.page());
      assertEquals(Arrays.asList("b=2", "a=nf"), firstReads);
    }
  }

  private static void navigates(PageResolver routes) {
    try (Harness h = new Harness(routes, b -> { })) {
      h.load("/b/2", Exchange.empty());
      h.connect();
      assertTrue(h.page().contains("[b 2 2]"), h.page());
      go(h, "/a/nf");
      Harness.eventually(() -> h.page().contains("[not found]"), "a page not found: " + h.page());
      go(h, "/b/7");
      Harness.eventually(() -> h.page().contains("[b 7 7]"), "a page again: " + h.page());
      go(h, "/a/3");
      Harness.eventually(() -> h.page().contains("[a 3 3]"), "the page navigated to shows: " + h.page());
      assertTrue(!h.page().contains("[b "), h.page());
      assertEquals(Arrays.asList("b=2", "a=nf", "b=7", "a=3"), firstReads);
    }
  }

  private static void go(Harness h, String url) {
    h.engine.onMessage(h.conn, Json.object("type", "navigate", "url", url, "mode", "push"));
    settle(h);
  }

  private static void settle(Harness h) {
    CompletableFuture<Void> done = new CompletableFuture<>();
    h.engine.liveTab(h.token).post(() -> done.complete(null));
    done.join();
  }
}
