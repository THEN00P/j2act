package j2act;

import static j2act.Reactive.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import j2act.internal.json.Json;

/** ADR 0030: @BrowserScoped stores, shared live by every tab of one browser. */
class BrowserStoreTest {

  static final AtomicInteger computations = new AtomicInteger();
  static final AtomicInteger effectRuns = new AtomicInteger();

  @BrowserScoped
  public static class Player extends Store {
    final Signal<String> track = createSignal("none");
    final Signal<Integer> volume = createRetained(5);
    final Memo<String> label = createMemo(() -> {
      computations.incrementAndGet();
      return track.get().toUpperCase();
    });

    public Player() {
      createEffect(() -> 1, once -> {
        effectRuns.incrementAndGet();
        return null;
      });
    }
  }

  @TabScoped
  public static class Sidebar extends Store {
    final Signal<Boolean> open = createSignal(false);
  }

  @BrowserScoped
  public static class Reaching extends Store {
    final Signal<String> seen = createSignal("-");

    public Reaching() {
      createEffect(() -> 1, once -> {
        try {
          StoreScope.get(TabScoped.class, Sidebar.class, Sidebar::new, null);
          seen.set("reached a tab store");
        } catch (IllegalStateException e) {
          seen.set("refused");
        }
        return null;
      });
    }
  }

  /** Reads the player while rendering, so the page response sets the cookie. */
  static final class PlayerPage extends LiveComponent<PlayerPage> {

  @Override protected View setup() {
    return () -> {
      Player player = useBrowserStore(Player.class);
      return T.page("p", T.div(
        T.span("track=" + player.track.get() + ";label=" + player.label.get() + ";volume=" + player.volume.get() + ";"),
        T.input().withId("track").onChange(e -> player.track.set(e.value())),
        T.input().withId("volume").onChange(e -> player.volume.set(Integer.parseInt(e.value()))),
        T.button("pause all").onClick(e -> useBrowser().requestPause())));
    };
  }
  }

  /** Never reads the player while rendering; a click is its first use. */
  static final class LazyPage extends LiveComponent<LazyPage> {

  @Override protected View setup() {
    var shown = createSignal("-");
    return () -> T.page("l", T.div(
        T.span("shown=" + shown.get() + ";"),
        T.button("use").onClick(e -> shown.set(useBrowserStore(Player.class).track.get()))));
  }
  }

  static final class ReachingPage extends LiveComponent<ReachingPage> {

  @Override protected View setup() {
    return () -> T.page("r", T.div(T.span("seen=" + useBrowserStore(Reaching.class).seen.get() + ";")));
  }
  }

  /** One browser tab: its page load, socket and events. */
  static final class Page {
    final J2Act engine;
    final ServeResult result;
    final String html;
    final String tab;
    final String token;
    final Harness.FakeConnection conn = new Harness.FakeConnection();
    private int acks;

    Page(J2Act engine, String url, Exchange exchange) {
      this.engine = engine;
      this.result = engine.serve(url, exchange);
      this.html = result.html();
      this.tab = Harness.find(html, "name=\"j2-tab\" content=\"([^\"]+)\"");
      this.token = Harness.find(html, "name=\"j2-token\" content=\"([^\"]+)\"");
    }

    Page connect() {
      engine.onMessage(conn, Json.object("type", "hello", "tab", tab, "token", token));
      conn.await(0, m -> "ready".equals(m.get("type")));
      return this;
    }

    void change(String id, String value) {
      String ack = String.valueOf(++acks);
      int from = conn.size();
      engine.onMessage(conn, Json.object("type", "event", "id", ack, "handler", Harness.handlerOn(html, "change", id), "value", value));
      conn.await(from, m -> "ack".equals(m.get("type")) && ack.equals(m.get("id")));
      // Browser store writes run on the hub's lane, after the event's ack on the tab's lane.
      awaitPatch(from, id + "=" + value + ";");
    }

    void click(String label) {
      String ack = String.valueOf(++acks);
      int from = conn.size();
      engine.onMessage(conn, Json.object("type", "event", "id", ack, "handler", Harness.clickOn(html, label), "value", ""));
      conn.await(from, m -> "ack".equals(m.get("type")) && ack.equals(m.get("id")));
    }

    Map<String, String> awaitPatch(int from, String text) {
      return conn.await(from, m -> "patch".equals(m.get("type")) && m.get("html").contains(text));
    }

