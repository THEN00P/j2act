# A Javalin 7 adapter

> Accepted. Adds a third transport mount next to ADR 0004's two.

Javalin is the small-server choice on the JVM: no container, no DI, routes in code, Jetty underneath. Its users want server-rendered pages without a Spring or Jakarta EE stack, which is j2act's portable core (ADR 0004) with a thin mount, as on the other two hosts. `j2act-javalin` is that mount:

```java
Javalin.create(config -> {
  config.registerPlugin(new J2ActPlugin(j2act -> j2act
    .routes(routes(page("/", HomePage.class)))
    .customize(builder -> builder.withMembersInjector(injector::injectMembers))));
}).start(8080);
```

## Decisions

**Javalin 7 only, Java 17.** Javalin 7 is the current line and needs Java 17, as Spring Boot 3 does for `j2act-spring`. Javalin 6, the last line on Java 11, has a binary-incompatible plugin API (`onInitialize(JavalinConfig)` against 7's `onInitialize(JavalinState)`) and runs Jetty 11 instead of 12, so one jar cannot serve both. Java 11 shops take the Jakarta path, as ADR 0004 already says.

**A plugin, configured in Javalin's own way.** `J2ActPlugin` is a `Plugin<Config>` registered with `config.registerPlugin`, its config a consumer as Javalin's bundled plugins have. `routes(...)` is required; `customize(builder -> ...)` hands over the `J2Act.Builder` for everything else, as `J2ActListener.customize` and `J2ActCustomizer` do. The running `J2Act` is `ctx.appData(J2ActPlugin.J2ACT)` in the app's own handlers. It is built when the app's config is applied (`onStart`), so the context path and JSON mapper are final, and closed when the server has stopped.

**Pages after the app's endpoints, before its static files.** Javalin answers a GET by its endpoints first and asks its resource handler only when none matched. The plugin installs itself as that resource handler, wrapping the app's static files: a routed page comes after the app's own GET endpoints, as on Spring, and before static files at the same path; what is not a page goes on to the app's static files, then the single-page roots, then 404. Before-handlers run for every page load, so the app's authentication and CSP nonce (a request attribute, as on the servlet hosts) see it. Static files the app adds after the plugin still reach the wrapped handler.

**Every jar's `META-INF/resources`, as a servlet container serves it.** On Tomcat, WildFly and Spring Boot, `META-INF/resources` in any jar is served from the root; that is where core's `runtime.js` lives and where mvnpm and WebJars put browser distributions (ADR 0022). Javalin serves no such thing, and its own classpath static files cannot serve mvnpm jars, which hold no directory entries. The plugin serves them after the app's static files: files only, nothing above the root, revalidated by size and last-modified as a default servlet does. So a page names the same URLs on all three hosts.

**A page j2act rendered is the answer.** Javalin's error stage runs the app's error handlers for a response's status, whoever wrote the body. A route that renders the fallback page with a 404 (`notFound()`) has a tab waiting for its socket; replacing its body with the app's 404 page would leave a page that never connects. The plugin wraps the error stage so it skips responses it rendered and runs as before for every other one, its own `/_j2act` endpoints included.

**Streaming without a thread.** A page with `loading(...)` boundaries (ADR 0031) writes its shell to the servlet response, uncompressed so nothing holds it back, and finishes through `ctx.future`, so the request thread goes back to Jetty; the async timeout is off, as the page's stream deadline ends it. A page that does not stream is a plain `ctx.result`, so Javalin's compression applies.

**The socket.** `/_j2act/ws` is a Javalin WebSocket route. A browser `Origin` that is not the `Host` is refused before the upgrade with 403 (ADR 0008); no `Origin`, as non-browser clients send, passes. Javalin hands over whole messages, so the socket's Jetty limits for a frame and a message are raised to three bytes per char of j2act's `maxFrameSize`, and j2act checks the length in chars as on the other hosts. Jetty closes a socket idle for its idle timeout (30 s by default) and j2act's client sends nothing while a page is only looked at, so the socket pings at half the idle timeout. Sends do not block, and go to Jetty one write at a time: Jetty may refuse a send while another is being written (`WritePendingException`), so the rest wait in the connection and each write's completion starts the next. A client that does not read is closed as `j2act-spring`'s decorator closes it, when a write is still going after 10 s or what is unsent passes 1 MiB while something is; a failed write closes the socket too, and the page gets what it missed when it reconnects (ADR 0032).

**Authentication stays j2act's, with Javalin's handlers in front.** A page's clicks, typing and soft navigations come over the socket and never pass Javalin's handlers, nor its router: the tab resolves a navigation itself (`Tab` through the `PageResolver`). So the guards are j2act's, as on the other hosts: `withIdentity` turns the page load's request into an `AuthCtx`, resolved again before each event, and the router's middleware checks it on every load, navigation and event (ADR 0004, 0008). Javalin's before-handlers still run on the page load, downloads and upload chunks: they can turn a visitor away, send them to a login page, or set the request attributes `withIdentity` reads, but they never see a click. A page has no Javalin route roles, so a `beforeMatched` role check sees none for it; pages are guarded with middleware. The plugin takes any `PageResolver`, not `j2act-router` in particular, and does not depend on it; a page registered as a Javalin route instead could not be reached by a soft navigation, re-checked on an event, or share its layout (ADR 0011), so there is no such form.

**No DI, and the app's executor when it has one worth taking.** Javalin has no container, so there is no members injector or store lookup by default: stores come from `useTabStore` and `useBrowserStore` with their no-argument constructors or `withStore` factories (ADR 0030), and an app with Guice sets `withMembersInjector(injector::injectMembers)`. With `config.concurrency.useVirtualThreads`, lanes and query runs go to an executor of virtual threads; otherwise j2act's own pool.

**JSON through the app's mapper.** Client module values (ADR 0022) go through Javalin's `JsonMapper`, as its endpoints' do. Javalin's mappers write a `String` as JSON that is already written, so strings and nulls go through j2act's own binding; Javalin's default mapper without Jackson on the classpath falls back to j2act's basic binding.

**Shutdown is the app's.** Javalin does not stop on SIGTERM unless the app says so (`Runtime.getRuntime().addShutdownHook(new Thread(app::stop))`); only then does `withSaveOnShutdown` run. The demo does it.

## Checked

`JavalinMountTest` runs a real Javalin under a context path, with the HTTP client and socket a browser would use: pages, the app's endpoints and static files around them, the error stage, redirects, `META-INF/resources`, streaming, a download, an upload's chunks, the browser cookie and a client module offered over the socket, messages past Jetty's defaults and over j2act's limit, the Origin check, virtual threads and shutdown. `JavalinConnectionTest` covers send order and the slow-client rules. `examples/counter-javalin` is the smallest app: the plugin under a context path beside the app's own endpoint, a counter and a page that streams; `tools/javalin-check.mjs` drives it in Chrome. While the adapter was written, a copy of the WildFly demo on Javalin passed `wildfly-check.mjs`'s checks, `browser-scope-check.mjs` and `retained-check.mjs` with a SIGTERM and a SIGKILL restart; it was not kept, since what it covered of the adapter is in the tests.
