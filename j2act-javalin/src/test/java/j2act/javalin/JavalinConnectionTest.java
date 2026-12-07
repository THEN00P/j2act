package j2act.javalin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.channels.WritePendingException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.Test;

/**
 * Sends go out in order, one write at a time, without blocking the sender; a client that does not read is closed as
 * Spring's adapter closes it.
 */
class JavalinConnectionTest {

  /** A Jetty session that refuses a second write while one is in progress, as Jetty may. */
  static final class Strict {
    final List<String> sent = new ArrayList<>();
    final List<Callback> inProgress = new ArrayList<>();
    /** Completes each write before sendText returns, as Jetty does when the socket takes it at once. */
    final boolean inline;
    int overlapping;
    Integer closedWith;
    final Session session;

    Strict(boolean inline) {
      this.inline = inline;
      this.session = (Session) Proxy.newProxyInstance(Session.class.getClassLoader(), new Class<?>[] {Session.class},
        (proxy, method, args) -> {
          switch (method.getName()) {
            case "sendText":
              synchronized (this) {
                if (!inProgress.isEmpty()) {
                  overlapping++;
                  throw new WritePendingException();
                }
                sent.add((String) args[0]);
              }
              if (this.inline) {
                ((Callback) args[1]).succeed();
              } else {
                synchronized (this) {
                  inProgress.add((Callback) args[1]);
                }
              }
              return null;
            case "isOpen":
              return closedWith == null;
            case "close":
              closedWith = args == null ? 1000 : (Integer) args[0];
              return null;
            case "hashCode":
              return System.identityHashCode(proxy);
            case "equals":
              return proxy == args[0];
            default:
              throw new UnsupportedOperationException(method.getName());
          }
        });
    }

    /** Finishes the write in progress, which starts the next. */
    void finish() {
      Callback callback;
      synchronized (this) {
        callback = inProgress.remove(0);
      }
      callback.succeed();
    }

    void fail() {
      Callback callback;
      synchronized (this) {
        callback = inProgress.remove(0);
      }
      callback.fail(new java.io.IOException("gone"));
    }
  }

  @Test
  void oneWriteAtATimeInTheOrderTheyWereSent() {
    Strict jetty = new Strict(false);
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(jetty.session);
    connection.send("a");
    connection.send("b");
    connection.send("c");
    assertEquals(List.of("a"), jetty.sent, "b and c wait for a's write");
    jetty.finish();
    assertEquals(List.of("a", "b"), jetty.sent);
    jetty.finish();
    jetty.finish();
    assertEquals(List.of("a", "b", "c"), jetty.sent);
    connection.send("d");
    assertEquals(List.of("a", "b", "c", "d"), jetty.sent, "with nothing in progress a send writes at once");
    assertEquals(0, jetty.overlapping);
    assertNull(jetty.closedWith);
  }

  @Test
  void writesThatCompleteAtOnceDoNotDeepenTheStack() {
    Strict jetty = new Strict(true);
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(jetty.session);
    for (int i = 0; i < 100_000; i++) {
      connection.send("m" + i);
    }
    assertEquals(100_000, jetty.sent.size());
    assertEquals("m99999", jetty.sent.get(99_999));
    assertEquals(0, jetty.overlapping);
  }

  @Test
  void sendersOnManyThreadsNeverOverlapAWrite() throws Exception {
    Strict jetty = new Strict(false);
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(jetty.session);
    ExecutorService senders = Executors.newFixedThreadPool(8);
    ExecutorService writer = Executors.newSingleThreadExecutor();
    for (int i = 0; i < 2000; i++) {
      int n = i;
      senders.execute(() -> connection.send("m" + n));
      writer.execute(() -> {
        boolean any;
        synchronized (jetty) {
          any = !jetty.inProgress.isEmpty();
        }
        if (any) {
          jetty.finish();
        }
      });
    }
    senders.shutdown();
    assertTrue(senders.awaitTermination(10, TimeUnit.SECONDS));
    writer.shutdown();
    assertTrue(writer.awaitTermination(10, TimeUnit.SECONDS));
    while (true) {
      synchronized (jetty) {
        if (jetty.inProgress.isEmpty()) {
          break;
        }
      }
      jetty.finish();
    }
    assertEquals(0, jetty.overlapping);
    assertEquals(2000, jetty.sent.size(), "every message is written once");
    assertEquals(2000, jetty.sent.stream().distinct().count());
  }

  @Test
  void oneLargeMessageAloneIsFine() {
    Strict jetty = new Strict(false);
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(jetty.session);
    connection.send("x".repeat((int) Sockets.JavalinConnection.BUFFER * 2));
    assertNull(jetty.closedWith);
    jetty.finish();
    connection.send("y");
    assertNull(jetty.closedWith);
  }

  @Test
  void aClientThatDoesNotReadIsClosedOnceItsBacklogPassesTheBuffer() {
    Strict jetty = new Strict(false);
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(jetty.session);
    String chunk = "x".repeat(100_000);
    for (int i = 0; i < 10; i++) {
      connection.send(chunk);
    }
    assertNull(jetty.closedWith, "a megabyte waits");
    connection.send(chunk);
    assertEquals(1008, jetty.closedWith);
    connection.send("after");
    assertEquals(1, jetty.sent.size(), "nothing more goes to a closed client");
  }

  @Test
  void aFailedWriteClosesTheSocketAndDropsWhatWaited() {
    Strict jetty = new Strict(false);
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(jetty.session);
    connection.send("a");
    connection.send("b");
    jetty.fail();
    assertEquals(1008, jetty.closedWith, "the page reconnects and gets what it has not acknowledged");
    assertEquals(List.of("a"), jetty.sent);
  }

  /** A write that stalls past SEND_TIME closes the socket without another send: the page may wait for that message. */
  @Test
  void aStalledWriteClosesTheSocketWithNothingMoreSent() {
    Strict jetty = new Strict(false);
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(jetty.session);
    connection.send("last");
    long start = System.currentTimeMillis();
    connection.checkStalled(start + Sockets.JavalinConnection.SEND_TIME / 2);
    assertNull(jetty.closedWith, "still in time");
    connection.checkStalled(start + Sockets.JavalinConnection.SEND_TIME + 1_000);
    assertEquals(1008, jetty.closedWith);
  }

  /** If-None-Match matches any of its tags, weakly, or "*". */
  @Test
  void ifNoneMatchTakesAnyOfItsTagsOrAStar() {
    String etag = "W/\"12-34\"";
    assertTrue(ClasspathResources.matches(etag, etag));
    assertTrue(ClasspathResources.matches("*", etag));
    assertTrue(ClasspathResources.matches("\"other\", W/\"12-34\"", etag));
    assertTrue(ClasspathResources.matches("\"12-34\"", etag), "compared weakly");
    assertTrue(!ClasspathResources.matches("\"other\"", etag));
    assertTrue(!ClasspathResources.matches(null, etag));
  }
}
