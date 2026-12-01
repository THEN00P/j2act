package j2act.javalin;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import io.javalin.compression.CompressionStrategy;
import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import io.javalin.http.staticfiles.ResourceHandler;
import io.javalin.http.staticfiles.StaticFileConfig;
import io.javalin.jetty.JettyResourceHandler;
import io.javalin.security.RouteRole;

import j2act.J2Act;
import j2act.PageResolver;
import j2act.ServeResult;

/**
 * Serves routed pages as Javalin's resource handler, which Javalin asks once no endpoint matched a GET: so the app's
 * endpoints win, and what is not a page goes on to the app's static files, which this wraps, then to every jar's
 * META-INF/resources (ClasspathResources), then to the app's single-page roots.
 */
final class Pages implements ResourceHandler {

  /** Set on a request whose answer is a page j2act rendered. */
  private static final String SERVED = Pages.class.getName() + ".served";

  private final J2Act j2Act;
  private final PageResolver resolver;
  /** The app's static files; made when the app adds some only after this was installed. */
  private ResourceHandler files;
  private CompressionStrategy compression;
  private final ClasspathResources resources;

  Pages(J2Act j2Act, PageResolver resolver, ResourceHandler files, ClasspathResources resources) {
    this.j2Act = j2Act;
    this.resolver = resolver;
    this.files = files;
    this.resources = resources;
  }

  static boolean served(Context ctx) {
    return ctx.attribute(SERVED) != null;
  }

  private boolean isPage(Context ctx) {
    return ctx.method() == HandlerType.GET && resolver.resolve(Requests.path(ctx)) != null;
  }

  @Override public void init(CompressionStrategy compressionStrategy) {
    compression = compressionStrategy;
    if (files != null) {
      files.init(compressionStrategy);
    }
  }

  @Override public boolean canHandle(Context ctx) {
    return isPage(ctx) || files != null && files.canHandle(ctx) || resources.canHandle(ctx);
  }

  @Override public boolean handle(Context ctx) {
    if (isPage(ctx)) {
      serve(ctx);
      return true;
    }
    return files != null && files.handle(ctx) || resources.handle(ctx);
  }

  @Override public boolean addStaticFileConfig(StaticFileConfig config) {
    if (files == null) {
      files = new JettyResourceHandler();
      if (compression != null) {
        files.init(compression);
      }
    }
    return files.addStaticFileConfig(config);
  }

  @Override public Set<RouteRole> resourceRouteRoles(Context ctx) {
    if (isPage(ctx) || files == null) {
      return Collections.emptySet();
    }
    return files.resourceRouteRoles(ctx);
  }

  private void serve(Context ctx) {
    String path = Requests.path(ctx);
    String query = ctx.queryString();
    ServeResult result = j2Act.serve(query == null ? path : path + "?" + query, Requests.exchange(ctx));
    ctx.attribute(SERVED, Boolean.TRUE);
    ctx.header("Cache-Control", "no-store");
    for (String cookie : result.setCookies()) {
      ctx.res().addHeader("Set-Cookie", Requests.cookie(ctx, cookie));
    }
    ctx.status(result.status());
    if (result.location() != null) {
      ctx.header("Location", result.location());
      return;
    }
    ctx.contentType("text/html;charset=UTF-8");
    if (!result.streams()) {
      ctx.result(result.html());
      return;
    }
    stream(ctx, result);
  }

  /**
   * A page whose loading(...) boundaries are still loading (ADR 0031): the shell goes out at once, uncompressed so
   * nothing holds it back, and the request stays open asynchronously, without a thread, until the page is complete.
   */
  private static void stream(Context ctx, ServeResult result) {
    // nginx buffers responses by default, which would hold the boundaries back.
    ctx.header("X-Accel-Buffering", "no");
    OutputStream out;
    try {
      out = ctx.res().getOutputStream();
      out.write(result.html().getBytes(StandardCharsets.UTF_8));
      out.flush();
    } catch (IOException e) {
      // The visitor left: the page still streams into the closed response, which ends it.
      out = OutputStream.nullOutputStream();
    }
    OutputStream body = out;
    CompletableFuture<Void> done = new CompletableFuture<>();
    ctx.future(() -> {
      // The page's own stream deadline ends it; Javalin's async timeout is for handlers.
      ctx.req().getAsyncContext().setTimeout(0);
      result.streamTo(new ServeResult.ChunkSink() {
        @Override public void write(String chunk) throws IOException {
          body.write(chunk.getBytes(StandardCharsets.UTF_8));
          body.flush();
        }

        @Override public void end() {
          done.complete(null);
        }
      });
      return done;
    });
  }
}
