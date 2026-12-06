package j2act.javalin;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import io.javalin.config.JavalinState;
import io.javalin.config.Key;
import io.javalin.http.servlet.DefaultTasks;
import io.javalin.http.servlet.JavalinServletContext;
import io.javalin.http.servlet.Task;
import io.javalin.http.servlet.TaskInitializer;
import io.javalin.plugin.Plugin;
import io.javalin.util.ConcurrencyUtil;

import j2act.J2Act;
import j2act.JsonBinding;
import j2act.PageResolver;

/**
 * Mounts j2act on Javalin 7 (ADR 0038). Register it in the app's config and give it the routes:
 *
 * <pre>{@code
 * Javalin.create(config -> {
 *   config.registerPlugin(new J2ActPlugin(j2act -> j2act
 *     .routes(routes(page("/", HomePage.class)))
 *     .customize(builder -> builder.withIdentity(exchange -> ...))));
 * }).start(8080);
 * }</pre>
 *
 * Routed pages are served after the app's own endpoints and before its static files, as Javalin serves static files
 * after endpoints, so the app's GET endpoints win; before-handlers run first, so the app's authentication sees every
 * page load, and after the app's static files come every jar's META-INF/resources, as a servlet container serves them:
 * j2act's client runtime and browser distributions from mvnpm or WebJars jars (ADR 0022). The socket, downloads,
 * uploads and client modules are endpoints under /_j2act. A page
 * j2act rendered is the answer even when its status is an error, such as a not-found route's 404: Javalin's error
 * handlers for that status do not replace it. Components get no DI unless customize sets a members injector, such as
 * Guice's injectMembers. With config.concurrency.useVirtualThreads on a JVM with virtual threads, lanes and blocking
 * work (action bodies, async(...), transfers) run on them, and blocking work takes no share of a pool: only the turn each
 * tab or store gets, four at once by default (ADR 0037). Otherwise both run on j2act's own pool.
 *
 * <p>Authentication: a page answers more than its load. Its clicks, typing and soft navigations come over the socket
 * and never pass Javalin's handlers, so what guards a page is j2act's: withIdentity turns the page load's request
 * (cookies, headers, string request attributes) into an AuthCtx, which j2act resolves again before each event, and the
 * router's middleware checks it on every page load, navigation and event (ADR 0004, 0008). Javalin's before-handlers
 * still run on the page load, on downloads and on upload chunks, so they can turn a visitor away, set the request
 * attributes withIdentity reads, or send them to a login page; they never see a click. A page has no Javalin route
 * roles: a beforeMatched role check sees none for it, so guard pages with middleware, not roles.
 */
public final class J2ActPlugin extends Plugin<J2ActPlugin.Config> {

  /** The running J2Act, for handlers: ctx.appData(J2ActPlugin.J2ACT). */
  public static final Key<J2Act> J2ACT = new Key<>("j2act");

  private static final System.Logger LOG = System.getLogger("j2act.javalin");

  /** What the plugin is told in its config consumer. */
  public static final class Config {
    private PageResolver routes;
    private final List<Consumer<J2Act.Builder>> customizers = new ArrayList<>();

    /** The app's routes, e.g. {@code routes(page("/", HomePage.class))}. Required. */
    public Config routes(PageResolver routes) {
      this.routes = Objects.requireNonNull(routes, "routes");
      return this;
    }

    /**
     * Tunes the mount, after the plugin's own settings: identity, members injector, stores, shared store checks,
     * Retained State, timeouts, executor, blocking work. Called in the order given.
     */
    public Config customize(Consumer<J2Act.Builder> customizer) {
      customizers.add(Objects.requireNonNull(customizer, "customizer"));
      return this;
    }
  }

  private volatile J2Act j2Act;
  private ExecutorService ownExecutor;

  public J2ActPlugin(Consumer<Config> userConfig) {
    super(userConfig, new Config());
  }

  @Override public String name() {
    return "j2act";
  }

  /** The running J2Act, once the app's config has been applied; null before. */
  public J2Act j2Act() {
    return j2Act;
  }

  @Override public void onStart(JavalinState state) {
    PageResolver resolver = pluginConfig.routes;
    if (resolver == null) {
      throw new IllegalStateException("J2ActPlugin needs the app's routes: j2act -> j2act.routes(routes(...))");
    }
    String contextPath = contextPath(state.router.contextPath);
    J2Act.Builder builder = J2Act.builder(resolver).withContextPath(contextPath);
    if (state.concurrency.useVirtualThreads && ConcurrencyUtil.isLoomAvailable()) {
      ownExecutor = ConcurrencyUtil.executorService("j2act", true);
      // One thread per task, so blocking work needs no share of a pool (ADR 0037); an executor a customizer hands over
      // instead gets its own share.
      builder.withExecutor(ownExecutor, Integer.MAX_VALUE);
    }
    JsonBinding json = JavalinJson.of(state.jsonMapper);
    if (json != null) {
      builder.withJson(json);
    } else {
      LOG.log(System.Logger.Level.INFO, "no JSON mapper for Javalin; client modules use the basic JSON binding");
    }
    pluginConfig.customizers.forEach(customizer -> customizer.accept(builder));
    J2Act running = builder.build();
    j2Act = running;
    state.appData(J2ACT, running);

    Endpoints.register(state.routes, running);
    Sockets.register(state.routes, running);
    // Pages come after endpoints and before static files: what Javalin's resource handler is asked.
    state.resourceHandler = new Pages(running, resolver, state.resourceHandler,
      new ClasspathResources(Thread.currentThread().getContextClassLoader() != null
        ? Thread.currentThread().getContextClassLoader() : J2Act.class.getClassLoader()));
    keepServedPages(state);

    state.events.serverStopped(this::close);
    state.events.serverStartFailed(this::close);
  }

  private void close() {
    J2Act running = j2Act;
    if (running != null) {
      running.close();
    }
    if (ownExecutor != null) {
      ownExecutor.shutdown();
    }
  }

  /**
   * Javalin's error stage runs the app's error handlers for a response's status, whoever wrote it. A page j2act
   * rendered, such as a not-found route's 404, is the answer, with its tab waiting for the socket, so the error stage
   * leaves it alone; every other response goes through it as before.
   */
  private static void keepServedPages(JavalinState state) {
    TaskInitializer<JavalinServletContext> error = DefaultTasks.INSTANCE.getERROR();
    state.servletRequestLifecycle.replaceAll(stage -> stage != error ? stage
      : (submit, servlet, ctx, requestUri) -> error.createTasks((order, task) -> submit.invoke(order,
        new Task(task.getSkipOnExceptionAndRedirect(), () -> {
          if (!Pages.served(ctx)) {
            task.getHandler().handle();
          }
          return kotlin.Unit.INSTANCE;
        })), servlet, ctx, requestUri));
  }

  /** Javalin's context path as j2act takes it: "" at the root, else "/app" with no slash at the end. */
  static String contextPath(String configured) {
    String path = configured == null ? "" : configured.trim();
    while (path.endsWith("/")) {
      path = path.substring(0, path.length() - 1);
    }
    if (!path.isEmpty() && !path.startsWith("/")) {
      path = "/" + path;
    }
    return path;
  }
}