    void bye() {
      engine.onMessage(conn, Json.object("type", "bye"));
    }
  }

  static String cookieValue(List<String> setCookies) {
    assertEquals(1, setCookies.size(), setCookies.toString());
    String header = setCookies.get(0);
    assertTrue(header.startsWith("j2-browser=") && header.contains("HttpOnly") && header.contains("SameSite=Lax"), header);
    return header.substring("j2-browser=".length(), header.indexOf(';'));
  }

  static Exchange withCookie(String cookie) {
    return Exchange.of(Collections.singletonMap("j2-browser", cookie), Collections.emptyMap());
  }

  static Exchange withCookieAs(String cookie, String user) {
    Map<String, String> cookies = new HashMap<>();
    if (cookie != null) {
      cookies.put("j2-browser", cookie);
    }
    if (user != null) {
      cookies.put("user", user);
    }
    return Exchange.of(cookies, Collections.emptyMap());
  }

  static Harness harness(java.util.function.Supplier<? extends LiveComponent<?>> page) {
    return new Harness(page, b -> b
      .withReconnectGrace(Duration.ofMillis(150))
      .withIdentity(ex -> ex.cookie("user").map(u -> AuthCtx.of(u, Collections.emptySet())).orElse(AuthCtx.anonymous())));
  }

  @Test
  void tabsOfOneBrowserShareItLiveAndOtherBrowsersDoNot() {
    computations.set(0);
    effectRuns.set(0);
    try (Harness h = harness(PlayerPage::new)) {
      Page first = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(first.result.setCookies());
      first.connect();
      Page second = new Page(h.engine, "/", withCookie(cookie)).connect();
      assertTrue(second.result.setCookies().isEmpty(), "a tab that sent the cookie gets none");
      Page stranger = new Page(h.engine, "/", Exchange.empty()).connect();

      int from = second.conn.size();
      first.change("track", "intro");
      Map<String, String> patch = second.awaitPatch(from, "track=intro;label=INTRO;");
      assertNotNull(patch, "the other tab re-rendered with the new value");
      assertTrue(stranger.conn.since(0, m -> "patch".equals(m.get("type")) && m.get("html").contains("intro")).isEmpty(),
        "another browser has its own player");
      assertEquals(2, effectRuns.get(), "the player's effect ran once per browser, not per tab");
      assertTrue(computations.get() <= 4, "the label is computed per browser: " + computations.get());
    }
  }

  @Test
  void aFirstUseOverTheSocketHandsThePageAOneTimeCookieUrl() {
    try (Harness h = harness(LazyPage::new)) {
      Page page = new Page(h.engine, "/", Exchange.empty());
      assertTrue(page.result.setCookies().isEmpty(), "no browser state while rendering, so no cookie");
      page.connect();
      int from = page.conn.size();
      page.click("use");
      Map<String, String> offer = page.conn.await(from, m -> "browserCookie".equals(m.get("type")));
      String url = offer.get("url");
      assertTrue(url.startsWith(J2Act.BROWSER_PATH), url);
      String token = url.substring(J2Act.BROWSER_PATH.length());
      String header = h.engine.claimBrowserCookie(token);
      assertNotNull(header);
      cookieValue(Collections.singletonList(header));
      assertNull(h.engine.claimBrowserCookie(token), "a token works once");
    }
  }

  @Test
  void retainedValuesOutliveTheLastTabAndPlainOnesDoNot() {
    try (Harness h = harness(PlayerPage::new)) {
      Page first = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(first.result.setCookies());
      first.connect();
      first.change("track", "intro");
      first.change("volume", "9");
      first.bye();
      Harness.eventually(() -> h.engine.tabCount() == 0, "the tab ends");
      sleep(400); // past the browser's grace window

      Page next = new Page(h.engine, "/", withCookie(cookie));
      assertTrue(next.html.contains("track=none;"), "plain browser state ended with the last tab: " + next.html);
      assertTrue(next.html.contains("volume=9;"), "retained browser state came back: " + next.html);
    }
  }

