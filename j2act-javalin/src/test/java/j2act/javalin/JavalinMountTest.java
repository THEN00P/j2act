package j2act.javalin;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;
import static j2act.router.Routes.fallback;
import static j2act.router.Routes.page;
import static j2act.router.Routes.redirect;
import static j2act.router.Routes.routes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;

import j2act.ComponentTag;
import j2act.J2Act;
import j2act.LiveComponent;
import j2act.View;

/** The Javalin mount on a real Jetty: non-root context path, the app's own endpoints, static files and error pages. */
class JavalinMountTest {

  public static final class Counter extends ComponentTag<Counter> {
    @Override protected View setup() {
      var count = createSignal(0);
      return () -> button("Count " + count.get()).onClick(e -> count.set(count.get() + 1));
    }
  }

  public static final class Home extends LiveComponent<Home> {
    @Override protected View setup() {
      return () -> html(head(title("Javalin")), body(new Counter(), new Counter()));
    }
  }

  /** Shadowed by the app's own GET endpoint at the same path. */
  public static final class Shadowed extends LiveComponent<Shadowed> {
    @Override protected View setup() {
      return () -> html(head(title("Shadowed")), body(p("j2act's page")));
    }
  }

  /** Not there: notFound() renders the fallback page with a 404. */
  public static final class Gone extends LiveComponent<Gone> {
    @Override protected View setup() {
      return () -> {
        throw j2act.router.Routes.notFound();
      };
    }
  }

  public static final class Missing extends LiveComponent<Missing> {
    @Override protected View setup() {
      return () -> html(head(title("Missing")), body(h1("j2act's not-found page")));
    }
  }

  /** What streams in after the shell (ADR 0031). */
  static volatile CompletableFuture<String> reviews = new CompletableFuture<>();

  public static final class Streamed extends LiveComponent<Streamed> {
    @Override protected View setup() {
      var loaded = createMemo(() -> reviews);
      return () -> html(
        head(title("Streamed")),
        body(
          p("shell"),
          loading(() -> span("reviews: " + loaded.get())).withFallback(span("loading reviews"))
        )
      );
    }
  }

  /** Echoes how long an event's value was, to show long socket messages arrive whole. */
  public static final class Echo extends ComponentTag<Echo> {
    @Override protected View setup() {
      var length = createSignal(0);
      return () -> input().withId("echo").withValue("length " + length.get()).onChange(e -> length.set(e.value().length()));
    }
  }

  public static final class EchoPage extends LiveComponent<EchoPage> {
    @Override protected View setup() {
      return () -> html(head(title("Echo")), body(new Echo()));
    }
  }

  /** One tally for every page of the app (ADR 0037). */
  @j2act.SharedScoped
  public static class Tally extends j2act.Store {
    private final j2act.Signal<Integer> count = createSignal(0);

    public int count() {
      return count.get();
    }

    public void add() {
      count.update(n -> n + 1);
    }
  }

  public static final class TallyPage extends LiveComponent<TallyPage> {
    @Override protected View setup() {
      Tally tally = useSharedStore(Tally.class);
      return () -> html(head(title("Tally")), body(button("Tally " + tally.count()).onClick(e -> tally.add())));
    }
  }

  private static Javalin app;
  private static J2ActPlugin plugin;
  private static int port;
  private static Path files;
  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeAll
  static void start() throws Exception {
    files = Files.createTempDirectory("j2act-javalin");
    Files.writeString(files.resolve("hello.txt"), "a static file");
    Files.writeString(files.resolve("home"), "a static file shadowed by a page");
    plugin = new J2ActPlugin(j2act -> j2act
      .routes(routes(
        page("/", Home.class),
        page("/home", Home.class),
        page("/api/ping", Shadowed.class),
        page("/streamed", Streamed.class),
        page("/echo", EchoPage.class),
        page("/transfers", Transfers.class),
        page("/tally", TallyPage.class),
        redirect("/old", "/"),
        page("/gone", Gone.class),
        fallback(Missing.class)
      ))
      .customize(builder -> builder.withCspNonce(exchange -> exchange.attribute("cspNonce").orElse(null)))
      .customize(builder -> builder.withMaxFrameSize(300_000)));
    app = Javalin.create(config -> {
      config.router.contextPath = "/app";
      config.staticFiles.add(files.toString(), Location.EXTERNAL);
      // A CSP filter in front of j2act, as an app would have, storing the request's nonce.
      config.routes.before(ctx -> ctx.attribute("cspNonce", "javalin-nonce"));
      config.routes.get("/api/ping", ctx -> ctx.result("pong"));
      config.routes.error(404, ctx -> ctx.result("the app's 404"));
      config.registerPlugin(plugin);
    }).start(0);
    port = app.port();
  }

