package j2act.javalin;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import org.eclipse.jetty.http.MimeTypes;

import io.javalin.http.Context;
import io.javalin.http.HandlerType;

/**
 * Serves every jar's META-INF/resources, as servlet containers and Spring Boot do: j2act's client runtime, and the
 * browser distributions of mvnpm and WebJars jars, which the page names by URL (ADR 0022). Javalin's own static files
 * cannot, since those jars hold no directory entries. Revalidated by Last-Modified and size, as a servlet container's
 * default servlet does.
 */
final class ClasspathResources {

  private static final String ROOT = "META-INF/resources";

  private final ClassLoader loader;

  ClasspathResources(ClassLoader loader) {
    this.loader = loader;
  }

  /** The resource for a GET or HEAD of path, or null: a file only, never a directory, and nothing above the root. */
  URL find(Context ctx) {
    if (ctx.method() != HandlerType.GET && ctx.method() != HandlerType.HEAD) {
      return null;
    }
    String path;
    try {
      path = URLDecoder.decode(Requests.path(ctx).replace("+", "%2B"), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return null;
    }
    if (!path.startsWith("/") || path.endsWith("/") || path.contains("\\") || path.indexOf('\0') >= 0) {
      return null;
    }
    for (String segment : path.substring(1).split("/")) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        return null;
      }
    }
    URL url = loader.getResource(ROOT + path);
    if (url == null || url.getPath().endsWith("/")) {
      return null;
    }
    return url;
  }

  boolean canHandle(Context ctx) {
    return find(ctx) != null;
  }

  boolean handle(Context ctx) {
    URL url = find(ctx);
    if (url == null) {
      return false;
    }
    try {
      URLConnection connection = url.openConnection();
      connection.setUseCaches(false);
      long size = connection.getContentLengthLong();
      long modified = connection.getLastModified();
      try (InputStream in = connection.getInputStream()) {
        // A folder of a class-folder build opens as its listing: not a file.
        if ("file".equals(url.getProtocol()) && new java.io.File(url.toURI()).isDirectory()) {
          return false;
        }
        String etag = "W/\"" + size + "-" + modified + "\"";
        ctx.header("ETag", etag);
        ctx.header("Cache-Control", "no-cache");
        ctx.header("X-Content-Type-Options", "nosniff");
        if (etag.equals(ctx.header("If-None-Match"))) {
          ctx.status(304);
          return true;
        }
        String type = MimeTypes.DEFAULTS.getMimeByExtension(url.getPath());
        ctx.contentType(type == null ? "application/octet-stream" : withCharset(type));
        if (ctx.method() == HandlerType.GET) {
          ctx.result(in.readAllBytes());
        }
        return true;
      }
    } catch (IOException | java.net.URISyntaxException e) {
      return false;
    }
  }

  /** Text goes out as UTF-8, which is what the distributions are. */
  private static String withCharset(String type) {
    boolean text = type.startsWith("text/") || type.equals("application/javascript") || type.equals("application/json")
      || type.equals("image/svg+xml");
    return text && !type.contains("charset") ? type + ";charset=UTF-8" : type;
  }
}
