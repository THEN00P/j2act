package j2act;

import static j2act.Reactive.createFrom;
import static j2act.Reactive.isPending;
import static j2act.Reactive.onSettled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import j2act.internal.json.Json;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * createFrom with an initial value shows it until the source sends one, and subscribes once the page is live, as an
 * effect starts (ADR 0031); one without an initial value subscribes at once, as the served page waits for its value.
 */
class CreateFromTest {

  /** A listener-shaped source, as apps have them: onSaved returns what unsubscribes, and calls only on a change. */
  static final class Saves {
    final List<Consumer<Integer>> listeners = new CopyOnWriteArrayList<>();
    volatile int saved = 3;

    int saved() {
      return saved;
    }

    Runnable onSaved(Consumer<Integer> listener) {
      listeners.add(listener);
      return () -> listeners.remove(listener);
    }

    void save(int value) {
      saved = value;
      for (Consumer<Integer> listener : listeners) {
        listener.accept(value);
      }
    }
  }

  static final Saves saves = new Saves();

  @BeforeEach
  void reset() {
    saves.listeners.clear();
    saves.saved = 3;
    mounts.set(0);
    settled.set(0);
  }

  static final java.util.concurrent.atomic.AtomicInteger mounts = new java.util.concurrent.atomic.AtomicInteger();
  static final java.util.concurrent.atomic.AtomicInteger settled = new java.util.concurrent.atomic.AtomicInteger();

  static final class Saved extends LiveComponent<Saved> {
    @Override protected View setup() {
      mounts.incrementAndGet();
      var saved = createFrom(saves::onSaved, saves.saved());
      onSettled(() -> {
        settled.incrementAndGet();
        return null;
      });
      return () -> T.page("t", T.span("saved:" + saved.get() + ";pending:" + isPending(saved) + ";"));
    }
  }

  @Test
  void theServedPageShowsTheInitialValueAndSubscribesOnlyOnceLive() {
    try (Harness h = new Harness(Saved::new)) {
      String html = h.load();
      assertTrue(html.contains("saved:3;pending:false;"), html);
      settle(h);
      assertEquals(0, saves.listeners.size(), "a page not live yet holds no subscription");
      h.connect();
      Harness.eventually(() -> saves.listeners.size() == 1, "it subscribes once the page is live");
      Harness.eventually(() -> settled.get() == 1, "a source that has sent nothing yet holds nothing up");
      int from = h.conn.size();
      saves.save(4);
      h.awaitPatch(from, p -> p.contains("saved:4;pending:false;"));
      h.engine.onMessage(h.conn, Json.object("type", "bye"));
      Harness.eventually(() -> saves.listeners.isEmpty(), "it unsubscribes with its owner");
    }
  }

  @Test
  void aPageThatNeverConnectsNeverSubscribes() {
    try (Harness h = new Harness(Saved::new)) {
      h.load();
      settle(h);
      settle(h);
      assertEquals(0, saves.listeners.size());
    }
  }

  static final class Unprimed extends LiveComponent<Unprimed> {
    @Override protected View setup() {
      var saved = createFrom(saves::onSaved);
      return () -> T.page("t", T.span("saved:" + saved.get() + ";"));
    }
  }

  @Test
  void withoutAnInitialValueItSubscribesAtOnceSoTheServedPageCanWaitForIt() {
    try (Harness h = new Harness(Unprimed::new)) {
      CompletableFuture<String> served = CompletableFuture.supplyAsync(h::load);
      Harness.eventually(() -> saves.listeners.size() == 1, "it subscribes while the page is served");
      saves.save(5);
      String html = served.join();
      assertTrue(html.contains("saved:5;"), html);
    }
  }

  static final class Quick extends LiveComponent<Quick> {
    @Override protected View setup() {
      return () -> T.page("t", T.span("quick;"));
    }
  }

  static final class Shell extends Layout<Shell> {
    @Override protected LayoutView setup() {
      return child -> T.page("t", T.span("shell;"), child);
    }
  }

  /** A preload mounts only what is below a layout the page already has. */
  private static final PageResolver ROUTES = path -> {
    PageMatch.Frame frame = path.equals("/saved") ? new PageMatch.Frame("saved", Saved::new)
      : path.equals("/quick") ? new PageMatch.Frame("quick", Quick::new) : null;
    return frame == null ? null : PageMatch.of(Arrays.asList(new PageMatch.Frame("shell", Shell::new), frame),
      Collections.emptyMap(), Collections.emptyList());
  };

  @Test
  void aPreloadedPageSubscribesWhenTheNavigationAdoptsIt() {
    Consumer<J2Act.Builder> hold = b -> b.withPendingTimes(Duration.ofMinutes(5), Duration.ZERO);
    try (Harness h = new Harness(ROUTES, hold)) {
      h.load("/quick", Exchange.empty());
      h.connect();
      h.send("type", "preload", "url", "/saved");
      settle(h);
      settle(h);
      assertEquals(1, mounts.get(), "the page is preloaded");
      assertEquals(0, saves.listeners.size(), "a preloaded page is not on screen yet");
      int from = h.conn.size();
      h.engine.onMessage(h.conn, Json.object("type", "navigate", "url", "/saved", "mode", "push"));
      h.awaitPatch(from, p -> p.contains("saved:3;"));
      Harness.eventually(() -> saves.listeners.size() == 1, "it subscribes once adopted");
      from = h.conn.size();
      saves.save(6);
      h.awaitPatch(from, p -> p.contains("saved:6;"));
    }
  }

  @Test
  void aReconnectLeavesAPreloadedPageParked() {
    Consumer<J2Act.Builder> hold = b -> b.withPendingTimes(Duration.ofMinutes(5), Duration.ZERO);
    try (Harness h = new Harness(ROUTES, hold)) {
      h.load("/quick", Exchange.empty());
      h.connect();
      h.send("type", "preload", "url", "/saved");
      settle(h);
      settle(h);
      assertEquals(1, mounts.get(), "the page is preloaded");
      h.disconnect();
      Harness.FakeConnection next = new Harness.FakeConnection();
      h.engine.onMessage(next, Json.object("type", "hello", "tab", h.sid, "token", h.token));
      next.await(0, m -> "ready".equals(m.get("type")));
      settle(h);
      settle(h);
      assertEquals(1, mounts.get(), "the preload survived the reconnect");
      assertEquals(0, saves.listeners.size(), "a page still offscreen does not subscribe when the tab goes live again");
    }
  }

  /** Everything given to the tab so far is done. */
  private static void settle(Harness h) {
    CompletableFuture<Void> done = new CompletableFuture<>();
    h.engine.liveTab(h.token).post(() -> done.complete(null));
    done.join();
  }
}
