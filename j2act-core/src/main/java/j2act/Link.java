package j2act;

import j2act.cluster.Node;
import j2act.internal.json.Json;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * One server's link to another (ADR 0037), over one socket, both ways. Before anything else, each end proves it has
 * the cluster's secret, with a keyed hash of a number the other end chose; until then what is to go waits. A message
 * longer than a frame goes in parts.
 */
final class Link {

  private final Peers peers;
  /** The server at the other end; for a link that came in, known once it said hello. */
  volatile Node node;
  final boolean outbound;
  /** Closed for another link to the same server, which stays: its server is not down for it (Peers.authenticated). */
  volatile boolean superseded;
  private volatile Peers.Socket socket;
  volatile boolean authed;
  volatile boolean gone;
  volatile long lastHeard = System.currentTimeMillis();
  private final String nonce = java.util.UUID.randomUUID().toString();
  private String theirNonce;
  private final Deque<String> waiting = new ArrayDeque<>();
  /** Messages coming in parts, by their id. */
  private final Map<String, StringBuilder[]> parts = new HashMap<>();
  /** How many messages may be under way in parts at once on one link. */
  private static final int MAX_PARTIAL = 8;
  private long partIds;

  Link(Peers peers, Node node, boolean outbound) {
    this.peers = peers;
    this.node = node;
    this.outbound = outbound;
  }

  Link over(Peers.Socket socket) {
    this.socket = socket;
    return this;
  }

  /** An outbound link's socket opened: the first word. */
  void hello() {
    write(Json.object("peer", "hello", "node", peers.self.id(), "url", peers.self.url(), "nonce", nonce));
  }

  void send(Map<String, Object> message) {
    StringBuilder b = new StringBuilder();
    Json.write(message, b);
    send(b.toString());
  }

  void send(String text) {
    synchronized (this) {
      if (!authed) {
        if (!gone) {
          waiting.add(text);
        }
        return;
      }
    }
    write(text);
  }

  private void write(String text) {
    Peers.Socket s = socket;
    if (s == null || gone) {
      return;
    }
    int limit = Math.max(1024, peers.engine.maxFrameSize() / 2);
    if (text.length() <= limit) {
      s.send(text);
      return;
    }
    String id;
    synchronized (this) {
      id = Long.toString(++partIds);
    }
    int n = (text.length() + limit - 1) / limit;
    for (int i = 0; i < n; i++) {
      s.send(Json.object("peer", "part", "id", id, "i", String.valueOf(i), "n", String.valueOf(n), "text",
        text.substring(i * limit, Math.min(text.length(), (i + 1) * limit))));
    }
  }

  /** A frame from the other end. Any thread. */
  @SuppressWarnings("unchecked")
  void onText(String text) {
    lastHeard = System.currentTimeMillis();
    Map<String, Object> m;
    try {
      m = (Map<String, Object>) Json.parse(text);
    } catch (RuntimeException e) {
      close();
      return;
    }
    String type = (String) m.get("peer");
    if ("part".equals(type)) {
      if (!authed) {
        // A handshake's messages are small: parts come only from a server that proved it has the secret.
        refused();
        return;
      }
      String whole = assemble(m);
      if (whole != null) {
        onText(whole);
      }
      return;
    }
    if (!authed) {
      handshake(type, m);
      return;
    }
    try {
      peers.dispatch(this, m);
    } catch (RuntimeException e) {
      peers.engine.log(System.Logger.Level.WARNING, "a message from " + node + " failed", e);
    }
  }

