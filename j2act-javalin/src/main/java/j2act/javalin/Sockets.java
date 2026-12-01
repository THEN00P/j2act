package j2act.javalin;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;

import io.javalin.config.RoutesConfig;
import io.javalin.http.ForbiddenResponse;
import io.javalin.websocket.WsContext;

import j2act.Connection;
import j2act.J2Act;

/**
 * One socket per page (and per server of a cluster talking to this one, ADR 0037), bridged to j2act connections. A
 * browser's socket must come from this server's own origin; that is refused before the upgrade (ADR 0008).
 */
final class Sockets {

  static final String PATH = "/_j2act/ws";

  private static final System.Logger LOG = System.getLogger("j2act.javalin");
  private static final String CONNECTION = Sockets.class.getName() + ".connection";

  private Sockets() {
  }

  static void register(RoutesConfig routes, J2Act j2Act) {
    routes.wsBeforeUpgrade(PATH, ctx -> {
      if (!sameOrigin(ctx.header("Origin"), ctx.header("Host"))) {
        throw new ForbiddenResponse("cross-origin socket refused");
      }
    });
    routes.ws(PATH, ws -> {
      ws.onConnect(ctx -> {
        Session session = ctx.session;
        // Jetty holds a whole message before Javalin hands it on, so its limits are j2act's, in UTF-8 bytes;
        // j2act then checks the message's length in chars, as on the other servers.
        long bytes = (long) j2Act.maxFrameSize() * 3 + 3;
        session.setMaxTextMessageSize(bytes);
        session.setMaxFrameSize(bytes);
        // Jetty closes a socket idle for its idle timeout; pings keep a page that is only looked at open,
        // and a peer that is gone is still noticed within it.
        Duration idle = session.getIdleTimeout();
        if (idle != null && !idle.isZero() && !idle.isNegative()) {
          ctx.enableAutomaticPings(Math.max(1000, idle.toMillis() / 2), TimeUnit.MILLISECONDS);
        }
        ctx.attribute(CONNECTION, new JavalinConnection(session));
      });
      ws.onMessage(ctx -> {
        JavalinConnection connection = ctx.attribute(CONNECTION);
        if (connection != null) {
          j2Act.onMessage(connection, ctx.message());
        }
      });
      ws.onClose(ctx -> {
        ctx.disableAutomaticPings();
        JavalinConnection connection = ctx.attribute(CONNECTION);
        if (connection != null) {
          j2Act.onClose(connection);
        }
      });
      ws.onError(ctx -> {
        ctx.disableAutomaticPings();
        LOG.log(System.Logger.Level.DEBUG, "socket error", ctx.error());
      });
    });
  }

  /** No Origin header (non-browser clients, such as a cluster's other servers) passes; a browser's must match Host. */
  static boolean sameOrigin(String origin, String host) {
    if (origin == null) {
      return true;
    }
    try {
      URI uri = URI.create(origin);
      if (uri.getHost() == null) {
        return false;
      }
      String authority = uri.getPort() < 0 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
      return host != null && host.equalsIgnoreCase(authority);
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /**
   * Sends without blocking, in the order they are made. A client that does not read its socket is closed, as Spring's
   * adapter does: when a send is still going after SEND_TIME, or what is unsent passes BUFFER chars while something
   * is. One message on its own may be larger. j2act's
   * acknowledgements bound a page's backlog long before that (ADR 0032).
   */
  static final class JavalinConnection implements Connection {
    static final long SEND_TIME = 10_000;
    static final long BUFFER = 1 << 20;

    private final Session session;
    /** Chars handed to Jetty and not yet written, the one being written included. */
    private long pending;
    /** When the send being written began, or since the last one finished; 0 with nothing pending. */
    private long writingSince;
    private boolean closed;

    JavalinConnection(Session session) {
      this.session = session;
    }

    @Override public void send(String message) {
      synchronized (this) {
        if (closed || !session.isOpen()) {
          return;
        }
        long now = System.currentTimeMillis();
        if (pending > 0 && (pending + message.length() > BUFFER || now - writingSince > SEND_TIME)) {
          LOG.log(System.Logger.Level.DEBUG, "socket client does not keep up; closing");
          closed = true;
          session.close(1008, "client too slow", Callback.NOOP);
          return;
        }
        if (pending == 0) {
          writingSince = now;
        }
        pending += message.length();
        int size = message.length();
        session.sendText(message, Callback.from(() -> written(size), error -> {
          written(size);
          LOG.log(System.Logger.Level.DEBUG, "socket send failed", error);
        }));
      }
    }

    private synchronized void written(int size) {
      pending -= size;
      writingSince = System.currentTimeMillis();
      if (pending <= 0) {
        pending = 0;
        writingSince = 0;
      }
    }

    @Override public void close() {
      synchronized (this) {
        closed = true;
      }
      session.close(1000, null, Callback.NOOP);
    }
  }
}
