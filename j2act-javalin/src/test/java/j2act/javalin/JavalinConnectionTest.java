package j2act.javalin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.Test;

/** Sends go out in order without blocking, and a client that does not read is closed as Spring's adapter closes it. */
class JavalinConnectionTest {

  /** A Jetty session that holds every send until told to write it. */
  static final class Held {
    final List<String> sent = new ArrayList<>();
    final List<Callback> callbacks = new ArrayList<>();
    Integer closedWith;
    final Session session = (Session) Proxy.newProxyInstance(Session.class.getClassLoader(), new Class<?>[] {Session.class},
      (proxy, method, args) -> {
        switch (method.getName()) {
          case "sendText":
            sent.add((String) args[0]);
            callbacks.add((Callback) args[1]);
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

    void writeAll() {
      List<Callback> waiting = new ArrayList<>(callbacks);
      callbacks.clear();
      waiting.forEach(Callback::succeed);
    }
  }

  @Test
  void sendsGoOutInOrderWithoutWaitingForTheWrite() {
    Held held = new Held();
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(held.session);
    connection.send("a");
    connection.send("b");
    connection.send("c");
    assertEquals(List.of("a", "b", "c"), held.sent);
    held.writeAll();
    connection.send("d");
    assertEquals(4, held.sent.size());
    assertEquals(null, held.closedWith);
  }

  @Test
  void oneLargeMessageAloneIsFine() {
    Held held = new Held();
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(held.session);
    connection.send("x".repeat((int) Sockets.JavalinConnection.BUFFER * 2));
    assertEquals(null, held.closedWith);
    held.writeAll();
    connection.send("y");
    assertEquals(null, held.closedWith);
  }

  @Test
  void aClientThatDoesNotReadIsClosedOnceItsBacklogPassesTheBuffer() {
    Held held = new Held();
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(held.session);
    String chunk = "x".repeat(100_000);
    for (int i = 0; i < 10; i++) {
      connection.send(chunk);
    }
    assertEquals(null, held.closedWith, "a megabyte waits");
    connection.send(chunk);
    assertEquals(1008, held.closedWith);
    int sent = held.sent.size();
    connection.send("after");
    assertEquals(sent, held.sent.size(), "nothing more goes to a closed client");
  }

  @Test
  void aFailedWriteFreesItsShare() {
    Held held = new Held();
    Sockets.JavalinConnection connection = new Sockets.JavalinConnection(held.session);
    String chunk = "x".repeat(600_000);
    connection.send(chunk);
    held.callbacks.remove(0).fail(new java.io.IOException("gone"));
    connection.send(chunk);
    assertEquals(null, held.closedWith);
    assertFalse(held.sent.isEmpty());
    assertTrue(held.sent.size() == 2);
  }
}