  private synchronized String assemble(Map<String, Object> m) {
    String id = (String) m.get("id");
    int n;
    int i;
    try {
      n = Integer.parseInt((String) m.get("n"));
      i = Integer.parseInt((String) m.get("i"));
    } catch (RuntimeException e) {
      close();
      return null;
    }
    // A server sends one long message at a time per link, in order: a few under way at once is already more than that.
    if (id == null || n > 10_000 || i < 0 || i >= n || !(m.get("text") instanceof String)
        || !parts.containsKey(id) && parts.size() >= MAX_PARTIAL) {
      close();
      return null;
    }
    StringBuilder[] got = parts.computeIfAbsent(id, k -> new StringBuilder[n]);
    if (got.length != n) {
      close();
      return null;
    }
    got[i] = new StringBuilder((String) m.get("text"));
    for (StringBuilder part : got) {
      if (part == null) {
        return null;
      }
    }
    parts.remove(id);
    StringBuilder whole = new StringBuilder();
    for (StringBuilder part : got) {
      whole.append(part);
    }
    return whole.toString();
  }

  /**
   * Each end proves it has the secret with a keyed hash of what it answers as, the welcome or the proof, both ends'
   * nonces in their order and its own id: a hash one end gives can never stand for another, nor on another link.
   */
  private void handshake(String type, Map<String, Object> m) {
    if (!outbound && "hello".equals(type) && theirNonce == null) {
      String nodeId = (String) m.get("node");
      theirNonce = (String) m.get("nonce");
      if (nodeId == null || theirNonce == null) {
        refused();
        return;
      }
      node = new Node(nodeId, (String) m.get("url"));
      write(Json.object("peer", "welcome", "node", peers.self.id(), "url", peers.self.url(), "nonce", nonce,
        "proof", proof("welcome", theirNonce, nonce, peers.self.id())));
    } else if (outbound && "welcome".equals(type) && theirNonce == null) {
      String id = (String) m.get("node");
      String theirs = (String) m.get("nonce");
      if (id == null || theirs == null || !java.security.MessageDigest.isEqual(
          proof("welcome", nonce, theirs, id).getBytes(StandardCharsets.UTF_8),
          String.valueOf(m.get("proof")).getBytes(StandardCharsets.UTF_8))) {
        refused();
        return;
      }
      theirNonce = theirs;
      node = new Node(id, node.url());
      write(Json.object("peer", "proof", "proof", proof("proof", nonce, theirNonce, peers.self.id())));
      opened();
      peers.authenticated(this);
    } else if (!outbound && "proof".equals(type) && theirNonce != null) {
      if (!java.security.MessageDigest.isEqual(
          proof("proof", theirNonce, nonce, node.id()).getBytes(StandardCharsets.UTF_8),
          String.valueOf(m.get("proof")).getBytes(StandardCharsets.UTF_8))) {
        refused();
        return;
      }
      opened();
      peers.authenticated(this);
    } else {
      refused();
    }
  }

  private void opened() {
    Deque<String> queued;
    synchronized (this) {
      authed = true;
      queued = new ArrayDeque<>(waiting);
      waiting.clear();
    }
    for (String text : queued) {
      write(text);
    }
  }

  private void refused() {
    peers.engine.log(System.Logger.Level.WARNING, "a server at " + node + " did not prove it has the cluster's secret;"
      + " the link is closed (ADR 0037)", null);
    close();
  }

  /**
   * A keyed hash, with the cluster's secret, of what is proved, the nonce of the end that connected, that of the end
   * that answered, and who proves it.
   */
  private String proof(String role, String connecting, String answering, String who) {
    try {
      javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
      mac.init(new javax.crypto.spec.SecretKeySpec(peers.cluster.secret().getBytes(StandardCharsets.UTF_8),
        "HmacSHA256"));
      byte[] out = mac.doFinal((role + "|" + connecting + "|" + answering + "|" + who).getBytes(StandardCharsets.UTF_8));
      return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(out);
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  void close() {
    Peers.Socket s = socket;
    closed();
    if (s != null) {
      try {
        s.close();
      } catch (RuntimeException e) {
        // already closed
      }
    }
  }

  /** The socket ended. Any thread. */
  void closed() {
    synchronized (this) {
      if (gone) {
        return;
      }
      gone = true;
      authed = false;
      waiting.clear();
    }
    peers.lost(this);
  }
}
