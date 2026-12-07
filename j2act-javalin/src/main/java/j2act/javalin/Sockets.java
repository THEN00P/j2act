package j2act.javalin;

import java.net.URI;
import java.util.ArrayDeque;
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
 * One socket per page, bridged to j2act connections. A browser's socket must come from this server's own origin; that
 * is refused before the upgrade (ADR 0008).
 */
final class Sockets {

  static final String PATH = "/_j2act/ws";

  private static final System.Logger LOG = System.getLogger("j2act.javalin");
  private static final String CONNECTION = Sockets.class.getName() + ".connection";

  private Sockets() {
  }

  /** The sockets open now, whose writes the watchdog checks. */
  private static final java.util.Set<JavalinConnection> OPEN = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private static java.util.concurrent.ScheduledExecutorService watchdog;

  /**
   * Checks connection's write in progress every second from now on, so one that stalls past SEND_TIME closes the socket
   * even when nothing more is sent: the page may be waiting for that very message.
   */
  static void watch(JavalinConnection connection) {
    OPEN.add(connection);
    synchronized (Sockets.class) {
      if (watchdog == null) {
        watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
          Thread t = new Thread(r, "j2act-javalin-sockets");
          t.setDaemon(true);
          return t;
        });
        watchdog.scheduleWithFixedDelay(() -> {
          long now = System.currentTimeMillis();
          for (JavalinConnection c : OPEN) {
            c.checkStalled(now);
          }
        }, 1, 1, TimeUnit.SECONDS);
      }
    }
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
        JavalinConnection connection = new JavalinConnection(session);
        ctx.attribute(CONNECTION, connection);
        watch(connection);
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

  /** No Origin header (non-browser clients) passes; a browser's must match Host. */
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
   * Sends without blocking, in the order they are made, one write at a time: Jetty may refuse a send while another is
   * being written (WritePendingException, as with a limit on outgoing frames), so the rest wait here and each write's
   * completion starts the next. A client that does not read its socket is closed, as Spring's adapter does: when a
   * write is still going after SEND_TIME, or what is unsent passes BUFFER chars while something is. One message on its
   * own may be larger. j2act's acknowledgements bound a page's backlog long before that (ADR 0032), and a page whose
   * socket closed gets what it missed when it reconnects.
   */
  static final class JavalinConnection implements Connection {
    static final long SEND_TIME = 10_000;
    static final long BUFFER = 1 << 20;

    private final Session session;
    /** What waits for the write in progress. */
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    /** Chars not yet written: the queue and the write in progress. */
    private long pending;
    /** Whether a write is in progress, and since when; 0 when none is. */
    private long writingSince;
    /** Whether a thread is inside sendText now, so a completion meanwhile leaves the next write to it. */
    private boolean inSend;
    private boolean completedInSend;
    private boolean closed;

    JavalinConnection(Session session) {
      this.session = session;
    }

    /** Closes the socket if a write has been going on for longer than SEND_TIME; forgets it once closed. */
    void checkStalled(long now) {
      synchronized (this) {
        if (!closed && writingSince != 0 && now - writingSince > SEND_TIME) {
          LOG.log(System.Logger.Level.DEBUG, "socket client does not keep up; closing");
          fail("client too slow");
        }
        if (closed || !session.isOpen()) {
          OPEN.remove(this);
        }
      }
    }

    @Override public void send(String message) {
      synchronized (this) {
        if (closed || !session.isOpen()) {
          return;
        }
        long now = System.currentTimeMillis();
        if (writingSince != 0 && (pending + message.length() > BUFFER || now - writingSince > SEND_TIME)) {
          LOG.log(System.Logger.Level.DEBUG, "socket client does not keep up; closing");
          fail("client too slow");
          return;
        }
        pending += message.length();
        if (writingSince != 0) {
          queue.add(message);
          return;
        }
        writingSince = now;
      }
      write(message);
    }

    /**
     * Writes message, then each one that waited while it was written, on this thread for as long as Jetty completes
     * them before sendText returns, so a fast socket never deepens the stack; a later completion goes on in written().
     */
    private void write(String message) {
      String next = message;
      while (next != null) {
        int size = next.length();
        synchronized (this) {
          inSend = true;
          completedInSend = false;
        }
        session.sendText(next, Callback.from(() -> written(size, null), error -> written(size, error)));
        synchronized (this) {
          inSend = false;
          if (!completedInSend) {
            return;
          }
          next = closed ? null : takeNext();
        }
      }
    }

    private void written(int size, Throwable error) {
      String next;
      synchronized (this) {
        pending -= size;
        if (error != null) {
          LOG.log(System.Logger.Level.DEBUG, "socket send failed", error);
          fail("send failed");
          return;
        }
        if (inSend) {
          completedInSend = true;
          return;
        }
        if (closed) {
          return;
        }
        next = takeNext();
      }
      if (next != null) {
        write(next);
      }
    }

    /** The next message to write, or null and no write in progress. Under the lock. */
    private String takeNext() {
      String next = queue.poll();
      writingSince = next == null ? 0 : System.currentTimeMillis();
      return next;
    }

    /**
     * A write failed or the client does not keep up: what waits is dropped and the socket closed. The page reconnects
     * and gets every message it has not acknowledged (ADR 0032). Under the lock.
     */
    private void fail(String reason) {
      if (closed) {
        return;
      }
      closed = true;
      queue.clear();
      pending = 0;
      writingSince = 0;
      session.close(1008, reason, Callback.NOOP);
    }

    @Override public void close() {
      synchronized (this) {
        closed = true;
        queue.clear();
      }
      session.close(1000, null, Callback.NOOP);
    }
  }
}