  @AfterAll
  static void stop() {
    app.stop();
  }

  @Test
  void servesPagesUnderTheContextPathWithTheRequestsAttributes() throws Exception {
    HttpResponse<String> page = get("/app/");
    assertEquals(200, page.statusCode());
    assertEquals("no-store", page.headers().firstValue("Cache-Control").orElse(null));
    assertTrue(page.headers().firstValue("Content-Type").orElse("").startsWith("text/html"), page.headers().toString());
    assertTrue(page.body().contains("<meta name=\"j2-ws\" content=\"/app/_j2act/ws\">"), page.body());
    assertTrue(page.body().contains("<script src=\"/app/_j2act/runtime.js\" nonce=\"javalin-nonce\" defer>"),
      "a before-handler's attribute reaches withCspNonce: " + page.body());
    assertTrue(get("/app/?q=1").body().contains("Count 0"));
  }

  @Test
  void theAppsEndpointsWinAndStaticFilesFollowPages() throws Exception {
    assertEquals("pong", get("/app/api/ping").body());
    assertEquals("a static file", get("/app/hello.txt").body());
    assertTrue(get("/app/home").body().contains("Count 0"), "a page comes before a static file at its path");
  }

  @Test
  void aPageJ2ActRenderedIsTheAnswerEvenWithAnErrorStatus() throws Exception {
    HttpResponse<String> missing = get("/app/gone");
    assertEquals(404, missing.statusCode());
    assertTrue(missing.body().contains("<title>Missing</title>"), "the app's error handler leaves it: " + missing.body());
    assertFalse(missing.body().contains("the app's 404"), missing.body());
    HttpResponse<String> unrouted = get("/app/nowhere/at/all");
    assertEquals(404, unrouted.statusCode());
    assertEquals("the app's 404", unrouted.body(), "a path no route matches is the app's to answer");
    HttpResponse<String> download = get("/app/_j2act/dl/nothing");
    assertEquals(404, download.statusCode());
    assertEquals("the app's 404", download.body(), "everything else still goes through the app's error handlers");
  }

  @Test
  void redirectsCarryTheirLocation() throws Exception {
    HttpResponse<String> moved = get("/app/old");
    assertEquals(303, moved.statusCode());
    assertEquals("/app/", moved.headers().firstValue("Location").orElse(null));
  }