  @Test
  void aStoredBrowserSnapshotRestoresOnlyForItsCookie() {
    RetainedStateTest.CountingStorage storage = new RetainedStateTest.CountingStorage();
    String cookie;
    try (Harness h = new Harness(PlayerPage::new, b -> b
        .withRetainedStateStorage(storage).withSaveOnShutdown())) {
      Page first = new Page(h.engine, "/", Exchange.empty()).connect();
      cookie = cookieValue(first.result.setCookies());
      first.change("volume", "10");
    }
    String id = Retained.id("browser:" + cookie);
    assertTrue(storage.inner.load(id).isPresent(), "the previous server saved the browser");
    try (Harness h = new Harness(PlayerPage::new, b -> b.withRetainedStateStorage(storage))) {
      Page fresh = new Page(h.engine, "/", Exchange.empty());
      String freshCookie = cookieValue(fresh.result.setCookies());
      assertNotEquals(cookie, freshCookie);
      assertTrue(fresh.html.contains("volume=5;"), fresh.html);
      Page second = new Page(h.engine, "/", withCookie(freshCookie));
      assertTrue(second.html.contains("volume=5;"), second.html);
      assertTrue(storage.inner.load(id).isPresent(), "a different browser did not consume the snapshot");
      Page restored = new Page(h.engine, "/", withCookie(cookie));
      assertTrue(restored.html.contains("volume=10;"), restored.html);
      assertTrue(storage.inner.load(id).isEmpty(), "the matching browser consumed its snapshot");
    }
  }

  @Test
  void aTabThatComesAndGoesRestartsTheBrowsersGraceWindow() {
    try (Harness h = harness(PlayerPage::new)) {
      Page first = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(first.result.setCookies());
      first.connect();
      first.change("track", "intro");
      first.bye();
      sleep(100);
      Page brief = new Page(h.engine, "/", withCookie(cookie)).connect();
      brief.bye();
      sleep(100); // 200 ms after the first goodbye, past its 150 ms grace, but not past the second's
      Page next = new Page(h.engine, "/", withCookie(cookie));
      assertTrue(next.html.contains("track=intro;"), "the browser waited a full grace window after its latest tab: " + next.html);
    }
  }

  @Test
  void aReloadInsideTheGraceWindowKeepsPlainBrowserState() {
    try (Harness h = harness(PlayerPage::new)) {
      Page first = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(first.result.setCookies());
      first.connect();
      first.change("track", "intro");
      first.bye();
      Page reloaded = new Page(h.engine, "/", withCookie(cookie));
      assertTrue(reloaded.html.contains("track=intro;"), "the browser outlives its tab's reload: " + reloaded.html);
    }
  }

  @Test
  void loggingInKeepsTheBrowserAndLoggingOutOrAnotherUserStartsANewOne() {
    try (Harness h = harness(PlayerPage::new)) {
      Page anonymous = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(anonymous.result.setCookies());
      anonymous.connect();
      anonymous.change("track", "intro");

      Page ada = new Page(h.engine, "/", withCookieAs(cookie, "ada"));
      assertTrue(ada.html.contains("track=intro;"), "login carries the browser over: " + ada.html);
      assertTrue(ada.result.setCookies().isEmpty());

      Page loggedOut = new Page(h.engine, "/", withCookieAs(cookie, null));
      assertTrue(loggedOut.html.contains("track=none;"), "a logout starts fresh: " + loggedOut.html);
      assertNotEquals(cookie, cookieValue(loggedOut.result.setCookies()), "with a new cookie");

      Page bob = new Page(h.engine, "/", withCookieAs(cookie, "bob"));
      assertTrue(bob.html.contains("track=none;"), "another user starts fresh: " + bob.html);
      assertNotEquals(cookie, cookieValue(bob.result.setCookies()));
    }
  }

  @Test
  void aBrowserStoresOwnPrimitivesCannotReachATabStore() {
    try (Harness h = harness(ReachingPage::new)) {
      Page page = new Page(h.engine, "/", Exchange.empty()).connect();
      if (!page.html.contains("seen=refused;")) {
        page.awaitPatch(0, "seen=refused;");
      }
    }
  }

  @Test
  void requestPauseAsksEveryTabOfTheBrowserOnly() {
    try (Harness h = harness(PlayerPage::new)) {
      Page first = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(first.result.setCookies());
      first.connect();
      Page second = new Page(h.engine, "/", withCookie(cookie)).connect();
      Page stranger = new Page(h.engine, "/", Exchange.empty()).connect();
      first.click("pause all");
      first.conn.await(0, m -> "pauseRequested".equals(m.get("type")));
      second.conn.await(0, m -> "pauseRequested".equals(m.get("type")));
      assertTrue(stranger.conn.since(0, m -> "pauseRequested".equals(m.get("type"))).isEmpty(), "another browser is not asked");
    }
  }

