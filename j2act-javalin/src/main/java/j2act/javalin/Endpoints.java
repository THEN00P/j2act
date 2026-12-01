package j2act.javalin;

import java.io.IOException;

import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;

import j2act.Asset;
import j2act.ChunkResult;
import j2act.DownloadStream;
import j2act.J2Act;

/**
 * The fixed endpoints under /_j2act: client modules (ADR 0022), downloads (ADR 0012), the browser cookie (ADR 0030)
 * and upload chunks (ADR 0006). The client runtime is one of the jars' META-INF/resources (ClasspathResources).
 */
final class Endpoints {

  private Endpoints() {
  }

  static void register(RoutesConfig routes, J2Act j2Act) {
    routes.get(J2Act.MODULE_PATH + "<path>", ctx -> module(j2Act, rest(ctx, J2Act.MODULE_PATH), ctx));
    routes.get(J2Act.DOWNLOAD_PATH + "<token>", ctx -> download(j2Act, rest(ctx, J2Act.DOWNLOAD_PATH), ctx));
    routes.get(J2Act.BROWSER_PATH + "<token>", ctx -> browserCookie(j2Act, rest(ctx, J2Act.BROWSER_PATH), ctx));
    routes.post(J2Act.UPLOAD_PATH + "<token>", ctx -> chunk(j2Act, rest(ctx, J2Act.UPLOAD_PATH), ctx));
  }

  /** What follows the prefix, as the client sent it, as the servlet adapters take it. */
  private static String rest(Context ctx, String prefix) {
    return Requests.path(ctx).substring(prefix.length());
  }

  /** A client module; its URL carries a content hash, so it is cached for good. */
  static void module(J2Act j2Act, String path, Context ctx) {
    Asset module = j2Act.module(path);
    if (module == null) {
      ctx.status(404);
      return;
    }
    ctx.contentType(module.contentType());
    ctx.header("Cache-Control", "public, max-age=31536000, immutable");
    ctx.header("X-Content-Type-Options", "nosniff");
    ctx.result(module.bytes());
  }

  /** Streams a claimed download into the response; 404 for a bad or used token. */
  static void download(J2Act j2Act, String token, Context ctx) throws IOException {
    DownloadStream download = j2Act.claimDownload(token, Requests.exchange(ctx));
    ctx.header("Cache-Control", "no-store");
    if (download == null) {
      ctx.status(404);
      return;
    }
    ctx.contentType(download.contentType());
    ctx.header("Content-Disposition", download.contentDisposition());
    ctx.header("X-Content-Type-Options", "nosniff");
    download.writeTo(ctx.outputStream());
  }

  /** Sets the browser cookie a page was offered over its socket; 404 for a bad or used token. */
  static void browserCookie(J2Act j2Act, String token, Context ctx) {
    String cookie = j2Act.claimBrowserCookie(token);
    ctx.header("Cache-Control", "no-store");
    if (cookie == null) {
      ctx.status(404);
      return;
    }
    ctx.res().addHeader("Set-Cookie", Requests.cookie(ctx, cookie));
    ctx.status(204);
  }

  /** Appends one upload chunk from the request body; the answer tells the client where to resume. */
  static void chunk(J2Act j2Act, String token, Context ctx) throws IOException {
    long offset;
    try {
      offset = Long.parseLong(ctx.queryParam("o"));
    } catch (NumberFormatException e) {
      ctx.status(400);
      return;
    }
    // Straight from the request: Javalin's request size limit is for bodies it reads into memory.
    ChunkResult result = j2Act.acceptChunk(token, offset, ctx.req().getInputStream(), Requests.exchange(ctx));
    ctx.header("Cache-Control", "no-store");
    ctx.status(result.status());
    ctx.contentType("application/json");
    ctx.result(result.json());
  }
}