  @Test
  void servesTheClientRuntimeWithAnEtag() throws Exception {
    HttpResponse<String> runtime = get("/app/_j2act/runtime.js");
    assertEquals(200, runtime.statusCode());
    assertTrue(runtime.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"));
    assertTrue(runtime.body().length() > 10_000, "the bundled runtime");
    String etag = runtime.headers().firstValue("ETag").orElseThrow();
    HttpResponse<String> again = http.send(HttpRequest.newBuilder(URI.create(base() + "/app/_j2act/runtime.js"))
      .header("If-None-Match", etag).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(304, again.statusCode());
    HttpResponse<String> anyOf = http.send(HttpRequest.newBuilder(URI.create(base() + "/app/_j2act/runtime.js"))
      .header("If-None-Match", "\"older\", " + etag).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(304, anyOf.statusCode(), "one of several tags");
    HttpResponse<String> star = http.send(HttpRequest.newBuilder(URI.create(base() + "/app/_j2act/runtime.js"))
      .header("If-None-Match", "*").build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(304, star.statusCode(), "any version");
    HttpResponse<Void> head = http.send(HttpRequest.newBuilder(URI.create(base() + "/app/_j2act/runtime.js"))
      .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
    assertEquals(200, head.statusCode());
    assertEquals(String.valueOf(runtime.body().getBytes(java.nio.charset.StandardCharsets.UTF_8).length),
      head.headers().firstValue("Content-Length").orElse(null), "HEAD gives the size a GET sends");
  }

  @Test
  void servesEveryJarsMetaInfResourcesAfterTheAppsStaticFiles() throws Exception {
    HttpResponse<String> asset = get("/app/_static/demo/1.0/demo.js");
    assertEquals(200, asset.statusCode());
    assertEquals("window.demo = 1;\n", asset.body());
    assertTrue(asset.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"));
    assertEquals(404, get("/app/_static/demo/1.0").statusCode(), "a folder is not a file");
    assertEquals(404, get("/app/_static/demo/1.0/").statusCode());
    assertEquals(404, get("/app/_static/demo/1.0/%2e%2e/1.0/demo.js").statusCode(), "nothing goes up a level");
    assertEquals(404, get("/app/../META-INF/resources/_static/demo/1.0/demo.js").statusCode());
  }

  @Test
  void endpointsAnswerBadTokensAsTheServletAdaptersDo() throws Exception {
    assertEquals(404, get("/app/_j2act/m/nothing/Here.client.js").statusCode());
    assertEquals(404, get("/app/_j2act/browser/not-a-token").statusCode());
    HttpResponse<String> chunk = http.send(HttpRequest.newBuilder(URI.create(base() + "/app/_j2act/up/not-a-token?o=x"))
      .POST(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(400, chunk.statusCode());
    HttpResponse<String> unknown = http.send(HttpRequest.newBuilder(URI.create(base() + "/app/_j2act/up/not-a-token?o=0"))
      .POST(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.ofString());
    assertTrue(unknown.statusCode() >= 400, unknown.statusCode() + " " + unknown.body());
    assertTrue(unknown.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
  }

  @Test
  void aLoadingBoundaryStreamsDownTheOpenResponse() throws Exception {
    reviews = new CompletableFuture<>();
    HttpResponse<InputStream> response = http.send(HttpRequest.newBuilder(URI.create(base() + "/app/streamed")).build(),
      HttpResponse.BodyHandlers.ofInputStream());
    assertEquals(200, response.statusCode());
    assertEquals("no", response.headers().firstValue("X-Accel-Buffering").orElse(null));
    InputStream body = response.body();
    StringBuilder seen = new StringBuilder();
    byte[] buffer = new byte[8192];
    while (!seen.toString().contains("loading reviews")) {
      int n = body.read(buffer);
      assertTrue(n > 0, "the shell arrives before the boundary is ready: " + seen);
      seen.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
    }
    assertFalse(seen.toString().contains("</html>"), seen.toString());
    reviews.complete("great");
    seen.append(new String(body.readAllBytes(), StandardCharsets.UTF_8));
    assertTrue(seen.toString().contains("reviews: great"), seen.toString());
    assertTrue(seen.toString().contains("</html>"), seen.toString());
  }

  @Test
  void clickPatchesOnlyTheClickedComponent() throws Exception {
    String html = get("/app/").body();
    Client client = connect(html, null);
    String handler = find(html, "data-j2-click=\"([^\"]+)\">Count 0");
    client.send("{\"type\":\"event\",\"handler\":\"" + handler + "\",\"id\":\"1\"}");
    String patch = client.await(m -> m.contains("\"type\":\"patch\""));
    assertTrue(patch.contains("Count 1") && patch.contains("\"html\":\"<button"), patch);
    client.await(m -> m.contains("\"type\":\"ack\"") && m.contains("\"ok\":true"));
    client.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
  }

  @Test
  void aSocketMessageLargerThanJettysDefaultsArrivesWhole() throws Exception {
    String html = get("/app/echo").body();
    Client client = connect(html, null);
    String handler = find(html, "data-j2-change=\"([^\"]+)\"");
    // Past Jetty's 64 KiB frame and message defaults, in multi-byte characters, under j2act's limit of 300 000 chars.
    String value = "é".repeat(200_000);
    client.send("{\"type\":\"event\",\"handler\":\"" + handler + "\",\"id\":\"1\",\"value\":\"" + value + "\"}");
    client.await(m -> m.contains("length 200000"));
    client.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
  }

  @Test
  void aSocketMessageOverJ2ActsLimitClosesTheSocket() throws Exception {
    String html = get("/app/echo").body();
    Client client = connect(html, null);
    client.send("{\"type\":\"event\",\"value\":\"" + "x".repeat(400_000) + "\"}");
    client.awaitClosed();
  }

  @Test
  void aDownloadOfferedOverTheSocketStreamsFromItsUrl() throws Exception {
    String html = get("/app/transfers").body();
    Client client = connect(html, null);
    client.send("{\"type\":\"event\",\"handler\":\"" + find(html, "id=\"export\" data-j2-click=\"([^\"]+)\"")
      + "\",\"id\":\"1\"}");
    String url = find(client.await(m -> m.contains("\"type\":\"download\"")), "\"url\":\"([^\"]+)\"");
    assertTrue(url.startsWith("/app/_j2act/dl/"), url);
    HttpResponse<String> download = get(url);
    assertEquals(200, download.statusCode());
    assertEquals("exported", download.body());
    assertTrue(download.headers().firstValue("Content-Disposition").orElse("").contains("export.txt"));
    assertEquals(404, get(url).statusCode(), "a download token works once");
    client.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
  }

  @Test
  void anUploadsChunksPostToItsUrl() throws Exception {
    String html = get("/app/transfers").body();
    Client client = connect(html, null);
    client.send("{\"type\":\"event\",\"handler\":\"" + find(html, "id=\"attach\"[^>]*data-j2-change=\"([^\"]+)\"")
      + "\",\"id\":\"1\",\"value\":\"C:\\\\fakepath\\\\notes.txt\",\"fileId\":\"f1\",\"fileName\":\"notes.txt\""
      + ",\"fileSize\":\"10\",\"fileType\":\"text/plain\"}");
    String url = find(client.await(m -> m.contains("\"type\":\"upload\"")), "\"url\":\"([^\"]+)\"");
    assertTrue(url.startsWith("/app/_j2act/up/"), url);
    String token = find(html, "name=\"j2-token\" content=\"([^\"]+)\"");
    for (String[] chunk : new String[][] {{"0", "hello"}, {"5", "world"}}) {
      HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create(base() + url + "?o=" + chunk[0]))
        .header("X-J2-Token", token).POST(HttpRequest.BodyPublishers.ofString(chunk[1])).build(),
        HttpResponse.BodyHandlers.ofString());
      assertEquals(200, answer.statusCode(), answer.body());
    }
    client.await(m -> m.contains("stored 10 bytes"));
    client.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
  }

  @Test
  void theBrowserCookieOfferedOverTheSocketIsSetOnce() throws Exception {
    String html = get("/app/transfers").body();
    Client client = connect(html, null);
    client.send("{\"type\":\"event\",\"handler\":\"" + find(html, "id=\"play\" data-j2-click=\"([^\"]+)\"")
      + "\",\"id\":\"1\"}");
    String url = find(client.await(m -> m.contains("\"type\":\"browserCookie\"")), "\"url\":\"([^\"]+)\"");
    HttpResponse<String> claimed = get(url);
    assertEquals(204, claimed.statusCode());
    String cookie = claimed.headers().firstValue("Set-Cookie").orElse("");
    assertTrue(cookie.startsWith(J2Act.BROWSER_COOKIE + "=") && cookie.contains("HttpOnly"), cookie);
    assertEquals(404, get(url).statusCode(), "a browser cookie token works once");
    client.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
  }

  @Test
  void aClientModuleIsServedFromItsHashedUrl() throws Exception {
    String html = get("/app/transfers").body();
    String url = find(html, "data-j2-module=\"([^\"]+)\"");
    assertTrue(url.startsWith("/app/_j2act/m/") && url.endsWith("/j2act/javalin/Transfers.client.js"), url);
    HttpResponse<String> module = get(url);
    assertEquals(200, module.statusCode());
    assertTrue(module.body().contains("export const box"), module.body());
    assertTrue(module.headers().firstValue("Content-Type").orElse("").contains("javascript"));
    assertTrue(module.headers().firstValue("Cache-Control").orElse("").contains("immutable"));
  }

  @Test
  void crossOriginSocketIsRefusedBeforeTheUpgrade() throws Exception {
    String html = get("/app/").body();
    ExecutionException refused = assertThrows(ExecutionException.class, () -> connect(html, "https://evil.example"));
    assertTrue(String.valueOf(refused.getCause()).contains("403")
      || refused.getCause() instanceof java.net.http.WebSocketHandshakeException, String.valueOf(refused.getCause()));
  }

  @Test
  void originCheckMatchesHostIncludingPort() {
    assertTrue(Sockets.sameOrigin("http://localhost:8080", "localhost:8080"));
    assertFalse(Sockets.sameOrigin("http://localhost:9090", "localhost:8080"));
    assertFalse(Sockets.sameOrigin("null", "localhost:8080"));
    assertTrue(Sockets.sameOrigin(null, "example.com"));
  }

  @Test
  void theRunningJ2ActIsReachable() {
    assertNotNull(plugin.j2Act());
    assertEquals(plugin.j2Act().getClass(), J2Act.class);
  }

  @Test
  void contextPathsAreNormalized() {
    assertEquals("", J2ActPlugin.contextPath("/"));
    assertEquals("", J2ActPlugin.contextPath(null));
    assertEquals("/app", J2ActPlugin.contextPath("/app/"));
    assertEquals("/app", J2ActPlugin.contextPath("app"));
  }

  @Test
  void stringsAndValuesGoThroughTheAppsMapper() {
    var json = JavalinJson.of(kotlin.LazyKt.lazy(() -> new io.javalin.json.JavalinJackson()));
    assertNotNull(json);
    assertEquals("\"it's \\\"quoted\\\"\"", json.write("it's \"quoted\""));
    assertEquals("null", json.write(null));
    assertEquals("{\"a\":1}", json.write(Map.of("a", 1)));
    assertEquals(List.of(1, 2), json.read("[1,2]", new java.lang.reflect.ParameterizedType() {
      @Override public java.lang.reflect.Type[] getActualTypeArguments() {
        return new java.lang.reflect.Type[] {Integer.class};
      }

      @Override public java.lang.reflect.Type getRawType() {
        return List.class;
      }

      @Override public java.lang.reflect.Type getOwnerType() {
        return null;
      }
    }));
    assertEquals("text", json.read("\"text\"", String.class));
  }

  @Test
  void stoppingTheServerClosesJ2Act() {
    J2ActPlugin own = new J2ActPlugin(j2act -> j2act.routes(routes(page("/", Home.class))));
    Javalin other = Javalin.create(config -> {
      config.concurrency.useVirtualThreads = true;
      config.registerPlugin(own);
    }).start(0);
    try {
      HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + other.port() + "/"))
        .build(), HttpResponse.BodyHandlers.ofString());
      assertTrue(page.body().contains("Count 0"), "pages on virtual threads: " + page.body());
      assertEquals(1, own.j2Act().tabCount());
    } catch (Exception e) {
      fail(e);
    } finally {
      other.stop();
    }
    assertEquals(0, own.j2Act().tabCount(), "closing ends every tab");
  }

  @Test
  void aSharedStoreWriteReachesEveryPage() throws Exception {
    String first = get("/app/tally").body();
    String second = get("/app/tally").body();
    Client one = connect(first, null);
    try {
      Client two = connect(second, null);
      try {
        one.send("{\"type\":\"event\",\"handler\":\"" + find(first, "data-j2-click=\"([^\"]+)\">Tally 0")
          + "\",\"id\":\"1\"}");
        one.await(m -> m.contains("\"type\":\"patch\"") && m.contains("Tally 1"));
        two.await(m -> m.contains("\"type\":\"patch\"") && m.contains("Tally 1"));
      } finally {
        two.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
      }
    } finally {
      one.socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }
  }

  /**
   * On virtual threads, blocking work takes no share of a pool (ADR 0037); a pool a customizer hands over instead gets
   * its own share, so slow actions cannot take every thread of it from rendering.
   */
  @Test
  void onVirtualThreadsBlockingWorkHasNoCapButAPoolHandedOverHasItsShare() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(io.javalin.util.ConcurrencyUtil.isLoomAvailable(), "virtual threads");
    assertEquals(Integer.MAX_VALUE, blockingLimit(config -> { }));
    java.util.concurrent.ExecutorService fixed = java.util.concurrent.Executors.newFixedThreadPool(8);
    try {
      assertEquals(6, blockingLimit(j2act -> j2act.customize(builder -> builder.withExecutor(fixed))),
        "three quarters of the eight threads handed over");
    } finally {
      fixed.shutdownNow();
    }
    assertEquals(5, blockingLimit(j2act -> j2act.customize(builder -> builder.withBlockingWork(5))), "the app's own");
  }

  /** How much blocking work runs at once on a Javalin with virtual threads and this plugin config. */
  private static int blockingLimit(java.util.function.Consumer<J2ActPlugin.Config> more) throws Exception {
    J2ActPlugin own = new J2ActPlugin(j2act -> {
      j2act.routes(routes(page("/", Home.class)));
      more.accept(j2act);
    });
    Javalin other = Javalin.create(config -> {
      config.concurrency.useVirtualThreads = true;
      config.registerPlugin(own);
    }).start(0);
    try {
      java.lang.reflect.Field field = J2Act.class.getDeclaredField("work");
      field.setAccessible(true);
      Object work = field.get(own.j2Act());
      java.lang.reflect.Method max = work.getClass().getDeclaredMethod("max");
      max.setAccessible(true);
      return (int) max.invoke(work);
    } finally {
      other.stop();
    }
  }

  @Test
  void routesAreRequired() {
    IllegalStateException missing = assertThrows(IllegalStateException.class,
      () -> Javalin.create(config -> config.registerPlugin(new J2ActPlugin(j2act -> { }))));
    assertTrue(missing.getMessage().contains("routes"), missing.getMessage());
  }

  private String base() {
    return "http://localhost:" + port;
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(HttpRequest.newBuilder(URI.create(base() + path)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private Client connect(String html, String origin) throws Exception {
    return connect("ws://localhost:" + port + "/app/_j2act/ws", html, origin);
  }

  private Client connect(String socketUrl, String html, String origin) throws Exception {
    Client client = new Client();
    WebSocket.Builder builder = http.newWebSocketBuilder();
    if (origin != null) {
      builder.header("Origin", origin);
    }
    client.socket = builder.buildAsync(URI.create(socketUrl), client)
      .get(5, TimeUnit.SECONDS);
    try {
      client.send("{\"type\":\"hello\",\"tab\":\"" + find(html, "name=\"j2-tab\" content=\"([^\"]+)\"")
        + "\",\"token\":\"" + find(html, "name=\"j2-token\" content=\"([^\"]+)\"") + "\"}");
      client.await(m -> m.contains("\"type\":\"ready\""));
    } catch (Exception | AssertionError e) {
      client.socket.abort(); // opened, but j2act never said ready: nothing else would close it
      throw e;
    }
    return client;
  }

  private static String find(String html, String regex) {
    Matcher m = Pattern.compile(regex).matcher(html);
    if (!m.find()) {
      fail("no match for " + regex + " in " + html);
    }
    return m.group(1);
  }

  static final class Client implements WebSocket.Listener {
    final List<String> messages = new CopyOnWriteArrayList<>();
    private final StringBuilder partial = new StringBuilder();
    volatile boolean closed;
    WebSocket socket;

    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
      partial.append(data);
      if (last) {
        messages.add(partial.toString());
        partial.setLength(0);
      }
      ws.request(1);
      return null;
    }

    @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
      closed = true;
      return null;
    }

    @Override public void onError(WebSocket ws, Throwable error) {
      closed = true;
    }

    void send(String json) {
      try {
        socket.sendText(json, true).get(5, TimeUnit.SECONDS);
      } catch (Exception e) {
        // a refused socket may already be closing
      }
    }

    String await(Predicate<String> match) throws InterruptedException {
      long deadline = System.currentTimeMillis() + 5000;
      while (System.currentTimeMillis() < deadline) {
        for (String m : messages) {
          if (match.test(m)) {
            return m;
          }
        }
        Thread.sleep(10);
      }
      fail("timed out; got " + messages);
      return null;
    }

    void awaitClosed() throws InterruptedException {
      long deadline = System.currentTimeMillis() + 5000;
      while (!closed && System.currentTimeMillis() < deadline) {
        Thread.sleep(10);
      }
      assertTrue(closed, "socket should be closed");
    }
  }
}