  @Test
  void aSingleThreadedExecutorRendersBrowserStateWithoutWaitingOnItself() {
    java.util.concurrent.ExecutorService single = java.util.concurrent.Executors.newSingleThreadExecutor();
    try (Harness h = new Harness(PlayerPage::new, b -> b.withExecutor(single))) {
      Page page = new Page(h.engine, "/", Exchange.empty());
      assertTrue(page.html.contains("track=none;label=NONE;"), page.html);
    } finally {
      single.shutdownNow();
    }
  }

  @Test
  void checkpointsSaveALiveBrowsersRetainedValues() {
    RetainedStateTest.CountingStorage storage = new RetainedStateTest.CountingStorage();
    try (Harness h = new Harness(PlayerPage::new, b -> b
        .withRetainedStateStorage(storage).withCheckpointInterval(Duration.ofMillis(100)))) {
      Page page = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(page.result.setCookies());
      page.connect();
      page.change("volume", "8");
      Harness.eventually(() -> storage.inner.load(Retained.id("browser:" + cookie)).isPresent(), "a checkpoint of the browser");
    }
  }

  @Test
  void checkpointsSaveABrowsersRetainedValuesNobodyWrote() {
    RetainedStateTest.CountingStorage storage = new RetainedStateTest.CountingStorage();
    try (Harness h = new Harness(PlayerPage::new, b -> b
        .withRetainedStateStorage(storage).withCheckpointInterval(Duration.ofMillis(100)))) {
      Page page = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(page.result.setCookies());
      page.connect();
      Harness.eventually(() -> storage.inner.load(Retained.id("browser:" + cookie)).isPresent(),
        "a checkpoint of the browser, whose values are all initial");
    }
  }

  static final AtomicInteger cleanups = new AtomicInteger();
  static final AtomicInteger cleanedStarts = new AtomicInteger();

  @BrowserScoped
  public static class Cleaned extends Store {
    public Cleaned() {
      createEffect(() -> 1, once -> {
        cleanedStarts.incrementAndGet();
        return cleanups::incrementAndGet;
      });
    }
  }

  @Test
  void closingWithoutSavingStillEndsBrowserStores() {
    cleanups.set(0);
    cleanedStarts.set(0);
    Harness h = new Harness(() -> new LiveComponent() {

  @Override protected View setup() {
    return () -> {
        useBrowserStore(Cleaned.class);
        return T.page("c", T.div(T.span("c")));
    };
  }
    });
    new Page(h.engine, "/", Exchange.empty()).connect();
    Harness.eventually(() -> cleanedStarts.get() == 1, "a browser store's effects start with its first socket");
    h.close();
    Harness.eventually(() -> cleanups.get() == 1, "the browser store's effect cleanup on close");
  }

  static final java.util.concurrent.atomic.AtomicReference<String> signedIn = new java.util.concurrent.atomic.AtomicReference<>();

  static final class TrackPage extends LiveComponent<TrackPage> {

  @Override protected View setup() {
    return () -> {
      Player player = useBrowserStore(Player.class);
      return T.page("t", T.div(
        T.span("track=" + player.track.get() + ";"),
        T.input().withId("track").onChange(e -> player.track.set(e.value())),
        T.button("noop").onClick(e -> { })));
    };
  }
  }

  @Test
  void aLiveTabThatLogsOutLeavesItsBrowserAndGetsANewCookie() {
    signedIn.set("ada");
    try (Harness h = new Harness(TrackPage::new, b -> b
        .withIdentity(ex -> signedIn.get() == null ? AuthCtx.anonymous() : AuthCtx.of(signedIn.get(), Collections.emptySet())))) {
      Page page = new Page(h.engine, "/", Exchange.empty());
      cookieValue(page.result.setCookies());
      page.connect();
      page.change("track", "intro");
      page.awaitPatch(0, "track=intro;");

      signedIn.set(null); // logged out on the server; the next event sees it
      int from = page.conn.size();
      page.click("noop");
      page.conn.await(from, m -> "browserCookie".equals(m.get("type")));
      page.awaitPatch(from, "track=none;");
    } finally {
      signedIn.set(null);
    }
  }

