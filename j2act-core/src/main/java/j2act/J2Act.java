package j2act;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import j2act.internal.dev.ClassWatch;
import j2act.internal.dev.DevMode;
import j2act.internal.dev.HotSwap;
import j2act.internal.json.Json;
import j2act.internal.modules.Modules;

/**
 * The runtime a transport adapter drives: serve() for full-page loads, onMessage()
 * and onClose() for the socket. Holds tabs and evicts them on idle timeout or
 * after the reconnect grace window (ADR 0010). Servlet-agnostic (ADR 0004).
 */
public final class J2Act implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger("j2act");

  /** Where adapters serve download tokens, next to the socket mount (ADR 0012). */
  public static final String DOWNLOAD_PATH = "/_j2act/dl/";
  /**
   * Where a page fetches its browser cookie when it first used browser state over its socket
   * (ADR 0030): GET BROWSER_PATH + token; the adapter sets claimBrowserCookie's header. A GET, so
   * a host's CSRF filter lets it through: the one-time token, sent only over the page's socket,
   * is what guards it.
   */
  public static final String BROWSER_PATH = "/_j2act/browser/";
  /** The HttpOnly cookie that is the browser (ADR 0030). */
  public static final String BROWSER_COOKIE = "j2-browser";
  /** Where adapters accept upload chunks: POST UPLOAD_PATH + token + "?o=" + offset (ADR 0006). */
  public static final String UPLOAD_PATH = "/_j2act/up/";
  /** Where adapters serve client modules: GET MODULE_PATH + hash/package/Name.client.js (ADR 0022). */
  public static final String MODULE_PATH = "/_j2act/m/";

  final PageResolver resolver;
  final Executor executor;
  /** Where blocking work runs: a share of executor, in turns per tab (ADR 0037). */
  final Work work;
  /** This server's part of a cluster, or null for a server on its own (ADR 0037). */
  final Peers peers;
  final MembersInjector injector;
  /** The container's lookup by type, or null without one (ADR 0030). */
  private final Function<Class<?>, Object> storeLookup;
  private final Map<Class<?>, java.util.function.Supplier<?>> storeFactories;
  private final Function<Exchange, AuthCtx> identity;
  final String contextPath;
  final Clock clock;
  final long reconnectGraceMillis;
  final long idleTimeoutMillis;
  final long streamDeadlineMillis;
  private final long shellDeadlineMillis;
  final long pendingMillis;
  final long pendingMinMillis;
  final long downloadTtlMillis;
  final Stats stats = new Stats();
  /** Unclaimed download tokens; each is removed by its one fetch or by its TTL. */
  final ConcurrentHashMap<String, DownloadStream> downloads = new ConcurrentHashMap<>();
  /** Uploads in flight by token. */
  final ConcurrentHashMap<String, UploadSink> uploads = new ConcurrentHashMap<>();
  private final Path configuredUploadDir;
  private volatile Path uploadDir;
  final long uploadIdleMillis;
  final Function<AuthCtx, RateLimit> rateLimit;
  private final int maxFrameSize;
  final int maxQueuedEvents;
  final long maxUnacknowledged;
  final int maxPendingClientCalls;
  final Preload defaultPreload;
  final long preloadHoldMillis;
  final JsonBinding json;
  /** Classes a store holds as one value (ADR 0035), asked once per class. */
  private final java.util.function.Predicate<Class<?>> storeOpaque;
  private final java.util.concurrent.ConcurrentHashMap<Class<?>, Boolean> storeOpaqueSeen =
    new java.util.concurrent.ConcurrentHashMap<>();
  final Function<Exchange, String> cspNonce;
  /** Retained State (ADR 0026): where snapshots go, how long they live, and per-type codecs. */
  final Snapshots snapshots;
  /** How long a closed tab's snapshot waits to be reopened; 0 deletes it at once (ADR 0030). */
  final long closedTabRetentionMillis;
  /** How long a tab stays hidden before its page pauses; 0 when auto-pause is off. */
  final long autoPauseMillis;
  /**
   * The tab's instance of a store (ADR 0030): the container's, when there is one, else made
   * on first use in the tab with its registered factory or its no-argument constructor.
   */
  <S extends Store> S store(Tab tab, Class<S> type) {
    if (!Scope.storeClass(type).isAnnotationPresent(TabScoped.class)) {
      throw new IllegalArgumentException(type.getName()
        + (Scope.storeClass(type).isAnnotationPresent(BrowserScoped.class)
          ? " is a browser store: reach it with browser(" + type.getSimpleName() + ".class)"
          : " is not a store: annotate it @TabScoped") + " (ADR 0030)");
    }
    if (storeLookup != null) {
      return type.cast(storeLookup.apply(type));
    }
    return tab.store(type, () -> newStore(type), null);
  }

  private <S extends Store> S newStore(Class<S> type) {
    java.util.function.Supplier<?> factory = storeFactories.get(type);
    S store;
    if (factory != null) {
      store = type.cast(factory.get());
    } else {
      try {
        java.lang.reflect.Constructor<S> constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        store = constructor.newInstance();
      } catch (ReflectiveOperationException | RuntimeException e) {
        throw new IllegalStateException(type.getName() + " needs a no-argument constructor, or register it"
          + " with withStore(" + type.getSimpleName() + ".class, ...) (ADR 0030)", e);
      }
    }
    injector.inject(store);
    return store;
  }

  // ---- browsers (ADR 0030)

  private static final Object[] BROWSER_LOCKS = new Object[64];

  static {
    for (int i = 0; i < BROWSER_LOCKS.length; i++) {
      BROWSER_LOCKS[i] = new Object();
    }
  }

  /** Tabs taken out of tabs but not disposed yet, by token, so a restore can wait for their save (ADR 0030). */
  private final ConcurrentHashMap<String, Tab> closingTabs = new ConcurrentHashMap<>();

  private void closing(Tab tab) {
    if (!tab.ended.isDone()) {
      closingTabs.put(tab.token, tab);
      tab.ended.whenComplete((v, e) -> closingTabs.remove(tab.token, tab));
    }
  }

  /** The tab whose page carries this token while it is closing: out of tabs, not disposed yet. */
  Tab closingTab(String token) {
    return closingTabs.get(token);
  }

  /** The tab whose page carries this token while it lives or is still closing, or null. */
  Tab liveTab(String token) {
    Tab closing = closingTabs.get(token);
    if (closing != null) {
      return closing;
    }
    for (Tab tab : tabs.values()) {
      if (!tab.disposed && tab.token.equals(token)) {
        return tab;
      }
    }
    return null;
  }

  /** The j2-browser cookie a request carries, when it looks like one j2act minted. */
  static String browserCookie(Exchange exchange) {
    String value = exchange.cookie(BROWSER_COOKIE).orElse(null);
    return value != null && value.matches("[A-Za-z0-9_-]{32}") ? value : null;
  }

  /**
   * Applies the identity rules to a page load's browser cookie whether or not the page uses browser
   * state (ADR 0030). An anonymous browser loaded by a user, such as on the page a login lands on,
   * records the user. A browser bound to another principal, such as on the page a logout lands on,
   * loses its cookie, so a later login, by the same user or another, never brings it back.
   */
  private void checkBrowserCookie(Tab tab) {
    if (cookieBelongsElsewhere(tab, () -> {
      AuthCtx auth = tab.currentAuth();
      return auth.isAnonymous() ? null : auth.name();
    })) {
      tab.browserCookie = null;
      tab.pendingBrowserCookie = browserCookieClearHeader();
    }
  }

  /**
   * The identity rules for a tab's browser cookie, joined or not: an anonymous browser records the
   * principal, in memory or in its stored snapshot; true when the cookie belongs to another
   * principal and must go. The principal is only resolved when the cookie names a known browser.
   */
  private boolean cookieBelongsElsewhere(Tab tab, java.util.function.Supplier<String> currentPrincipal) {
    String cookie = tab.browserCookie;
    if (cookie == null) {
      return false;
    }
    Browser browser = browsers.get(Browser.idOf(cookie));
    Retained.Snapshot stored = browser == null ? snapshots.browserSnapshot(cookie) : null;
    if (browser == null && stored == null) {
      return false; // nothing of it is left to protect: its first use makes a fresh browser
    }
    String principal = currentPrincipal.get();
    String bound;
    if (browser != null) {
      synchronized (browser) {
        if (browser.ended) {
          // It retired since the lookup, with its snapshot saved, and its hub is gone: whoever logged
          // in has to go on that snapshot, or it stays anonymous for another account to restore.
          browsers.remove(browser.id, browser);
          return cookieBelongsElsewhere(tab, () -> principal);
        }
        bound = browser.principal;
        if (bound == null && principal != null) {
          recordPrincipal(browser, principal);
          return false;
        }
      }
    } else {
      bound = stored.principal;
      if (bound == null && principal != null) {
        snapshots.bindBrowser(cookie, stored, principal);
        return false;
      }
    }
    return bound != null && !bound.equals(principal);
  }

  /** Retires the tab with this token if it lost its socket, as a page whose goodbye never arrived; true if it did. */
  boolean retireDisconnected(String token) {
    Tab tab = liveTab(token);
    // byConnection drops a closed socket at once; the tab's own connection field follows on its lane.
    if (tab == null || closingTabs.get(token) != null || byConnection.containsValue(tab)) {
      return false;
    }
    retire(tab, "");
    return true;
  }

  /** The Set-Cookie value that drops the browser cookie. */
  private String browserCookieClearHeader() {
    return BROWSER_COOKIE + "=; Path=" + (contextPath.isEmpty() ? "/" : contextPath) + "; Max-Age=0; HttpOnly; SameSite=Lax";
  }

  private String browserCookieHeader(String cookie) {
    return BROWSER_COOKIE + "=" + cookie + "; Path=" + (contextPath.isEmpty() ? "/" : contextPath)
      + "; Max-Age=34560000; HttpOnly; SameSite=Lax";
  }

  /**
   * The browser a tab belongs to, joined on first use of browser state. The identity rules
   * follow Spring Security's defaults: an anonymous browser that logs in keeps its state and
   * records the user; a logout or another user starts a new browser with a new cookie.
   */
  Browser browserOf(Tab tab) {
    if (tab.hubFor != null) {
      return tab.hubFor;
    }
    Browser joined = tab.browser;
    if (joined != null) {
      return joined;
    }
    synchronized (tab) {
      if (tab.browser != null) {
        return tab.browser;
      }
      if (tab.disposed) {
        throw new IllegalStateException("tab " + tab.id + " has ended");
      }
      AuthCtx auth = tab.currentAuth();
      String principal = auth.isAnonymous() ? null : auth.name();
      String cookie = tab.browserCookie;
      boolean minted = false;
      while (true) {
        if (cookie == null) {
          cookie = newSecret(24);
          minted = true;
        }
        joined = join(cookie, tab, principal);
        if (joined != null) {
          break;
        }
        cookie = null; // logged out, or another user: a browser of its own
      }
      tab.browser = joined;
      tab.joinedBrowser();
      if (minted) {
        tab.browserCookie = cookie;
        tab.mintedBrowserCookie = tab.pendingBrowserCookie = browserCookieHeader(cookie);
        if (tab.connection != null) {
          tab.post(() -> offerBrowserCookie(tab));
        }
      }
      return joined;
    }
  }

  /** Joins the browser with this cookie, made or restored if need be; null when it belongs to someone else. */
  private Browser join(String cookie, Tab tab, String principal) {
    String id = Browser.idOf(cookie);
    while (true) {
      Browser browser = browsers.get(id);
      if (browser == null) {
        // One maker per cookie, so the hub that consumes the snapshot is the one that stays.
        synchronized (BROWSER_LOCKS[Math.floorMod(id.hashCode(), BROWSER_LOCKS.length)]) {
          browser = browsers.get(id);
          if (browser == null) {
            browser = newBrowser(cookie, tab, principal);
            if (browser == null) {
              return null;
            }
            browsers.putIfAbsent(id, browser);
            browser = browsers.get(id);
          }
        }
      }
      synchronized (browser) {
        if (!browser.ended) {
          if (browser.principal != null && !browser.principal.equals(principal)) {
            return null;
          }
          if (browser.principal == null && principal != null) {
            recordPrincipal(browser, principal);
          }
          if (browser.cookie == null) {
            // Held here for another server's tabs until now: this server has its cookie too.
            browser.cookie = cookie;
          }
          // A browser still saving after its last tab comes back as it was: its values are all here.
          browser.retired = false;
          browser.joins++;
          browser.tabs.add(tab);
        } else {
          browser = null;
        }
      }
      if (browser != null) {
        browser.tabsChanged();
        return browser;
      }
      // It ended between the lookup and the lock, after its snapshot landed: the next one restores it.
    }
  }

  /** A new hub, with its retained values back if it saved some for this identity; null when they belong to another user. */
  private Browser newBrowser(String cookie, Tab tab, String principal) {
    if (peers != null) {
      return newClusteredBrowser(cookie, tab, principal);
    }
    return newLocalBrowser(cookie, Browser.idOf(cookie), Browser.storageIdOf(cookie), tab.exchange, null, principal);
  }

  /** A browser's id in the cluster: of the cookie's hash, never the cookie. */
  static String browserStoreId(String browserId) {
    return "browser|" + browserId;
  }

  /**
   * A browser's hub in a cluster (ADR 0037): held here when its lease says so, else a stub of the server that holds
   * it, which says whether the browser is this principal's before anything of it shows here.
   */
  private Browser newClusteredBrowser(String cookie, Tab tab, String principal) {
    String id = Browser.idOf(cookie);
    String storeId = browserStoreId(id);
    j2act.cluster.SharedLeases.Lease lease = peers.remote.acquire(storeId);
    if (lease.holder.equals(peers.self)) {
      Remote.Owned held = peers.remote.owned(storeId);
      if (held != null) {
        // Held here for another server's tabs already: join checks the principal.
        return held.entry.browser;
      }
      Browser browser = newLocalBrowser(cookie, id, Browser.storageIdOf(cookie), tab.exchange, null, principal);
      if (browser != null) {
        clusterBrowser(browser, newSecret(12));
        peers.remote.own(storeId, browser.cluster, lease);
      }
      return browser;
    }
    Tab hub = new Tab(this, new ReactiveHost(this), "browser:" + newSecret(9), newSecret(18), tab.exchange, "/");
    Browser browser = new Browser(this, cookie, hub, principal);
    hub.hubFor = browser;
    SharedHub entry = clusterBrowser(browser, newSecret(12));
    entry.stub = new Stub(peers, entry, storeId, "browser", id, null);
    entry.stub.opening(browser.storageId, principal, tab.currentAuth());
    peers.stubs.put(storeId, entry.stub);
    entry.stub.start(lease.holder);
    Boolean mine = entry.stub.whetherMine(peers.cluster.callTimeout().toMillis());
    if (Boolean.FALSE.equals(mine)) {
      entry.stub.close();
      peers.stubs.remove(storeId, entry.stub);
      hub.post(() -> hub.dispose(null));
      return null;
    }
    return browser;
  }

  private SharedHub clusterBrowser(Browser browser, String generation) {
    SharedHub entry = new SharedHub(this, browser, generation);
    browser.cluster = entry;
    browser.hub.cluster = entry;
    return entry;
  }

  /**
   * A browser's hub held here, with its retained values back if it saved some for this identity; null when they
   * belong to another user. With no cookie, it is held for another server's tabs, opened with their identity.
   */
  private Browser newLocalBrowser(String cookie, String browserId, String storageId, Exchange exchange,
      AuthCtx openedAs, String principal) {
    Map<String, String> entries = null;
    String id = storageId;
    try {
      Optional<String> stored = snapshots.storage.load(id);
      if (stored.isPresent()) {
        snapshots.storage.delete(id);
        Retained.Snapshot snapshot = Retained.decode(stored.get());
        if (snapshot.expiresAt > clock.millis()) {
          if (snapshot.principal != null && !snapshot.principal.equals(principal)) {
            return null;
          }
          entries = new ConcurrentHashMap<>(snapshot.entries);
        }
      }
    } catch (RuntimeException e) {
      log(System.Logger.Level.WARNING, "a browser's retained state could not be restored", e);
    }
    // A graph of its own (ADR 0037): its tabs read its values through their own.
    Tab hub = new Tab(this, new ReactiveHost(this), "browser:" + newSecret(9), newSecret(18), exchange, "/");
    if (openedAs != null) {
      hub.presetAuth(openedAs);
    }
    Browser browser = new Browser(this, cookie, browserId, storageId, hub, principal);
    hub.hubFor = browser;
    hub.snapshot.restore(entries);
    return browser;
  }

  /**
   * Another server's tab opens a browser whose lease this server has (ADR 0037): it is held here from now on, restored
   * from its Retained State, unless that is another principal's. False when it is.
   */
  boolean openBrowserHere(String storeId, String browserId, String storageId, String principal, AuthCtx auth,
      j2act.cluster.SharedLeases.Lease lease) {
    synchronized (BROWSER_LOCKS[Math.floorMod(browserId.hashCode(), BROWSER_LOCKS.length)]) {
      if (peers.remote.owned(storeId) != null) {
        return true;
      }
      Browser browser = browsers.get(browserId);
      if (browser == null || browser.cluster == null || browser.cluster.stub != null) {
        browser = newLocalBrowser(null, browserId, storageId, Exchange.empty(), auth, principal);
        if (browser == null) {
          return false;
        }
        Browser here = browsers.get(browserId);
        if (here == null) {
          // This server's own tabs of it, when one comes, go on with this one.
          browsers.put(browserId, browser);
        }
      }
      clusterBrowser(browser, newSecret(12));
      peers.remote.own(storeId, browser.cluster, lease);
      return true;
    }
  }

  /** A store another server held and handed this one as it stopped (ADR 0037), with all it had there. */
  void take(j2act.cluster.SharedLeases.Lease lease, SharedHub.Handed handed) {
    if (handed.browser()) {
      takeBrowser(lease, handed);
    } else {
      takeShared(lease, handed);
    }
  }

  /**
   * A browser's stores another server held and handed this one as it stopped (ADR 0037): they go on here with their
   * plain values and Retained State, each made when one of its tabs asks for it again.
   */
  private void takeBrowser(j2act.cluster.SharedLeases.Lease lease, SharedHub.Handed handed) {
    String browserId = handed.key;
    String storeId = lease.store;
    synchronized (BROWSER_LOCKS[Math.floorMod(browserId.hashCode(), BROWSER_LOCKS.length)]) {
      if (peers.remote.owned(storeId) != null) {
        throw new IllegalStateException("this server holds that browser's stores already");
      }
      Tab hub = new Tab(this, new ReactiveHost(this), "browser:" + newSecret(9), newSecret(18), Exchange.empty(), "/");
      hub.presetAuth(Remote.authOf(handed.auth));
      Browser browser = new Browser(this, null, browserId, handed.storage, hub, handed.principal);
      hub.hubFor = browser;
      hub.snapshot.restore(new ConcurrentHashMap<>(handed.retained));
      // Its stores are made when a tab asks for them again: each takes its values from here then.
      hub.handed = new ConcurrentHashMap<>(handed.values);
      hub.host.hop(() -> hub.host.published().revision = handed.revision + 1);
      clusterBrowser(browser, handed.generation);
      Browser here = browsers.get(browserId);
      if (here == null) {
        browsers.put(browserId, browser);
      }
      peers.remote.own(storeId, browser.cluster, lease, handed.applied);
    }
  }

  /** The store of type on a browser's hub held here, made with the container or as a tab's would be. */
  Store browserStoreOnHub(Tab hub, Class<? extends Store> type) {
    if (storeLookup != null) {
      return Tracking.in(hub, null, () -> type.cast(storeLookup.apply(type)));
    }
    return hub.store(type, () -> newStore(type), null);
  }

  /** A 303 for a page load, carrying the browser cookie its render minted, so the next page joins the same browser. */
  private static ServeResult redirect(Tab tab, String location) {
    String cookie = tab.pendingBrowserCookie;
    tab.pendingBrowserCookie = null;
    return new ServeResult(303, "", location,
      cookie == null ? java.util.Collections.emptyList() : java.util.Collections.singletonList(cookie));
  }

  /**
   * Lane-only. A live tab's identity changed (ADR 0004): the same rules as on mount. Anonymous to
   * a user keeps the browser and records the user; a logout or another user detaches the tab,
   * whose readers re-render and join a new browser, with a new cookie, on their next use.
   */
  void identityChanged(Tab tab, AuthCtx auth) {
    Browser browser = tab.browser;
    String principal = auth.isAnonymous() ? null : auth.name();
    if (browser == null) {
      // Not joined yet, but its cookie may still name a browser bound to the identity it had.
      if (cookieBelongsElsewhere(tab, () -> principal)) {
        tab.browserCookie = null;
        tab.mintedBrowserCookie = tab.pendingBrowserCookie = browserCookieClearHeader();
        offerBrowserCookie(tab);
      }
      return;
    }
    synchronized (browser) {
      if (browser.principal == null || browser.principal.equals(principal)) {
        if (browser.principal == null && principal != null) {
          recordPrincipal(browser, principal);
        }
        return;
      }
    }
    tab.detachBrowser();
    // The page drops the old cookie now, over a one-time URL, even if nothing it shows reads browser
    // state; a later use of browser state mints a fresh one, replacing this offer.
    tab.mintedBrowserCookie = tab.pendingBrowserCookie = browserCookieClearHeader();
    offerBrowserCookie(tab);
  }

  /**
   * Holding the browser's lock. An anonymous browser logs in: it records the user, and a checkpoint
   * already in storage is saved again at once, so storage never holds this user's values as
   * anonymous ones another account could restore after a crash.
   */
  void recordPrincipal(Browser browser, String principal) {
    browser.principal = principal;
    SharedHub cluster = browser.cluster;
    if (cluster != null && cluster.stub != null) {
      // The server holding its stores records it, and says so to the others (ADR 0037).
      cluster.stub.principal(principal);
      return;
    }
    if (cluster != null) {
      peers.remote.principalIs(cluster, principal);
    }
    Tab hub = browser.hub;
    hub.post(() -> {
      if (hub.disposed) {
        return;
      }
      hub.snapshot.dirty = true;
      if (hub.snapshot.stored) {
        snapshots.persistBrowser(browser);
      }
    });
  }

  /**
   * The server holding a browser's stores says whose it is (ADR 0037). A tab here of another identity leaves it, as
   * when its own identity changed: what it shows of the browser goes, and its cookie with it.
   */
  void browserPrincipalHeard(Browser browser, String principal) {
    synchronized (browser) {
      if (principal == null || principal.equals(browser.principal)) {
        return;
      }
      browser.principal = principal;
    }
    for (Tab tab : browser.tabs) {
      tab.post(() -> identityChanged(tab, tab.currentAuth()));
    }
  }

  /** A tab of this browser ended or left it; the last one gives the browser the grace window a tab has. */
  void leaveBrowser(Tab tab, Browser browser) {
    boolean empty;
    long joins;
    synchronized (browser) {
      browser.tabs.remove(tab);
      empty = browser.tabs.isEmpty() && browser.remoteHolds == 0 && !browser.retired;
      joins = browser.joins;
    }
    browser.tabsChanged();
    idleBrowser(browser, empty, joins);
  }

  /** With no tab here and no other server holding it, a browser retires after the grace window a tab has. */
  private void idleBrowser(Browser browser, boolean empty, long joins) {
    if (empty) {
      // A full grace window after the latest tab left: a tab that came and went meanwhile restarts it.
      later(browser.hub, reconnectGraceMillis, () -> {
        synchronized (browser) {
          if (browser.joins != joins) {
            return;
          }
        }
        retireBrowser(browser, false);
      });
    }
  }

  /** Saves the retained values of a browser left without tabs, on its hub's lane, and ends it. */
  private CompletableFuture<Void> retireBrowser(Browser browser, boolean closing) {
    CompletableFuture<Void> saved;
    synchronized (browser) {
      if (browser.ended || browser.retired || !closing && (!browser.tabs.isEmpty() || browser.remoteHolds > 0)) {
        return browser.saved;
      }
      // Stays in browsers until its snapshot landed: a tab arriving meanwhile revives it, and none waits.
      browser.retired = true;
      saved = browser.saved = new CompletableFuture<>();
    }
    Tab hub = browser.hub;
    hub.post(() -> {
      hub.snapshot.persisting();
      // Saved even when unchanged since a checkpoint; with nothing left to keep, a stale save is deleted.
      hub.snapshot.stored = true;
      snapshots.persistBrowser(browser).whenComplete((v, e) -> {
        boolean end;
        synchronized (browser) {
          // Only the latest retirement ends it: an older save landing late must not end a browser
          // that was revived and retired again, whose own save is still on its way.
          end = closing || browser.retired && browser.saved == saved;
          if (end) {
            browser.ended = true;
            SharedHub c = browser.cluster;
            if (c != null && c.stub == null && !c.handedOff) {
              // Before it leaves the map: a tab that comes now waits for its lease's release (Remote.acquire).
              peers.remote.ended(c);
            }
            browsers.remove(browser.id, browser);
          }
        }
        if (end) {
          SharedHub c = browser.cluster;
          if (c != null && c.stub != null) {
            c.stub.close();
            peers.stubs.remove(c.stub.store, c.stub);
          }
          hub.post(() -> hub.dispose(null));
        }
        saved.complete(null);
      });
    });
    return saved;
  }

  /** Lane-only. Hands a connected page the URL that sets its new browser cookie. */
  private void offerBrowserCookie(Tab tab) {
    String cookie = tab.pendingBrowserCookie;
    if (cookie == null || tab.connection == null) {
      return;
    }
    tab.pendingBrowserCookie = null;
    String token = newSecret(24);
    if (tab.browserCookieOffer != null) {
      // Clearing the old cookie, then a fresh one: the page's fetches may land in any order.
      browserCookieOffers.remove(tab.browserCookieOffer);
    }
    tab.browserCookieOffer = token;
    browserCookieOffers.put(token,
      new java.util.AbstractMap.SimpleImmutableEntry<>(cookie, clock.millis() + downloadTtlMillis));
    tab.send(Json.object("type", "browserCookie", "url", contextPath + BROWSER_PATH + token));
  }

  /**
   * The Set-Cookie value for a GET of BROWSER_PATH + token, once; null (answer 404) for an
   * unknown or used token. The adapter adds "; Secure" on HTTPS.
   */
  public String claimBrowserCookie(String token) {
    Map.Entry<String, Long> offer = token == null ? null : browserCookieOffers.remove(token);
    return offer == null || offer.getValue() < clock.millis() ? null : offer.getKey();
  }

  /** The browser's instance of a @BrowserScoped store: the container's, else made on first use in the browser. */
  <S extends Store> S browserStore(Tab tab, Class<S> type) {
    if (!Scope.storeClass(type).isAnnotationPresent(BrowserScoped.class)) {
      throw new IllegalArgumentException(type.getName()
        + " is not a browser store: annotate it @BrowserScoped (ADR 0030)");
    }
    if (storeLookup != null) {
      return type.cast(storeLookup.apply(type));
    }
    return browserOf(tab).hub.store(type, () -> newStore(type), null);
  }

  // ---- shared stores (ADR 0037)

  /** A @SharedScoped store's class and key. */
  private static final class SharedId {
    final Class<?> type;
    final Object key;

    SharedId(Class<?> type, Object key) {
      this.type = type;
      this.key = key;
    }

    @Override public boolean equals(Object other) {
      return other instanceof SharedId && ((SharedId) other).type == type && ((SharedId) other).key.equals(key);
    }

    @Override public int hashCode() {
      return type.hashCode() * 31 + key.hashCode();
    }
  }

  /** The @SharedScoped stores live on this server, by class and key. */
  final ConcurrentHashMap<SharedId, SharedHub> shared = new ConcurrentHashMap<>();

  /**
   * The instance of a @SharedScoped store for key, made on first use (ADR 0037). What looked it up holds it: a
   * component until it leaves the page, other code of a tab until the tab ends, a store until its own end.
   */
  <S extends Store> S sharedStore(Tab tab, Class<S> type, Object key) {
    requireShared(type);
    SharedHub entry = joinShared(type, key == null ? Store.APPLICATION : key);
    Scope scope = Tracking.scope() != null ? Tracking.scope() : Scope.settingUp();
    Runnable release = () -> releaseShared(entry);
    boolean held;
    if (scope != null && !scope.disposed && scope.tab == tab) {
      held = scope.holdOnce(entry, release);
    } else {
      held = tab.holdOnce(entry, release);
    }
    if (!held) {
      // It holds the store already: the lookup's count goes again.
      releaseShared(entry);
    }
    if (entry.tabs.add(tab)) {
      tab.ended.whenComplete((v, e) -> entry.tabs.remove(tab));
    }
    return type.cast(entry.store);
  }

  /**
   * A store this server held ended here while it lives on elsewhere, as when its lease went (ADR 0037): the pages here
   * that use it hold this object, from their components' setup(), and it no longer changes. Each mounts again, its
   * Retained State saved first as on a shutdown (ADR 0026), so its components look the store up where it lives now.
   */
  void remountUsers(SharedHub entry) {
    for (Tab tab : new java.util.ArrayList<>(entry.tabs)) {
      if (tabs.get(tab.id) == tab && !tab.disposed) {
        retire(tab, "expired");
      }
    }
    entry.tabs.clear();
  }

  /**
   * The instance of a @SharedScoped store for key, from code outside any tab, such as a message listener (ADR 0037).
   * Nothing holds it: it lives while pages read it or hold it, and a grace window after this call.
   */
  public <S extends Store> S sharedStore(Class<S> type, Object key) {
    requireShared(type);
    SharedHub entry = joinShared(type, key == null ? Store.APPLICATION : key);
    releaseShared(entry);
    return type.cast(entry.store);
  }

  private static void requireShared(Class<?> type) {
    if (!Scope.storeClass(type).isAnnotationPresent(SharedScoped.class)) {
      throw new IllegalArgumentException(type.getName() + " is not a shared store: annotate it @SharedScoped (ADR 0037)");
    }
  }

  private static final Object[] SHARED_LOCKS = new Object[64];

  static {
    for (int i = 0; i < SHARED_LOCKS.length; i++) {
      SHARED_LOCKS[i] = new Object();
    }
  }

  /**
   * The lock under which a store is made here, by its class and key: a page's first lookup, another server opening
   * it, and a takeover all take the same one, so only one of them makes it.
   */
  private static Object sharedLock(SharedId id) {
    return SHARED_LOCKS[Math.floorMod(id.hashCode(), SHARED_LOCKS.length)];
  }

  /** The live hub for the key, made or revived, with one more holder. */
  private SharedHub joinShared(Class<? extends Store> type, Object key) {
    SharedId id = new SharedId(type, key);
    while (true) {
      SharedHub entry = shared.get(id);
      if (entry == null) {
        // One maker per key, so the hub that consumes the snapshot is the one that stays.
        synchronized (sharedLock(id)) {
          entry = shared.get(id);
          if (entry == null) {
            entry = newShared(type, key);
            shared.put(id, entry);
          }
        }
      }
      synchronized (entry) {
        if (!entry.ended) {
          // One saving after its last holder comes back as it was: its values are all here.
          entry.retired = false;
          entry.holders++;
          entry.changes++;
          return entry;
        }
      }
      // It ended between the lookup and the lock, after its snapshot landed: the next one restores it.
    }
  }

  /** The leases of the cluster's stores: the configured ones, or those each store's home server keeps. */
  j2act.cluster.SharedLeases leases() {
    j2act.cluster.SharedLeases configured = peers.cluster.leases();
    return configured != null ? configured : peers.homeLeases;
  }

  /**
   * A store's id in the cluster: its class, and its key's class and JSON. With the key's class, keys that write alike,
   * as 1 and 1L, are other stores here, as they are on one server (SharedId).
   */
  String sharedId(Class<?> type, Object key) {
    return type.getName() + "|" + (key == Store.APPLICATION ? "" : key.getClass().getName() + ":" + json.write(key));
  }

  /**
   * Where a store lives in a cluster (ADR 0037): this server, when its lease says so, or a stub of it whose values
   * come from the server that holds it. The first lookup of a store on a server waits for the lease.
   */
  private SharedHub newClustered(Class<? extends Store> type, Object key) {
    String id = sharedId(type, key);
    j2act.cluster.SharedLeases.Lease lease = peers.remote.acquire(id);
    if (lease.holder.equals(peers.self)) {
      Remote.Owned held = peers.remote.owned(id);
      if (held != null) {
        // Another server opened it here first, or it moved here: this server's pages read that one.
        return held.entry;
      }
      SharedHub entry = newLocal(type, key, null);
      peers.remote.own(id, entry, lease);
      return entry;
    }
    Tab hub = new Tab(this, new ReactiveHost(this), "shared:" + newSecret(9), newSecret(18), Exchange.empty(), "/");
    SharedHub entry = new SharedHub(this, type, key, newSecret(12), hub);
    String keyJson = key == Store.APPLICATION ? null : json.write(key);
    entry.stub = new Stub(peers, entry, id, type.getName(), keyJson, key == Store.APPLICATION ? null
      : key.getClass().getName());
    peers.stubs.put(id, entry.stub);
    hub.sharedFor = entry;
    hub.cluster = entry;
    hub.host.unread = () -> idleShared(entry);
    makeStore(entry, type, key);
    entry.stub.start(lease.holder);
    return entry;
  }

  /**
   * Another server, or a stub here, opens a store whose lease this server has (ADR 0037): it starts here if it has
   * not, apart from what this server's own pages may have of it as a stub.
   */
  @SuppressWarnings("unchecked")
  void openOwned(String id, String typeName, String keyJson, String keyType, j2act.cluster.SharedLeases.Lease lease) {
    if (peers.remote.owned(id) != null) {
      return;
    }
    Class<? extends Store> type;
    Object key;
    try {
      type = (Class<? extends Store>) Class.forName(typeName, false, resourceLoader);
      key = keyJson == null ? Store.APPLICATION : json.read(keyJson, Class.forName(keyType, false, resourceLoader));
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e.getMessage() + " is not on this server: every server runs the same build", e);
    }
    requireShared(type);
    synchronized (sharedLock(new SharedId(type, key))) {
      if (peers.remote.owned(id) != null) {
        return;
      }
      SharedHub here = shared.get(new SharedId(type, key));
      SharedHub entry = here != null && here.stub == null ? here : newLocal(type, key, null);
      if (here == null) {
        // This server's own pages find it too; with a stub here, they go on reading it through that.
        shared.put(new SharedId(type, key), entry);
      }
      peers.remote.own(id, entry, lease);
    }
  }

  /**
   * A store another server held and handed this one as it stopped (ADR 0037): it goes on here, the same instance to
   * the servers that read it, with its plain values and its Retained State, and its revisions numbered on from there.
   */
  @SuppressWarnings("unchecked")
  private void takeShared(j2act.cluster.SharedLeases.Lease lease, SharedHub.Handed handed) {
    String typeName = handed.type;
    String keyJson = handed.key;
    String keyType = handed.keyType;
    Class<? extends Store> type;
    Object key;
    try {
      type = (Class<? extends Store>) Class.forName(typeName, false, resourceLoader);
      key = keyJson == null ? Store.APPLICATION : json.read(keyJson, Class.forName(keyType, false, resourceLoader));
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e.getMessage() + " is not on this server: every server runs the same build", e);
    }
    requireShared(type);
    String id = lease.store;
    synchronized (sharedLock(new SharedId(type, key))) {
      if (peers.remote.owned(id) != null) {
        throw new IllegalStateException("this server holds " + id + " already");
      }
      SharedHub here = shared.get(new SharedId(type, key));
      if (here != null && here.stub == null) {
        throw new IllegalStateException("this server has a store of its own for " + id);
      }
      SharedHub entry = newLocal(type, key, handed);
      if (here == null) {
        shared.put(new SharedId(type, key), entry);
      }
      peers.remote.own(id, entry, lease, handed.applied);
    }
  }

  /** One more holder of a store held here, for a server that opened it; false when it ends meanwhile. */
  boolean holdShared(SharedHub entry) {
    Browser browser = entry.browser;
    if (browser != null) {
      synchronized (browser) {
        if (browser.ended) {
          return false;
        }
        browser.retired = false;
        browser.remoteHolds++;
        browser.joins++;
        return true;
      }
    }
    synchronized (entry) {
      if (entry.ended) {
        return false;
      }
      entry.retired = false;
      entry.holders++;
      entry.changes++;
      return true;
    }
  }

  void letGoShared(SharedHub entry) {
    Browser browser = entry.browser;
    if (browser != null) {
      boolean empty;
      long joins;
      synchronized (browser) {
        browser.remoteHolds--;
        empty = browser.tabs.isEmpty() && browser.remoteHolds == 0 && !browser.retired;
        joins = browser.joins;
      }
      idleBrowser(browser, empty, joins);
      return;
    }
    releaseShared(entry);
  }

  /** A store whose lease this server lost ends at once, saving nothing: another server holds it now. */
  void endShared(SharedHub entry) {
    Browser browser = entry.browser;
    if (browser != null) {
      synchronized (browser) {
        if (browser.ended) {
          return;
        }
        browser.ended = true;
        browsers.remove(browser.id, browser);
      }
      // Its tabs here join it again, wherever it is now, the next time they use it.
      for (Tab tab : browser.tabs) {
        tab.post(tab::leaveEndedBrowser);
      }
      entry.hub.post(() -> entry.hub.dispose(null));
      return;
    }
    synchronized (entry) {
      if (entry.ended) {
        return;
      }
      entry.ended = true;
      shared.remove(new SharedId(entry.type, entry.key), entry);
    }
    entry.hub.post(() -> entry.hub.dispose(null));
  }

  /** Another server's message for a stub here. */
  void stub(Link link, String type, java.util.Map<String, Object> m) {
    Stub stub = peers.stubs.get((String) m.get("store"));
    if (stub == null) {
      return;
    }
    if ("rev".equals(type)) {
      stub.onRevision(m);
    } else if ("gone".equals(type)) {
      stub.onGone(m);
    } else if ("moved".equals(type)) {
      stub.onMoved(m);
    } else {
      stub.onBrowser(type, m);
    }
  }

  /** A new hub for the key: held here, or in a cluster wherever its lease says (ADR 0037). */
  private SharedHub newShared(Class<? extends Store> type, Object key) {
    return peers == null ? newLocal(type, key, null) : newClustered(type, key);
  }

  /**
   * A hub held here, with its Retained State back if it saved some, and its store made on its lane; or, for a store
   * that moved here from a server that stopped, with what it had there.
   */
  private SharedHub newLocal(Class<? extends Store> type, Object key, SharedHub.Handed handed) {
    // No user's request: a shared store reads nobody's identity (ADR 0037).
    Tab hub = new Tab(this, new ReactiveHost(this), "shared:" + newSecret(9), newSecret(18), Exchange.empty(), "/");
    SharedHub entry = new SharedHub(this, type, key, handed != null ? handed.generation : newSecret(12), hub);
    hub.sharedFor = entry;
    hub.cluster = entry;
    hub.host.unread = () -> idleShared(entry);
    if (handed != null) {
      hub.snapshot.restore(handed.retained);
      hub.handed = new ConcurrentHashMap<>(handed.values);
      hub.host.hop(() -> hub.host.published().revision = handed.revision + 1);
    } else {
      String storageId = entry.storageId();
      try {
        Optional<String> stored = snapshots.storage.load(storageId);
        if (stored.isPresent()) {
          snapshots.storage.delete(storageId);
          Retained.Snapshot snapshot = Retained.decode(stored.get());
          if (snapshot.expiresAt > clock.millis()) {
            hub.snapshot.restore(new ConcurrentHashMap<>(snapshot.entries));
          }
        }
      } catch (RuntimeException e) {
        log(System.Logger.Level.WARNING, "a shared store's retained state could not be restored", e);
      }
    }
    // Its effects need no socket: they run for everyone.
    hub.goLive();
    try {
      makeStore(entry, type, key);
    } finally {
      hub.handed = null;
    }
    return entry;
  }

  /** Makes the store on its hub's lane, with its key there for its field initializers. */
  private void makeStore(SharedHub entry, Class<? extends Store> type, Object key) {
    Tab hub = entry.hub;
    Object previous = Store.MAKING_KEY.get();
    Store.MAKING_KEY.set(key);
    try {
      entry.store = hub.store(type, () -> {
        Object outer = Store.MAKING_KEY.get();
        Store.MAKING_KEY.set(key);
        try {
          return newStore(type);
        } finally {
          Store.MAKING_KEY.set(outer);
        }
      }, null);
    } finally {
      if (previous == null) {
        Store.MAKING_KEY.remove();
      } else {
        Store.MAKING_KEY.set(previous);
      }
    }
  }

  /** One holder let go; the last one gives it a grace window. */
  private void releaseShared(SharedHub entry) {
    synchronized (entry) {
      entry.holders--;
      entry.changes++;
    }
    idleShared(entry);
  }

  /**
   * Nothing may hold it any more: unless a holder or a reader comes within the grace window, it saves its Retained
   * State and ends.
   */
  private void idleShared(SharedHub entry) {
    long changes;
    synchronized (entry) {
      if (entry.holders > 0 || entry.ended || entry.retired) {
        return;
      }
      changes = entry.changes;
    }
    later(entry.hub, reconnectGraceMillis, () -> {
      synchronized (entry) {
        if (entry.changes != changes || entry.holders > 0) {
          return;
        }
      }
      if (entry.hub.host.published().size() == 0) {
        retireShared(entry, false);
      }
    });
  }

  /** Saves the Retained State of a shared store nothing holds or reads, on its hub's lane, and ends it. */
  private CompletableFuture<Void> retireShared(SharedHub entry, boolean closing) {
    CompletableFuture<Void> saved;
    synchronized (entry) {
      if (entry.ended || entry.retired || !closing && entry.holders > 0) {
        return entry.saved;
      }
      entry.retired = true;
      saved = entry.saved = new CompletableFuture<>();
    }
    Tab hub = entry.hub;
    hub.post(() -> {
      hub.snapshot.persisting();
      hub.snapshot.stored = true;
      // A stub's values are the holder's, which saves them (ADR 0037).
      CompletableFuture<Void> saving = entry.stub != null ? CompletableFuture.completedFuture(null)
        : snapshots.persistHub(hub, entry.storageId(), null, "a shared store");
      saving.whenComplete((v, e) -> {
        boolean end;
        synchronized (entry) {
          // Only the latest retirement ends it, as for a browser.
          end = closing || entry.retired && entry.saved == saved;
          if (end) {
            entry.ended = true;
            if (entry.stub == null && peers != null) {
              // Before it leaves the map: a lookup that comes now waits for its lease's release (Remote.acquire).
              peers.remote.ended(entry);
            }
            shared.remove(new SharedId(entry.type, entry.key), entry);
          }
        }
        if (end) {
          if (entry.stub != null) {
            entry.stub.close();
            peers.stubs.remove(entry.stub.store, entry.stub);
          }
          hub.post(() -> hub.dispose(null));
        }
        saved.complete(null);
      });
    });
    return saved;
  }

  /** What components reach with application() (ADR 0027). */
  final Application application = new Application(this);
  /** How long close() waits for tabs' snapshots; 0 when they are not saved on shutdown. */
  private final long shutdownSaveMillis;
  private final long checkpointMillis;
  private final Set<String> warnedOnce = ConcurrentHashMap.newKeySet();
  private volatile long lastStorageSweep;
  /** Where Vite builds are read from: the application's class loader. */
  final ClassLoader resourceLoader;
  final Modules modules;
  private final DevMode dev;
  /** Bumped when dev mode sees swapped classes; scopes behind it re-check their shape (Scope.swapped). */
  volatile long codeEpoch;
  /** Dev mode watches the class folders because a debugger may swap classes (HotSwap). */
  volatile boolean watchingClasses;
  private ClassWatch classWatch;

  private final ConcurrentHashMap<String, Tab> tabs = new ConcurrentHashMap<>();
  /** Browsers with a live tab on this node, by cookie (ADR 0030). */
  final ConcurrentHashMap<String, Browser> browsers = new ConcurrentHashMap<>();
  /** One-time tokens a page trades for its browser cookie, with their Set-Cookie value and expiry. */
  private final ConcurrentHashMap<String, Map.Entry<String, Long>> browserCookieOffers = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Connection, Tab> byConnection = new ConcurrentHashMap<>();
  private final ScheduledExecutorService sweeper;
  private final ExecutorService ownedExecutor;
  private final SecureRandom random = new SecureRandom();

  private J2Act(Builder b) {
    this.resolver = b.resolver;
    this.injector = b.injector;
    this.storeLookup = b.storeLookup;
    this.storeFactories = new java.util.HashMap<>(b.storeFactories);
    this.identity = b.identity;
    this.contextPath = b.contextPath;
    this.clock = b.clock;
    this.reconnectGraceMillis = b.reconnectGrace.toMillis();
    this.idleTimeoutMillis = b.idleTimeout.toMillis();
    this.streamDeadlineMillis = b.streamDeadline.toMillis();
    this.shellDeadlineMillis = b.shellDeadline.toMillis();
    this.pendingMillis = b.pendingTime.toMillis();
    this.pendingMinMillis = b.pendingMinTime.toMillis();
    this.downloadTtlMillis = b.downloadTtl.toMillis();
    this.configuredUploadDir = b.uploadDir;
    this.uploadIdleMillis = b.uploadIdleTimeout.toMillis();
    this.rateLimit = b.rateLimit;
    this.maxFrameSize = b.maxFrameSize;
    this.maxQueuedEvents = b.maxQueuedEvents;
    this.maxUnacknowledged = b.maxUnacknowledged;
    this.maxPendingClientCalls = b.maxPendingClientCalls;
    this.defaultPreload = b.defaultPreload;
    this.preloadHoldMillis = b.preloadHold.toMillis();
    this.json = b.json;
    this.storeOpaque = b.storeOpaque;
    this.cspNonce = b.cspNonce;
    Duration retention = b.retainedRetention != null ? b.retainedRetention
      : b.retainedStorage != null ? Duration.ofHours(8) : Duration.ofHours(2);
    this.snapshots = new Snapshots(this,
      b.retainedStorage != null ? b.retainedStorage : new MemoryRetainedStateStorage(b.maxRetainedSnapshots),
      retention.toMillis(), new java.util.HashMap<>(b.retainedCodecs));
    this.closedTabRetentionMillis = b.closedTabRetention.toMillis();
    this.autoPauseMillis = b.autoPause == null ? 0 : b.autoPause.toMillis();
    this.shutdownSaveMillis = b.shutdownSave == null ? 0 : b.shutdownSave.toMillis();
    this.checkpointMillis = b.checkpointInterval == null ? 0 : b.checkpointInterval.toMillis();
    ClassLoader loader = Thread.currentThread().getContextClassLoader();
    this.resourceLoader = loader != null ? loader : J2Act.class.getClassLoader();
    this.modules = new Modules(b.contextPath, resourceLoader);
    if (b.executor != null) {
      this.executor = b.executor;
      this.ownedExecutor = null;
    } else {
      this.ownedExecutor = Executors.newFixedThreadPool(32, daemon("j2act-worker"));
      this.executor = ownedExecutor;
    }
    this.work = new Work(this, executor, b.blockingWork > 0 ? b.blockingWork : Work.share(executor),
      b.blockingWorkPerTab);
    this.sweeper = Executors.newSingleThreadScheduledExecutor(daemon("j2act-sweeper"));
    long every = b.sweepInterval.toMillis();
    sweeper.scheduleWithFixedDelay(this::sweep, every, every, TimeUnit.MILLISECONDS);
    if (checkpointMillis > 0) {
      sweeper.scheduleWithFixedDelay(this::checkpoint, checkpointMillis, checkpointMillis, TimeUnit.MILLISECONDS);
    }
    this.peers = b.cluster == null ? null : new Peers(this, b.cluster);
    if (peers != null) {
      peers.start();
    }
    this.dev = DevMode.detect(resourceLoader);
    if (dev != null) {
      modules.viteDisk = dev.viteDir();
      dev.start();
      sweeper.scheduleWithFixedDelay(this::devRefresh, 300, 300, TimeUnit.MILLISECONDS);
      if (HotSwap.debugging() && dev.classRoot != null) {
        classWatch = new ClassWatch(dev.classRoot, dev.editorOutputs());
        watchingClasses = true;
        sweeper.scheduleWithFixedDelay(this::watchClasses, 300, 300, TimeUnit.MILLISECONDS);
      }
    }
  }

  /**
   * Dev mode's poll of the class folders while a debugger is attached. The debugger swaps the
   * classes; this re-renders every tab with them, soon after and once more a moment later,
   * since the class file can land before or after the debugger's swap.
   */
  private void watchClasses() {
    try {
      ClassWatch.Change change = classWatch.poll();
      if (change.waiting != null) {
        log(System.Logger.Level.INFO, "j2act dev: " + change.waiting + " is new and not deployed yet; the page"
          + " re-renders once it is (gradle explodedWar -t, or mvn exploded-hotswap:exploded)", null);
      }
      if (change.ready) {
        // Bumped now for a click that comes first, and before each re-render for a swap that lands late.
        codeEpoch++;
        sweeper.schedule(this::hotSwapped, 250, TimeUnit.MILLISECONDS);
        sweeper.schedule(this::hotSwapped, 1500, TimeUnit.MILLISECONDS);
      }
    } catch (RuntimeException e) {
      log(System.Logger.Level.WARNING, "j2act dev: watching the classes failed", e);
    }
  }

  /** The tab with this id, or null. */
  Tab tab(String sid) {
    return tabs.get(sid);
  }

  /** Re-renders every tab with the current code (HotSwap in dev mode). */
  void hotSwapped() {
    codeEpoch++;
    // Line numbers moved with the swap, and retained keys look calls up by line (ADR 0031).
    j2act.internal.names.RetainedNames.forget();
    for (Tab tab : tabs.values()) {
      tab.post(tab::hotSwapped);
    }
  }

  /** Dev mode's poll of the Vite manifest; pages re-import what moved (ADR 0024). */
  private void devRefresh() {
    try {
      Map<String, String> moved = modules.refresh();
      if (moved.isEmpty()) {
        return;
      }
      StringBuilder b = new StringBuilder("{\"type\":\"modules\",\"modules\":");
      Json.write(moved, b);
      String message = b.append('}').toString();
      for (Tab tab : tabs.values()) {
        tab.post(() -> tab.send(message));
      }
      log(System.Logger.Level.INFO, "j2act dev: new build, " + moved.size() + " changed file(s) re-imported", null);
    } catch (RuntimeException e) {
      log(System.Logger.Level.WARNING, "j2act dev: reading the new build failed", e);
    }
  }

  /** Whether a store holds objects of type as one value, as withStoreOpaque says. */
  boolean storeOpaque(Class<?> type) {
    return storeOpaqueSeen.computeIfAbsent(type, storeOpaque::test);
  }

  public static Builder builder(PageResolver resolver) {
    return new Builder(resolver);
  }

  // ---- HTTP

  /** Full-page load of an app URL (path plus optional query) with no request data. */
  public ServeResult serve(String url) {
    return serve(url, Exchange.empty());
  }

  /**
   * Full-page load: mounts a new tab for the app URL, following redirect() routes
   * and guards (a 303 when the URL changed), and awaits queries within the SSR budget
   * (ADR 0016). notFound()/redirect() raised while rendering become a 404 or a 303.
   */
  public ServeResult serve(String url, Exchange exchange) {
    Tab tab = newTab(browserCookie(exchange), exchange, url);
    tab.snapshot.restore(snapshots.restore(exchange));
    tabs.put(tab.id, tab);
    checkBrowserCookie(tab);
    try {
      Tab.Resolution resolution = await(tab.call(() -> tab.resolve(url)));
      if (!resolution.url.equals(url)) {
        discard(tab, false);
        return redirect(tab, contextPath + resolution.url);
      }
      if (resolution.match == null && resolver.fallback() == null) {
        // No route and no fallback page: a static 404, no tab for a stray URL to hold.
        discard(tab, false);
        // It still carries a cookie the page load queued, such as one clearing a stale browser cookie.
        String cookie = tab.pendingBrowserCookie;
        tab.pendingBrowserCookie = null;
        return new ServeResult(404, "<!DOCTYPE html><html><head><title>Not found</title></head>"
          + "<body><h1>Not found</h1></body></html>", null,
          cookie == null ? java.util.Collections.emptyList() : java.util.Collections.singletonList(cookie));
      }
      int status = resolution.status;
      long shellDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shellDeadlineMillis);
      // Render and the in-flight check run in one lane task, so a commit can never land
      // between them and leave us shipping HTML rendered before it (ADR 0016).
      SsrPass pass = await(tab.call(() -> {
        if (resolution.match == null) {
          tab.showNotFound();
        } else {
          tab.applyRoute(resolution);
        }
        return SsrPass.of(tab);
      }));
      while (true) {
        RouteException route = tab.pendingRoute;
        if (route != null) {
          if (!route.isNotFound()) {
            discard(tab, false);
            return redirect(tab, contextPath + route.redirect);
          }
          status = 404;
          pass = await(tab.call(() -> {
            tab.pendingRoute = null;
            tab.showNotFound();
            return SsrPass.of(tab);
          }));
          continue;
        }
        if (pass.waitingOnRead) {
          long left = TimeUnit.NANOSECONDS.toMillis(shellDeadline - System.nanoTime());
          if (left <= 0) {
            log(System.Logger.Level.ERROR, "a load outside any loading(...) took over " + shellDeadlineMillis
              + " ms, so " + url + " gives up", null);
            discard(tab, false);
            return new ServeResult(504, "<!DOCTYPE html><html><head><title>Timed out</title></head>"
              + "<body><h1>This page took too long</h1></body></html>");
          }
          tab.awaitSettleAfter(pass.settleCount, left);
          if (tab.disposed) {
            throw new IllegalStateException("the tab ended while its page waited for a load");
          }
          pass = await(tab.call(() -> SsrPass.of(tab)));
          continue;
        }
        break;
      }
      String shell = pass.html;
      PageStream stream = await(tab.call(() -> tab.openStream(shell)));
      String html = stream == null ? shell : shell.substring(0, shell.length() - "</body></html>".length());
      String cookie = tab.pendingBrowserCookie;
      if (cookie != null) {
        // The page used browser state while rendering: its response sets the cookie (ADR 0030).
        tab.pendingBrowserCookie = null;
        return new ServeResult(status, html, null, java.util.Collections.singletonList(cookie)).withStream(stream);
      }
      return new ServeResult(status, html).withStream(stream);
    } catch (Exception e) {
      log(System.Logger.Level.ERROR, "render failed for " + url, e);
      discard(tab, false);
      return new ServeResult(500, "<!DOCTYPE html><html><head><title>Error</title></head>"
        + "<body><h1>Render failed</h1></body></html>");
    }
  }

  /**
   * Claims a download token for a GET to DOWNLOAD_PATH + token. Returns null (answer 404)
   * when the token is unknown, already used or expired, its tab is gone, or the
   * request's identity is not the tab's. The adapter sets the headers from the result
   * and calls writeTo with the response stream, on the request thread (ADR 0012).
   */
  public DownloadStream claimDownload(String token, Exchange exchange) {
    DownloadStream download = token == null ? null : downloads.remove(token);
    if (download == null || download.tab.disposed) {
      return null;
    }
    if (hasIdentity() && !resolveIdentity(exchange).equals(download.tab.currentAuth())) {
      download.fail(new SecurityException("download fetched with a different identity"));
      return null;
    }
    return download;
  }

  /**
   * Accepts one upload chunk, POSTed to UPLOAD_PATH + token with the byte offset it starts
   * at. The request must carry the tab's CSRF token in X-J2-Token and, when it has an
   * Origin, come from the page's own host (ADR 0008). The adapter writes the result's
   * status and JSON; the client resumes from the offset in it.
   */
  public ChunkResult acceptChunk(String token, long offset, InputStream body, Exchange exchange) {
    UploadSink sink = token == null ? null : uploads.get(token);
    if (sink == null || sink.tab.disposed) {
      return ChunkResult.error(404, "unknown upload");
    }
    String csrf = exchange.header("X-J2-Token").orElse("");
    if (!MessageDigest.isEqual(csrf.getBytes(StandardCharsets.UTF_8), sink.tab.token.getBytes(StandardCharsets.UTF_8))
      || !sameOrigin(exchange)) {
      return ChunkResult.error(403, "forbidden");
    }
    if (offset == 0 && hasIdentity() && !resolveIdentity(exchange).equals(sink.tab.currentAuth())) {
      sink.fail(new SecurityException("upload sent with a different identity"));
      return ChunkResult.error(403, "forbidden");
    }
    if (!sink.tab.limits.admit(true)) {
      stats.rateLimited.incrementAndGet();
      return ChunkResult.error(429, "slow down");
    }
    return sink.accept(offset, body);
  }

  /** An Origin header, when present, must name the Host the request went to. */
  private static boolean sameOrigin(Exchange exchange) {
    String origin = exchange.header("Origin").orElse(null);
    String host = exchange.header("Host").orElse(null);
    if (origin == null || host == null) {
      return true;
    }
    try {
      URI uri = new URI(origin);
      String authority = uri.getPort() < 0 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
      return host.equalsIgnoreCase(authority);
    } catch (URISyntaxException e) {
      return false;
    }
  }

  /**
   * A client module file for a GET to MODULE_PATH + path, or null (answer 404): a plain
   * module or a Vite build's manifest-listed chunks, stylesheets, assets and source maps.
   * Only registered entries and build outputs are served. The URL carries a content hash,
   * so the adapter may cache it forever (ADR 0022).
   */
  public Asset module(String path) {
    return modules.file(path);
  }

  /** The framework's upload directory: temp parts and uploads stored without a target. */
  Path uploadDir() throws IOException {
    Path dir = uploadDir;
    if (dir == null) {
      synchronized (this) {
        dir = uploadDir;
        if (dir == null) {
          dir = configuredUploadDir != null ? Files.createDirectories(configuredUploadDir)
            : Files.createTempDirectory("j2act-uploads-");
          uploadDir = dir;
        }
      }
    }
    return dir;
  }

  void discardUploads(Tab tab) {
    for (UploadSink sink : uploads.values()) {
      if (sink.tab == tab) {
        sink.discard();
      }
    }
  }

  /** Whether a page-load request should be served by j2act at all: some route or redirect matches. */
  public boolean handles(String path) {
    return resolver.resolve(path) != null;
  }

  // ---- socket

  public void onMessage(Connection connection, String text) {
    if (peers != null && peers.onMessage(connection, text)) {
      return;
    }
    if (text.length() > maxFrameSize) {
      log(System.Logger.Level.WARNING, "socket frame of " + text.length() + " chars over the limit; closing", null);
      onClose(connection);
      connection.close();
      return;
    }
    Map<String, String> message;
    try {
      message = Json.parseFlat(text);
    } catch (IllegalArgumentException e) {
      connection.close();
      return;
    }
    String type = message.getOrDefault("type", "");
    if ("hello".equals(type)) {
      hello(connection, message.get("tab"), message.get("token"), number(message.get("seen")));
      return;
    }
    Tab tab = byConnection.get(connection);
    if (tab == null) {
      connection.send(Json.object("type", "expired"));
      connection.close();
      return;
    }
    if ("seen".equals(type)) {
      long upTo = number(message.get("n"));
      if (upTo != Long.MAX_VALUE) {
        tab.post(() -> tab.acknowledged(upTo));
      }
      return;
    }
    if ("resync".equals(type)) {
      if (admit(tab, connection)) {
        tab.post(tab::resync);
      }
      return;
    }
    boolean client = "callback".equals(type) || "callResult".equals(type) || "clientError".equals(type)
      || "liveGone".equals(type);
    if (("event".equals(type) || "navigate".equals(type) || client) && !admit(tab, connection)) {
      if ("event".equals(type)) {
        // The client's pending UI reverts; the event is gone (ADR 0013).
        connection.send(Json.object("type", "ack", "id", message.get("id"), "ok", false));
      }
      return;
    }
    if ("event".equals(type)) {
      String ack = message.get("id");
      tab.post(() -> tab.event(message, ack));
    } else if ("callback".equals(type)) {
      // A client callback into Java: same identity re-check and stale-id rejection as events.
      tab.post(() -> tab.dispatch(message));
    } else if ("callResult".equals(type)) {
      tab.post(() -> tab.clients.onResult(message));
    } else if ("clientError".equals(type)) {
      tab.post(() -> tab.clients.onError(message));
    } else if ("visibility".equals(type)) {
      boolean hidden = "true".equals(message.get("hidden"));
      tab.post(() -> tab.setHidden(hidden));
    } else if ("liveGone".equals(type)) {
      tab.post(() -> tab.clients.onLiveGone(message.get("anchor")));
    } else if ("preload".equals(type)) {
      String target = appUrl(message.get("url"));
      if (target != null && admit(tab, connection)) {
        tab.post(() -> tab.preload(target));
      }
    } else if ("navigate".equals(type)) {
      String target = appUrl(message.get("url"));
      if (target != null) {
        String mode = "pop".equals(message.get("mode")) ? "pop" : "push";
        tab.post(() -> tab.onNavigate(target, mode));
      }
    } else if ("pause".equals(type)) {
      // j2act.pause() (ADR 0026). An automatic pause gives way while something is in flight, and the client tries again later.
      boolean automatic = "true".equals(message.get("automatic"));
      tab.post(() -> {
        if (tabs.get(tab.id) != tab) {
          return; // already evicted or paused: its farewell is on the way
        }
        if (automatic && (tab.clients.busy() || transferring(tab))) {
          tab.send(Json.object("type", "pauseRefused"));
        } else {
          retire(tab, "paused");
        }
      });
    } else if ("bye".equals(type)) {
      byConnection.remove(connection);
      // Out of tabs before the last save or delete is queued, or a checkpoint could save it again after that.
      closing(tab);
      tabs.remove(tab.id);
      tab.postBound(() -> {
        if (closedTabRetentionMillis > 0) {
          // A closed tab may be reopened, or its page come back with Back: keep its snapshot a while (ADR 0030).
          tab.snapshot.persisting();
          snapshots.persist(tab, closedTabRetentionMillis);
        } else {
          // The page is gone for good, so its checkpoint can never be restored (ADR 0026).
          snapshots.forget(tab);
        }
      });
      discard(tab, false);
    } else if ("browserCookieRetry".equals(type)) {
      // The page's claim of its new browser cookie failed: offer it again, with a fresh token (ADR 0030).
      if (admit(tab, connection)) {
        tab.post(() -> {
          if (tab.mintedBrowserCookie != null) {
            tab.pendingBrowserCookie = tab.mintedBrowserCookie;
            offerBrowserCookie(tab);
          }
        });
      }
    } else if ("forget".equals(type)) {
      // A reload of a page whose closed tab kept a snapshot: a reload starts empty (ADR 0030).
      String old = message.get("token");
      if (old != null && !old.isEmpty() && !old.equals(tab.token)) {
        snapshots.forgetToken(old);
      }
    }
  }

  /** Rate limit and queue bound for one socket message; sustained overflow closes the socket. */
  private boolean admit(Tab tab, Connection connection) {
    if (tab.limits.admit(false) && tab.lane.backlog() < maxQueuedEvents) {
      return true;
    }
    stats.rateLimited.incrementAndGet();
    if (tab.limits.overflowed()) {
      log(System.Logger.Level.WARNING, "tab " + tab.id + " kept exceeding its rate limit; closing its socket", null);
      onClose(connection);
      connection.close();
    }
    return false;
  }

  /** Largest socket message accepted, in chars; adapters raise their container's buffer to match. */
  public int maxFrameSize() {
    return maxFrameSize;
  }

  public void onClose(Connection connection) {
    if (peers != null) {
      peers.onClose(connection);
    }
    Tab tab = byConnection.remove(connection);
    if (tab != null) {
      tab.post(() -> tab.detach(connection));
    }
  }

  /** A message number from the client; one that says nothing has nothing owed to it. */
  private static long number(String text) {
    if (text == null) {
      return Long.MAX_VALUE;
    }
    try {
      return Long.parseLong(text);
    } catch (NumberFormatException e) {
      return Long.MAX_VALUE;
    }
  }

  private void hello(Connection connection, String sid, String token, long seen) {
    Tab tab = sid == null ? null : tabs.get(sid);
    if (tab == null || tab.disposed || token == null
      || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), tab.token.getBytes(StandardCharsets.UTF_8))) {
      connection.send(Json.object("type", "expired"));
      connection.close();
      return;
    }
    byConnection.put(connection, tab);
    tab.post(() -> {
      tab.attach(connection, seen);
      offerBrowserCookie(tab);
    });
  }

  // ---- lifecycle

  void sweep() {
    long now = clock.millis();
    if (now - lastStorageSweep >= 60_000) {
      lastStorageSweep = now;
      executor.execute(() -> {
        try {
          snapshots.storage.sweep(Instant.ofEpochMilli(now));
        } catch (RuntimeException e) {
          log(System.Logger.Level.WARNING, "sweeping retained state storage failed", e);
        }
      });
    }
    for (UploadSink sink : uploads.values()) {
      if (now - sink.lastChunkAt > uploadIdleMillis) {
        sink.fail(new IllegalStateException("upload stalled: no bytes for " + uploadIdleMillis + " ms"));
      }
    }
    browserCookieOffers.values().removeIf(offer -> offer.getValue() < now);
    for (Tab tab : tabs.values()) {
      if (tab.disposed) {
        tabs.remove(tab.id);
        continue;
      }
      boolean idle = now - tab.lastActivity > idleTimeoutMillis;
      boolean gone = tab.connection == null && now - tab.disconnectedAt > reconnectGraceMillis;
      if (idle || gone) {
        discard(tab, true);
      }
    }
  }

  private void discard(Tab tab, boolean expired) {
    if (expired) {
      retire(tab, "expired");
      return;
    }
    closing(tab);
    tabs.remove(tab.id);
    byConnection.values().removeIf(s -> s == tab);
    tab.postBound(() -> tab.dispose(null));
  }

  /**
   * Evicts or pauses a tab: its snapshot is saved before the client hears the farewell
   * ("expired" or "paused"), so the remount that follows finds it (ADR 0026).
   */
  private CompletableFuture<Void> retire(Tab tab, String farewell) {
    closing(tab);
    tabs.remove(tab.id);
    CompletableFuture<Void> done = new CompletableFuture<>();
    // The socket stays mapped until the farewell, so a message sent meanwhile cannot bring an "expired" before the save ends.
    java.util.function.Consumer<Boolean> end = saved -> {
      byConnection.values().removeIf(s -> s == tab);
      // "paused" says whether there was anything to save, so j2act.resume() can tell a page that got nothing back.
      tab.dispose(farewell.isEmpty() ? "" : "paused".equals(farewell)
        ? Json.object("type", farewell, "saved", saved) : Json.object("type", farewell));
      done.complete(null);
    };
    tab.postBound(() -> {
      if (tab.disposed) {
        end.accept(false);
        return;
      }
      tab.snapshot.persisting();
      snapshots.persist(tab).thenAccept(saved -> tab.postBound(() -> end.accept(saved)));
    });
    return done;
  }

  /**
   * Saves the snapshot of every tab with a changed retained value, without discarding it
   * (ADR 0026), so a crash loses at most one interval.
   */
  private void checkpoint() {
    for (SharedHub entry : shared.values()) {
      Tab hub = entry.hub;
      hub.post(() -> {
        if (hub.disposed) {
          return;
        }
        hub.snapshot.persisting();
        if (hub.snapshot.dirty) {
          snapshots.persistHub(hub, entry.storageId(), null, "a shared store");
        }
      });
    }
    for (Browser browser : browsers.values()) {
      Tab hub = browser.hub;
      hub.post(() -> {
        if (hub.disposed) {
          return;
        }
        hub.snapshot.persisting();
        if (hub.snapshot.dirty) {
          snapshots.persistBrowser(browser);
        }
      });
    }
    for (Tab tab : tabs.values()) {
      tab.post(() -> {
        if (tabs.get(tab.id) != tab) {
          return; // being evicted or paused, which saves it anyway
        }
        tab.snapshot.persisting();
        if (tab.snapshot.dirty) {
          snapshots.persist(tab);
        }
      });
    }
  }

  /** An upload or download of this tab that would break if it were paused now. */
  boolean transferring(Tab tab) {
    return uploads.values().stream().anyMatch(sink -> sink.tab == tab)
      || downloads.values().stream().anyMatch(download -> download.tab == tab);
  }

  /** Logs a warning the first time this key comes up. */
  void warnOnce(String key, String message) {
    if (warnedOnce.add(key)) {
      log(System.Logger.Level.WARNING, message, null);
    }
  }

  public int tabCount() {
    return tabs.size();
  }

  public Stats stats() {
    return stats;
  }

  /**
   * Asks every connected page to pause (ADR 0026), as .NET's Circuit.RequestCircuitPauseAsync
   * asks one: each runs its j2act.onPausing handlers, then pauses. Returns how many were asked.
   * Components reach it as application().requestPause().
   */
  public int requestPause() {
    int asked = 0;
    for (Tab tab : tabs.values()) {
      if (tab.connection != null) {
        tab.post(tab::askToPause);
        asked++;
      }
    }
    return asked;
  }

  /**
   * Leaves the cluster (ADR 0037): the shared stores this server holds move to the other servers with their values,
   * and it stops talking to them. close() does this first; a container calls it earlier, while this server's web
   * server still answers, since the other servers may reach this one over its socket. Nothing without a cluster.
   */
  public void leaveCluster() {
    if (peers == null || peers.closed()) {
      return;
    }
    peers.remote.handOff(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
      Math.min(shutdownSaveMillis > 0 ? shutdownSaveMillis : 5000, peers.cluster.callTimeout().toMillis())));
    peers.close();
  }

  /**
   * Discards every tab. With withSaveOnShutdown, their Retained State is saved first,
   * waiting up to its timeout, and their sockets close without a word: the pages reconnect
   * to the next server, hear "expired" and remount with their snapshots (ADR 0026).
   */
  @Override public void close() {
    // With a cluster, a browser held here for another server's tabs only is in no map of this one's but the cluster's.
    java.util.Set<Browser> everyBrowser = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    if (peers != null) {
      everyBrowser.addAll(peers.remote.browsersHeld());
    }
    leaveCluster();
    sweeper.shutdownNow();
    if (dev != null) {
      dev.close();
    }
    // One budget for every wait below: the shutdown save's timeout, or 5 s without one.
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shutdownSaveMillis > 0 ? shutdownSaveMillis : 5000);
    // Every tab's end, taken before retiring any: a save that times out leaves its tab out of tabs.
    java.util.List<CompletableFuture<Void>> ended = new java.util.ArrayList<>();
    for (Tab tab : tabs.values()) {
      ended.add(tab.ended);
    }
    for (Tab tab : closingTabs.values()) {
      ended.add(tab.ended);
    }
    if (shutdownSaveMillis > 0) {
      java.util.List<CompletableFuture<Void>> saves = new java.util.ArrayList<>();
      for (Tab tab : tabs.values()) {
        saves.add(retire(tab, ""));
      }
      try {
        CompletableFuture.allOf(saves.toArray(new CompletableFuture<?>[0]))
          .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      } catch (TimeoutException e) {
        log(System.Logger.Level.WARNING, saves.stream().filter(f -> !f.isDone()).count()
          + " tabs were not saved within the shutdown timeout; their Retained State is lost", null);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (ExecutionException e) {
        log(System.Logger.Level.WARNING, "saving tabs on shutdown failed", e);
      }
      // Tabs end first, so their effects' cleanups and @PreDestroy can still use browser stores.
      awaitEnded(ended, deadline);
      java.util.List<CompletableFuture<Void>> browserSaves = new java.util.ArrayList<>();
      everyBrowser.addAll(browsers.values());
      for (Browser browser : everyBrowser) {
        browserSaves.add(retireBrowser(browser, true));
      }
      for (SharedHub entry : shared.values()) {
        browserSaves.add(retireShared(entry, true));
      }
      try {
        CompletableFuture.allOf(browserSaves.toArray(new CompletableFuture<?>[0]))
          .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      } catch (TimeoutException | ExecutionException e) {
        log(System.Logger.Level.WARNING, "saving browsers on shutdown failed; their Retained State is lost", e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    for (Tab tab : tabs.values()) {
      ended.add(tab.ended);
      discard(tab, false);
    }
    // Tabs end first, so their effects' cleanups and @PreDestroy can still use browser stores.
    awaitEnded(ended, deadline);
    // Saved above if asked; either way their effects' cleanups and @PreDestroy run now.
    everyBrowser.addAll(browsers.values());
    for (Browser browser : everyBrowser) {
      synchronized (browser) {
        browser.ended = true;
      }
      browser.hub.post(() -> browser.hub.dispose(null));
    }
    browsers.clear();
    for (SharedHub entry : shared.values()) {
      synchronized (entry) {
        entry.ended = true;
      }
      entry.hub.post(() -> entry.hub.dispose(null));
    }
    shared.clear();
    if (ownedExecutor != null) {
      ownedExecutor.shutdown();
    }
  }

  // ---- internals

  /** Waits, until close()'s deadline, for these tabs to end before their browsers do. */
  private void awaitEnded(java.util.List<CompletableFuture<Void>> ended, long deadline) {
    try {
      CompletableFuture.allOf(ended.toArray(new CompletableFuture<?>[0]))
        .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (TimeoutException | ExecutionException e) {
      log(System.Logger.Level.WARNING, "tabs did not end within close()'s time; ending their browsers anyway", null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** A client-sent URL made app-relative; null if it is not a path inside this app. */
  String appUrl(String url) {
    if (url == null || !url.startsWith("/") || url.startsWith("//")) {
      return null;
    }
    if (!contextPath.isEmpty()) {
      if (!url.equals(contextPath) && !url.startsWith(contextPath + "/") && !url.startsWith(contextPath + "?")) {
        return null;
      }
      url = url.substring(contextPath.length());
    }
    return url.isEmpty() || url.startsWith("?") ? "/" + url : url;
  }

  boolean hasIdentity() {
    return identity != null;
  }

  AuthCtx resolveIdentity(Exchange exchange) {
    if (identity == null) {
      return AuthCtx.anonymous();
    }
    AuthCtx auth = identity.apply(exchange);
    return auth == null ? AuthCtx.anonymous() : auth;
  }

  /** Runs a lane task for the tab after a delay, on the sweeper thread's clock. */
  void later(Tab tab, long millis, Runnable task) {
    try {
      sweeper.schedule(() -> tab.post(task), millis, TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException e) {
      // closing: nothing runs later any more
    }
  }

  /** Runs task on the sweeper thread after a delay. */
  void afterMillis(long millis, Runnable task) {
    try {
      sweeper.schedule(task, millis, TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException e) {
      // closing: nothing runs later any more
    }
  }

  void later(ReactiveHost host, long millis, Runnable task) {
    try {
      sweeper.schedule(() -> host.job(task), millis, TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.RejectedExecutionException e) {
      // closing: nothing runs later any more
    }
  }

  /** A tab with a graph of its own (ADR 0037): what it shares with other tabs, it reads from their graphs. */
  private Tab newTab(String cookie, Exchange exchange, String url) {
    return new Tab(this, new ReactiveHost(this), newSecret(18), newSecret(18), exchange, url);
  }

  /** Lane-only. A tab ended: the values of other graphs it read stop coming. */
  void leaveHost(Tab tab) {
    ReactiveHost host = tab.host;
    host.tabs.remove(tab);
    host.mirrors.releaseAll();
  }

  String newSecret(int bytes) {
    byte[] b = new byte[bytes];
    random.nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  /** Running from a project on this machine (ADR 0024): checks that cost something are on. */
  boolean devMode() {
    return dev != null;
  }

  void log(System.Logger.Level level, String message, Throwable error) {
    if (error == null) {
      LOG.log(level, message);
    } else {
      LOG.log(level, message, error);
    }
  }

  private static <T> T await(CompletableFuture<T> future) throws Exception {
    try {
      return future.get();
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      throw cause instanceof Exception ? (Exception) cause : new RuntimeException(cause);
    }
  }

  private static ThreadFactory daemon(String name) {
    AtomicInteger n = new AtomicInteger();
    return r -> {
      Thread t = new Thread(r, name + "-" + n.incrementAndGet());
      t.setDaemon(true);
      return t;
    };
  }

  /** One full render, or a read outside any loading(...) it stopped on, which the page waits for. */
  private static final class SsrPass {
    final String html;
    final long settleCount;
    /** The render stopped on a read outside any loading(...): the page waits for it, with no budget (ADR 0031). */
    final boolean waitingOnRead;

    private SsrPass(String html, long settleCount, boolean waitingOnRead) {
      this.html = html;
      this.settleCount = settleCount;
      this.waitingOnRead = waitingOnRead;
    }

    static SsrPass of(Tab tab) {
      String html = tab.renderFull();
      return new SsrPass(html, tab.settleCount(), html == null && tab.waitingOnRead());
    }
  }

  /** Counters for tests and diagnostics. */
  public static final class Stats {
    public final AtomicLong committedRuns = new AtomicLong();
    public final AtomicLong supersededRuns = new AtomicLong();
    public final AtomicLong patches = new AtomicLong();
    public final AtomicLong rejectedEvents = new AtomicLong();
    /** Events that waited for their page to catch up with another graph first (ADR 0037). */
    public final AtomicLong heldEvents = new AtomicLong();
    public final AtomicLong failedTasks = new AtomicLong();
    public final AtomicLong rateLimited = new AtomicLong();
  }

  public static final class Builder {
    private final PageResolver resolver;
    private Executor executor;
    private MembersInjector injector = MembersInjector.NONE;
    private Function<Class<?>, Object> storeLookup;
    private final Map<Class<?>, java.util.function.Supplier<?>> storeFactories = new java.util.HashMap<>();
    private Function<Exchange, AuthCtx> identity;
    private String contextPath = "";
    private Clock clock = Clock.systemUTC();
    private Duration reconnectGrace = Duration.ofMinutes(3);
    private Duration streamDeadline = Duration.ofSeconds(10);
    private Duration shellDeadline = Duration.ofSeconds(60);
    private Duration idleTimeout = Duration.ofHours(12);
    private Duration sweepInterval = Duration.ofSeconds(10);
    private Duration pendingTime = Duration.ofSeconds(1);
    private Duration pendingMinTime = Duration.ofMillis(500);
    private Duration downloadTtl = Duration.ofSeconds(60);
    private Path uploadDir;
    private Duration uploadIdleTimeout = Duration.ofMinutes(2);
    private Function<AuthCtx, RateLimit> rateLimit = auth -> RateLimit.perSecond(30).withBurst(60);
    private int maxFrameSize = 256 * 1024;
    private int maxQueuedEvents = 100;
    private long maxUnacknowledged = 1024 * 1024;
    private int maxPendingClientCalls = 256;
    private Preload defaultPreload = Preload.NONE;
    private Duration preloadHold = Duration.ofSeconds(10);
    private JsonBinding json = JsonBinding.basic();
    private java.util.function.Predicate<Class<?>> storeOpaque = type -> false;
    private Function<Exchange, String> cspNonce;
    private RetainedStateStorage retainedStorage;
    private Duration retainedRetention;
    private Duration closedTabRetention = Duration.ofMinutes(15);
    private int maxRetainedSnapshots = 1000;
    private Duration autoPause;
    private Duration shutdownSave;
    private Duration checkpointInterval;
    private final Map<Class<?>, RetainedCodec<?>> retainedCodecs = new java.util.HashMap<>();

    private Builder(PageResolver resolver) {
      this.resolver = resolver;
    }

    /** Pool for lanes and query runs; defaults to an owned pool of 32 daemon threads (ADR 0017). */
    public Builder withExecutor(Executor executor) {
      this.executor = executor;
      return this;
    }

    private j2act.cluster.Cluster cluster;

    /**
     * Shares @SharedScoped stores with the other servers of a cluster (ADR 0037): each store lives on one of them, and
     * the others' pages read and write it through that one.
     */
    public Builder withCluster(j2act.cluster.Cluster cluster) {
      this.cluster = cluster;
      return this;
    }

    private int blockingWork;
    private int blockingWorkPerTab = 4;

    /**
     * How much of the executor blocking work may use at once: async(...) bodies, action bodies and transfers, so that
     * the rest is always there for rendering (ADR 0037). By default three quarters of a pool j2act can see the size
     * of, and 8 threads otherwise; j2act-spring sets it from Spring's task executor, and on Jakarta EE the context
     * parameter j2act.blockingWork does. Integer.MAX_VALUE for an executor of virtual threads.
     */
    public Builder withBlockingWork(int maxAtOnce) {
      this.blockingWork = maxAtOnce;
      return this;
    }

    /** How much blocking work of one tab or store runs at once, its turn among the others (ADR 0037); 4 by default. */
    public Builder withBlockingWorkPerTab(int maxAtOnce) {
      this.blockingWorkPerTab = maxAtOnce;
      return this;
    }

    public Builder withMembersInjector(MembersInjector injector) {
      this.injector = injector;
      return this;
    }

    /**
     * The host container's lookup by type, such as Spring's getBean or CDI's select (ADR 0030):
     * tab(Type.class) then returns the container's store instead of making one. j2act-spring
     * and j2act-jakarta set it.
     */
    public Builder withStoreLookup(Function<Class<?>, Object> lookup) {
      this.storeLookup = java.util.Objects.requireNonNull(lookup, "lookup");
      return this;
    }

    /**
     * How tab(type) makes this store without a container, instead of calling its no-argument
     * constructor (ADR 0030), e.g. withStore(Playback.class, () -> new Playback(repository)).
     */
    public <S extends Store> Builder withStore(Class<S> type, java.util.function.Supplier<? extends S> factory) {
      storeFactories.put(java.util.Objects.requireNonNull(type, "type"), java.util.Objects.requireNonNull(factory, "factory"));
      return this;
    }

    /**
     * The host's identity seam: turn the page-load request into an AuthCtx. Called lazily,
     * only when a guard or render reads auth, and again before each event (ADR 0004, 0008).
     */
    public Builder withIdentity(Function<Exchange, AuthCtx> identity) {
      this.identity = identity;
      return this;
    }

    /**
     * The page-load request's CSP nonce, e.g. exchange -> exchange.attribute("cspNonce").orElse(null),
     * for a filter that stores one. The runtime.js script tag carries it, so a nonce-based
     * policy ('strict-dynamic' included) lets it run. The host must also allow its own
     * script tags through its policy.
     */
    public Builder withCspNonce(Function<Exchange, String> nonce) {
      this.cspNonce = nonce;
      return this;
    }

    public Builder withContextPath(String contextPath) {
      this.contextPath = contextPath == null ? "" : contextPath;
      return this;
    }

    public Builder withClock(Clock clock) {
      this.clock = clock;
      return this;
    }

    public Builder withReconnectGrace(Duration grace) {
      this.reconnectGrace = grace;
      return this;
    }

    public Builder withIdleTimeout(Duration idleTimeout) {
      if (idleTimeout.compareTo(Duration.ofHours(24)) > 0) {
        throw new IllegalArgumentException("idle timeout is capped at 24h (ADR 0010)");
      }
      this.idleTimeout = idleTimeout;
      return this;
    }

    /**
     * How long a served page's response stays open for its loading(...) boundaries (ADR 0031), 10
     * seconds by default. Its script runs when the response ends, so one load that hangs would keep
     * the page from becoming interactive. This does not decide what waits or what shows a fallback,
     * and it discards nothing: past it the response closes with the fallbacks in place, the socket
     * connects, and each boundary arrives over it when its data lands.
     */
    public Builder withStreamDeadline(Duration deadline) {
      this.streamDeadline = deadline;
      return this;
    }

    /**
     * How long a served page waits for a read outside any loading(...) before it answers 504, 60 seconds by
     * default (ADR 0031). Nothing can be sent until such a read lands, and a request thread waits meanwhile.
     */
    public Builder withShellDeadline(Duration deadline) {
      this.shellDeadline = deadline;
      return this;
    }

    /**
     * How long a soft navigation keeps the old page while the new one's queries load,
     * and how long loading() then stays up at least, so it never flashes (ADR 0011).
     */
    public Builder withPendingTimes(Duration pending, Duration minimum) {
      this.pendingTime = pending;
      this.pendingMinTime = minimum;
      return this;
    }

    /** How long a download token waits for the browser's fetch before the run fails. */
    public Builder withDownloadTtl(Duration ttl) {
      this.downloadTtl = ttl;
      return this;
    }

    /** Where upload parts, and uploads stored without a target, live; defaults to a new temp directory. */
    public Builder withUploadDir(Path dir) {
      this.uploadDir = dir;
      return this;
    }

    /** How long an upload may go without a chunk before it fails and its part is deleted. */
    public Builder withUploadIdleTimeout(Duration timeout) {
      this.uploadIdleTimeout = timeout;
      return this;
    }

    /**
     * Socket abuse limits per tab, chosen from its identity (ADR 0013). Applies to
     * events, navigations and upload chunks, each with its own bucket. Default 30 per
     * second with a burst of 60. Business limits (logins, API quotas) stay yours.
     */
    public Builder withRateLimit(Function<AuthCtx, RateLimit> rateLimit) {
      this.rateLimit = rateLimit;
      return this;
    }

    /** Largest socket message, in chars; bigger ones close the socket. Default 256 KiB. */
    public Builder withMaxFrameSize(int chars) {
      this.maxFrameSize = chars;
      return this;
    }

    /** Events a tab may have waiting on its lane before new ones are dropped. Default 100. */
    public Builder withMaxQueuedEvents(int events) {
      this.maxQueuedEvents = events;
      return this;
    }

    /**
     * How much a tab keeps for a client that has not acknowledged it, in characters, before it stops
     * producing patches and lets what changes stay dirty (ADR 0032). Default 1 MiB.
     */
    public Builder withMaxUnacknowledged(long chars) {
      this.maxUnacknowledged = chars;
      return this;
    }

    /** Client action and window() calls a tab may have unsettled; past it a call fails at once (ADR 0032). Default 256. */
    public Builder withMaxPendingClientCalls(int calls) {
      this.maxPendingClientCalls = calls;
      return this;
    }

    /** Preload for links without their own withPreload (ADR 0011). Default NONE: hover then costs no DB work. */
    public Builder withDefaultPreload(Preload preload) {
      this.defaultPreload = preload;
      return this;
    }

    /** How long a preloaded page waits for its click before it is dropped. Default 10 seconds. */
    public Builder withPreloadHold(Duration hold) {
      this.preloadHold = hold;
      return this;
    }

    /**
     * The host's JSON library for client module values (ADR 0022). The Spring adapter sets
     * the application's Jackson mapper and the Jakarta adapter JSON-B; the default handles
     * plain JSON values only.
     */
    public Builder withJson(JsonBinding json) {
      this.json = java.util.Objects.requireNonNull(json);
      return this;
    }

    /**
     * Classes a store holds as one value (ADR 0035): never copied, never looked into, compared by identity, and
     * replaced by assigning another. A store copies any class with a constructor taking nothing as data, so a
     * class of that shape that is not data, such as a cache or a client an object holds, is named here. Their
     * subclasses are included. Called again, it adds to the classes named before.
     */
    public Builder withStoreOpaque(Class<?>... types) {
      Class<?>[] named = types.clone();
      return withStoreOpaque(type -> {
        for (Class<?> t : named) {
          if (t.isAssignableFrom(type)) {
            return true;
          }
        }
        return false;
      });
    }

    /** Classes a store holds as one value, by a test asked once per class; adds to those named before. */
    public Builder withStoreOpaque(java.util.function.Predicate<Class<?>> test) {
      java.util.Objects.requireNonNull(test);
      java.util.function.Predicate<Class<?>> before = storeOpaque;
      storeOpaque = type -> before.test(type) || test.test(type);
      return this;
    }

    /**
     * Where snapshots of Retained State go (ADR 0026), such as JdbcRetainedStateStorage from
     * j2act-retained-jdbc. Without it they stay in this JVM's memory: they outlive the grace
     * window but not a restart.
     */
    public Builder withRetainedStateStorage(RetainedStateStorage storage) {
      this.retainedStorage = java.util.Objects.requireNonNull(storage);
      return this;
    }

    /** How long a snapshot lives after it is saved: 2 hours in memory and 8 hours in storage by default, as in .NET. */
    public Builder withRetainedStateRetention(Duration retention) {
      this.retainedRetention = retention;
      return this;
    }

    /**
     * How long the Retained State of a closed tab is kept for reopening it (ADR 0030), as browsers
     * bring back a plain form's text on Ctrl+Shift+T or Back: 15 minutes by default, and
     * Duration.ZERO deletes it when the page goes. A reload never restores it.
     */
    public Builder withClosedTabRetention(Duration retention) {
      if (retention.isNegative()) {
        throw new IllegalArgumentException("a retention cannot be negative");
      }
      this.closedTabRetention = retention;
      return this;
    }

    /** The in-memory default's cap, oldest dropped first: 1,000 snapshots by default, as in .NET. */
    public Builder withMaxRetainedSnapshots(int max) {
      if (max < 1) {
        throw new IllegalArgumentException("keep at least one snapshot");
      }
      this.maxRetainedSnapshots = max;
      return this;
    }

    /** Pauses a page whose tab stayed hidden for 2 minutes, as .NET 11 does; see {@link #withAutoPause(Duration)}. */
    public Builder withAutoPause() {
      return withAutoPause(Duration.ofMinutes(2));
    }

    /**
     * Pauses a page whose tab stayed hidden this long (ADR 0026): its Retained State is saved,
     * its tab freed, and it resumes when the tab is shown again. Off by default. The pause
     * waits while an event, upload, download or client module call is in flight, an input has
     * focus or media is playing.
     */
    public Builder withAutoPause(Duration hiddenDelay) {
      if (hiddenDelay.isNegative() || hiddenDelay.isZero()) {
        throw new IllegalArgumentException("the auto-pause delay must be positive");
      }
      this.autoPause = hiddenDelay;
      return this;
    }

    /** Saves every tab's Retained State when j2act closes, waiting up to 10 seconds; see {@link #withSaveOnShutdown(Duration)}. */
    public Builder withSaveOnShutdown() {
      return withSaveOnShutdown(Duration.ofSeconds(10));
    }

    /**
     * Saves every tab's Retained State when j2act closes, such as on a restart or redeploy,
     * and waits up to this long for storage (ADR 0026). Off by default, as .NET does not pause
     * circuits on shutdown. It only helps with storage that outlives the JVM, such as
     * j2act-retained-jdbc. The pages reconnect to the next server and remount with their values.
     */
    public Builder withSaveOnShutdown(Duration timeout) {
      if (timeout.isNegative() || timeout.isZero()) {
        throw new IllegalArgumentException("the shutdown save timeout must be positive");
      }
      this.shutdownSave = timeout;
      return this;
    }

    /**
     * Also saves the Retained State of live tabs on this interval, those with a changed
     * value, without discarding them, so a crash or a kill loses at most one interval (ADR
     * 0026). Off by default and beyond .NET, which tracks it as dotnet/aspnetcore#64840. Each
     * save writes to storage, so pick an interval storage can take for every open tab.
     */
    public Builder withCheckpointInterval(Duration interval) {
      if (interval.isNegative() || interval.isZero()) {
        throw new IllegalArgumentException("the checkpoint interval must be positive");
      }
      this.checkpointInterval = interval;
      return this;
    }

    /** Writes and reads Retained State of exactly this declared type with the codec instead of the JsonBinding. */
    public <T> Builder withRetainedCodec(Class<T> type, RetainedCodec<T> codec) {
      this.retainedCodecs.put(type, java.util.Objects.requireNonNull(codec));
      return this;
    }

    public Builder withSweepInterval(Duration interval) {
      this.sweepInterval = interval;
      return this;
    }

    public J2Act build() {
      return new J2Act(this);
    }
  }
}