  @Test
  void aLoginRewritesTheBrowsersCheckpointWithTheUser() {
    signedIn.set(null);
    RetainedStateTest.CountingStorage storage = new RetainedStateTest.CountingStorage();
    try (Harness h = new Harness(PlayerPage::new, b -> b
        .withRetainedStateStorage(storage).withCheckpointInterval(Duration.ofMillis(100))
        .withIdentity(ex -> signedIn.get() == null ? AuthCtx.anonymous() : AuthCtx.of(signedIn.get(), Collections.emptySet())))) {
      Page page = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(page.result.setCookies());
      page.connect();
      page.change("volume", "8");
      String id = Retained.id("browser:" + cookie);
      Harness.eventually(() -> storage.inner.load(id).isPresent(), "an anonymous checkpoint");

      signedIn.set("ada");
      page.change("track", "after login"); // the event rechecks identity
      Harness.eventually(() -> storage.inner.load(id).map(text -> "ada".equals(Retained.decode(text).principal)).orElse(false),
        "the checkpoint now belongs to the user, not to anyone");
    } finally {
      signedIn.set(null);
    }
  }

  @Test
  void aLogoutPageThatNeverUsesBrowserStateStillDropsTheCookie() {
    try (Harness h = new Harness(path -> "/".equals(path) ? new PageMatch(PlayerPage::new, Collections.emptyMap())
        : "/out".equals(path) ? new PageMatch(LazyPage::new, Collections.emptyMap()) : null,
        b -> b.withIdentity(ex -> ex.cookie("user").map(u -> AuthCtx.of(u, Collections.emptySet())).orElse(AuthCtx.anonymous())))) {
      Page ada = new Page(h.engine, "/", withCookieAs(null, "ada"));
      String cookie = cookieValue(ada.result.setCookies());
      ada.connect();
      Page loggedOut = new Page(h.engine, "/out", withCookieAs(cookie, null));
      assertEquals(1, loggedOut.result.setCookies().size(), loggedOut.result.setCookies().toString());
      assertTrue(loggedOut.result.setCookies().get(0).startsWith("j2-browser=;") && loggedOut.result.setCookies().get(0).contains("Max-Age=0"),
        loggedOut.result.setCookies().get(0));
    }
  }

  static Harness twoPages(java.util.function.Consumer<J2Act.Builder> more) {
    return new Harness(path -> "/".equals(path) ? new PageMatch(PlayerPage::new, Collections.emptyMap())
        : "/out".equals(path) ? new PageMatch(LazyPage::new, Collections.emptyMap()) : null,
      b -> {
        b.withReconnectGrace(Duration.ofMillis(150))
          .withIdentity(ex -> ex.cookie("user").map(u -> AuthCtx.of(u, Collections.emptySet())).orElse(AuthCtx.anonymous()));
        more.accept(b);
      });
  }

  @Test
  void aLoginOnAPageWithoutBrowserStateBindsTheGuestBrowserToTheUser() {
    try (Harness h = twoPages(b -> { })) {
      Page guest = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(guest.result.setCookies());
      guest.connect();
      guest.change("track", "guest pick");

      Page ada = new Page(h.engine, "/out", withCookieAs(cookie, "ada"));
      assertTrue(ada.result.setCookies().isEmpty(), "the login keeps the browser");
      Page bob = new Page(h.engine, "/out", withCookieAs(cookie, "bob"));
      assertTrue(bob.result.setCookies().get(0).contains("Max-Age=0"), "another user no longer gets ada's browser");
    }
  }

  @Test
  void aLoginBindsAStoredGuestSnapshotToTheUser() {
    RetainedStateTest.CountingStorage storage = new RetainedStateTest.CountingStorage();
    try (Harness h = twoPages(b -> b.withRetainedStateStorage(storage))) {
      Page guest = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(guest.result.setCookies());
      guest.connect();
      guest.change("volume", "9");
      Browser browser = h.engine.liveTab(guest.token).browser;
      guest.bye();
      String id = Retained.id("browser:" + cookie);
      Harness.eventually(() -> storage.inner.load(id).isPresent(), "the guest browser's snapshot");
      // Storage can publish the snapshot before the retirement continuation removes the live hub.
      Harness.eventually(() -> {
        synchronized (browser) {
          return browser.ended;
        }
      }, "the guest browser's retirement, so login binds the stored snapshot");

      new Page(h.engine, "/out", withCookieAs(cookie, "ada"));
      assertEquals("ada", Retained.decode(storage.inner.load(id).get()).principal, "the snapshot is ada's now");
    }
  }

  /**
   * A login that found the browser just before its retirement removed it. The hub is gone, so writing
   * the user on the browser would leave the snapshot anonymous, for another account to restore.
   */
  @Test
  void aLoginRacingARetirementStillBindsTheSnapshot() {
    RetainedStateTest.CountingStorage storage = new RetainedStateTest.CountingStorage();
    try (Harness h = twoPages(b -> b.withRetainedStateStorage(storage))) {
      Page guest = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(guest.result.setCookies());
      guest.connect();
      guest.change("volume", "9");
      Browser browser = h.engine.liveTab(guest.token).browser;
      guest.bye();
      Harness.eventually(() -> {
        synchronized (browser) {
          return browser.ended;
        }
      }, "the guest browser's retirement");
      // What the login's lookup sees if it ran just before the removal.
      h.engine.browsers.put(cookie, browser);

      new Page(h.engine, "/out", withCookieAs(cookie, "ada"));
      String id = Retained.id("browser:" + cookie);
      assertEquals("ada", Retained.decode(storage.inner.load(id).get()).principal, "the snapshot is ada's now");
    }
  }

  static final class OnceBrowser extends LiveComponent<OnceBrowser> {

  @Override protected View setup() {
    var used = createSignal(false);
    return () -> T.page("o", T.div(
        T.span("used=" + used.get() + ";"),
        T.button("use").onClick(e -> {
          useBrowserStore(Player.class).track.get();
          used.set(true);
        }),
        T.button("noop").onClick(e -> { })));
  }
  }

  @Test
  void aLiveLogoutClearsTheCookieEvenWhenNothingReadsBrowserState() {
    signedIn.set("ada");
    try (Harness h = new Harness(OnceBrowser::new, b -> b
        .withIdentity(ex -> signedIn.get() == null ? AuthCtx.anonymous() : AuthCtx.of(signedIn.get(), Collections.emptySet())))) {
      Page page = new Page(h.engine, "/", Exchange.empty()).connect();
      int from = page.conn.size();
      page.click("use"); // joins a browser, read outside render: no mirror keeps it
      String minted = page.conn.await(from, m -> "browserCookie".equals(m.get("type"))).get("url");
      h.engine.claimBrowserCookie(minted.substring(J2Act.BROWSER_PATH.length()));

      signedIn.set(null);
      int after = page.conn.size();
      page.click("noop");
      String url = page.conn.await(after, m -> "browserCookie".equals(m.get("type"))).get("url");
      String header = h.engine.claimBrowserCookie(url.substring(J2Act.BROWSER_PATH.length()));
      assertTrue(header.startsWith("j2-browser=;") && header.contains("Max-Age=0"), header);
    } finally {
      signedIn.set(null);
    }
  }

  @Test
  void aLiveLogoutClearsABoundCookieTheTabNeverJoined() {
    signedIn.set("ada");
    try (Harness h = new Harness(path -> "/p".equals(path) ? new PageMatch(PlayerPage::new, Collections.emptyMap())
        : "/".equals(path) ? new PageMatch(OnceBrowser::new, Collections.emptyMap()) : null,
        b -> b.withIdentity(ex -> signedIn.get() == null ? AuthCtx.anonymous() : AuthCtx.of(signedIn.get(), Collections.emptySet())))) {
      Page player = new Page(h.engine, "/p", Exchange.empty());
      String cookie = cookieValue(player.result.setCookies());
      player.connect(); // ada's browser, live

      Page other = new Page(h.engine, "/", withCookie(cookie)).connect(); // never reads browser state
      signedIn.set(null);
      int from = other.conn.size();
      other.click("noop");
      String url = other.conn.await(from, m -> "browserCookie".equals(m.get("type"))).get("url");
      String header = h.engine.claimBrowserCookie(url.substring(J2Act.BROWSER_PATH.length()));
      assertTrue(header.startsWith("j2-browser=;") && header.contains("Max-Age=0"), header);
    } finally {
      signedIn.set(null);
    }
  }

  static final class RedirectingPage extends LiveComponent<RedirectingPage> {

  @Override protected View setup() {
    return () -> {
      useBrowserStore(Player.class).track.get();
      throw RouteException.redirect("/elsewhere");
    };
  }
  }

  @Test
  void aRedirectKeepsTheCookieItsRenderMinted() {
    try (Harness h = new Harness(RedirectingPage::new)) {
      ServeResult result = h.engine.serve("/", Exchange.empty());
      assertEquals(303, result.status());
      cookieValue(result.setCookies());
    }
  }

  @Test
  void aFailedCookieClaimGetsAFreshOffer() {
    try (Harness h = harness(LazyPage::new)) {
      Page page = new Page(h.engine, "/", Exchange.empty()).connect();
      int from = page.conn.size();
      page.click("use");
      String first = page.conn.await(from, m -> "browserCookie".equals(m.get("type"))).get("url");
      int again = page.conn.size();
      h.engine.onMessage(page.conn, Json.object("type", "browserCookieRetry"));
      String second = page.conn.await(again, m -> "browserCookie".equals(m.get("type"))).get("url");
      assertNotEquals(first, second, "a fresh one-time URL");
      assertNull(h.engine.claimBrowserCookie(first.substring(J2Act.BROWSER_PATH.length())), "the newer offer withdrew the older");
      assertNotNull(h.engine.claimBrowserCookie(second.substring(J2Act.BROWSER_PATH.length())));
    }
  }

  static volatile String seenOnClose;

  @Test
  void onCloseATabsCleanupStillReachesItsBrowserStore() {
    seenOnClose = null;
    Harness h = new Harness(() -> new LiveComponent() {

  @Override protected View setup() {
    Player player = useBrowserStore(Player.class);
    createEffect(() -> 1, once -> () -> seenOnClose = player.track.get());
    return () -> T.page("c", T.div(T.span("c")));
  }
    });
    new Page(h.engine, "/", Exchange.empty()).connect();
    h.close();
    assertEquals("none", seenOnClose, "the tab's cleanup ran before its browser ended");
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @BrowserScoped
  public static class Selection extends Store {
    final Signal<String> id = createSignal("a");
  }

  static final class HoldsPerTab extends LiveComponent<HoldsPerTab> {
    /** Each tab's load of "b", by the tab's id. */
    static final Map<String, java.util.concurrent.CompletableFuture<String>> LOADS =
      new java.util.concurrent.ConcurrentHashMap<>();

    @Override protected View setup() {
      Selection selection = useBrowserStore(Selection.class);
      String tab = useTab().id();
      AsyncSupplier<String> body = () -> {
        String id = selection.id.get();
        if ("a".equals(id)) {
          return java.util.concurrent.CompletableFuture.completedFuture("A");
        }
        java.util.concurrent.CompletableFuture<String> load = new java.util.concurrent.CompletableFuture<>();
        LOADS.put(tab, load);
        return load.thenApply(String::toUpperCase);
      };
      var loaded = createMemo(body);
      return () -> T.page("h", T.div(
        T.span("id:" + selection.id.get() + ";loaded:" + loaded.get() + ";"),
        T.button("select").onClick(e -> selection.id.set("b"))));
    }
  }

  /**
   * ADR 0037: each tab has a graph of its own, so a write to the browser's state shows in each tab when that tab's own
   * loads are done. One tab's slow load never holds the other, and neither shows the new id beside the old load.
   */
  @Test
  void eachTabOfABrowserRevealsAWriteWhenItsOwnLoadLands() {
    HoldsPerTab.LOADS.clear();
    try (Harness h = harness(HoldsPerTab::new)) {
      Page first = new Page(h.engine, "/", Exchange.empty());
      String cookie = cookieValue(first.result.setCookies());
      first.connect();
      Page second = new Page(h.engine, "/", withCookie(cookie)).connect();
      int fromFirst = first.conn.size();
      int fromSecond = second.conn.size();
      first.click("select");
      Harness.eventually(() -> HoldsPerTab.LOADS.size() == 2, "each tab's load runs");
      assertTrue(first.conn.since(fromFirst, m -> "patch".equals(m.get("type"))).isEmpty(), "the first tab holds");
      assertTrue(second.conn.since(fromSecond, m -> "patch".equals(m.get("type"))).isEmpty(), "the second tab holds");

      HoldsPerTab.LOADS.get(second.tab).complete("b");
      second.awaitPatch(fromSecond, "id:b;loaded:B;");
      assertTrue(first.conn.since(fromFirst, m -> "patch".equals(m.get("type"))).isEmpty(),
        "the first tab still waits for its own load");
      HoldsPerTab.LOADS.get(first.tab).complete("b");
      first.awaitPatch(fromFirst, "id:b;loaded:B;");
      for (Page page : List.of(first, second)) {
        for (Map<String, String> patch : page.conn.since(0, m -> "patch".equals(m.get("type")))) {
          assertTrue(!patch.get("html").contains("id:b;loaded:A"), patch.get("html"));
        }
      }
    }
  }

  @BrowserScoped
  public static class Remote extends Store {
    static final AtomicInteger ATTEMPTS = new AtomicInteger();
    static volatile java.util.concurrent.CompletableFuture<String> landing;
    private static final AsyncSupplier<String> LOAD = () -> {
      ATTEMPTS.incrementAndGet();
      return landing;
    };
    final Memo<String> value = createMemo(LOAD);
  }

  static final class ReadsRemote extends LiveComponent<ReadsRemote> {
    @Override protected View setup() {
      Remote remote = useBrowserStore(Remote.class);
      return () -> T.page("r", T.div(T.span("value:" + remote.value.get() + ";")));
    }
  }

  /** The load lands on the browser's lane, and the response waiting on the tab's has to hear of it. */
  @Test
  void aPageWaitingOnABrowserLoadIsReleasedWhenItLands() {
    Remote.ATTEMPTS.set(0);
    Remote.landing = new java.util.concurrent.CompletableFuture<>();
    // The default grace: a tab that waits for its first load has not connected yet.
    try (Harness h = new Harness(ReadsRemote::new)) {
      java.util.concurrent.atomic.AtomicReference<ServeResult> served = new java.util.concurrent.atomic.AtomicReference<>();
      Thread request = new Thread(() -> served.set(h.engine.serve("/", Exchange.empty())));
      request.setDaemon(true);
      request.start();
      Harness.eventually(() -> Remote.ATTEMPTS.get() > 0, "the load runs");
      try {
        Thread.sleep(200); // so the response is waiting when it lands
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
      Remote.landing.complete("there");
      Harness.eventually(() -> served.get() != null, "the response goes out");
      assertTrue(served.get().html().contains("value:there;"), served.get().html());
    }
  }

  static final class RetriesRemote extends LiveComponent<RetriesRemote> {
    @Override protected View setup() {
      Remote remote = useBrowserStore(Remote.class);
      return () -> T.page("r", T.div(
        errored(() -> T.span("value:" + remote.value.get() + ";"))
          .withFallback((e, reset) -> T.button("again").onClick(click -> reset.run()))));
    }
  }

  @Test
  void aResetAtABoundaryLoadsABrowserMemoAgain() {
    Remote.ATTEMPTS.set(0);
    Remote.landing = java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("fails on purpose"));
    try (Harness h = harness(RetriesRemote::new)) {
      Page page = new Page(h.engine, "/", Exchange.empty()).connect();
      assertTrue(page.html.contains("again"), page.html);
      assertEquals(1, Remote.ATTEMPTS.get());
      int from = page.conn.size();
      Remote.landing = java.util.concurrent.CompletableFuture.completedFuture("there");
      page.click("again");
      Harness.eventually(() -> Remote.ATTEMPTS.get() == 2, "the source loads again");
      page.awaitPatch(from, "value:there;");
    }
  }

  static final class ShowsRemoteFailure extends LiveComponent<ShowsRemoteFailure> {
    @Override protected View setup() {
      Remote remote = useBrowserStore(Remote.class);
      remote.value.withStaleOnError();
      return () -> T.page("r", T.div(
        T.span("value:" + remote.value.get() + ";failed:" + failed(remote.value) + ";"),
        T.button("again").onClick(e -> refresh(remote.value))));
    }
  }

  @Test
  void failedFollowsABrowserMemoFromATab() {
    Remote.landing = java.util.concurrent.CompletableFuture.completedFuture("one");
    try (Harness h = harness(ShowsRemoteFailure::new)) {
      Page page = new Page(h.engine, "/", Exchange.empty()).connect();
      assertTrue(page.html.contains("value:one;failed:false;"), page.html);
      int from = page.conn.size();
      Remote.landing = java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("fails on purpose"));
      page.click("again");
      page.awaitPatch(from, "value:one;failed:true;");
    }
  }
}
