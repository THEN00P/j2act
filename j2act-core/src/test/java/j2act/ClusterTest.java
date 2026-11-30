package j2act;

import static j2act.Reactive.action;
import static j2act.Reactive.createSignal;
import static j2act.Reactive.createStore;
import static j2act.Reactive.onStore;
import static j2act.Reactive.useSharedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import j2act.cluster.Cluster;
import j2act.cluster.Node;
import j2act.cluster.StaticDiscovery;
import j2act.internal.json.Json;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** ADR 0037: two servers share a store; the one holding it applies everyone's writes, the other's pages follow. */
class ClusterTest {

  /** Servers reached in memory: what one sends arrives at the other's onMessage, in order. */
  static final class Wires implements Peers.Transport {
    final Map<String, J2Act> engines = new ConcurrentHashMap<>();
    final ExecutorService pool = Executors.newCachedThreadPool();
    /** Servers cut off, as by a crash: nothing they send arrives, and nothing reaches them. */
    final java.util.Set<String> cut = ConcurrentHashMap.newKeySet();
    /** While set, frames wait for it on their way, in order: what both ends send meanwhile crosses. */
    volatile java.util.concurrent.CountDownLatch hold;
    /** What a frame to a server becomes on its way, as a test has it: unchanged unless set. */
    volatile java.util.function.BinaryOperator<String> rewrite = (to, frame) -> frame;

    @Override public void connect(Peers peers, Node node, Link link) {
      String from = peers.self.url();
      J2Act target = engines.get(node.url());
      if (target == null) {
        link.closed();
        return;
      }
      Peers.Pipe toLink = new Peers.Pipe(pool);
      Peers.Pipe toTarget = new Peers.Pipe(pool);
      Connection back = new Connection() {
        @Override public void send(String message) {
          if (!cut.contains(from) && !cut.contains(node.url())) {
            java.util.concurrent.CountDownLatch h = hold;
            toLink.run(() -> {
              awaitHold(h);
              link.onText(message);
            });
          }
        }

        @Override public void close() {
          toLink.run(link::closed);
        }
      };
      link.over(new Peers.Socket() {
        @Override public void send(String frame) {
          if (!cut.contains(from) && !cut.contains(node.url())) {
            String arriving = rewrite.apply(node.url(), frame);
            java.util.concurrent.CountDownLatch h = hold;
            toTarget.run(() -> {
              awaitHold(h);
              target.onMessage(back, arriving);
            });
          }
        }

        @Override public void close() {
          toTarget.run(() -> target.onClose(back));
        }
      });
      link.hello();
    }

    private static void awaitHold(java.util.concurrent.CountDownLatch h) {
      if (h != null) {
        try {
          h.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  public static class Message {
    private long id;
    private String text;

    Message() {
    }

    Message(long id, String text) {
      this.id = id;
      this.text = text;
    }

    public long getId() {
      return id;
    }

    public String getText() {
      return text;
    }
  }

  @SharedScoped
  public static class Room extends Store {
    /** While set, the room made this many-th waits for it to open, as one whose making takes a while. */
    static volatile java.util.concurrent.CountDownLatch making;
    static volatile int waitAt;
    static final java.util.concurrent.atomic.AtomicInteger made = new java.util.concurrent.atomic.AtomicInteger();

    public Room() {
      java.util.concurrent.CountDownLatch m = making;
      if (m != null && made.incrementAndGet() == waitAt) {
        try {
          m.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }

    /** A value a lambda captures in a test. */
    static final class Lambda {
      final int step = 2;
    }

    final Stored<List<Message>> messages = createStore(new ArrayList<>());
    final Signal<Integer> posts = createSignal(0);

    /** A write that throws where the room is: its code is the store's, so the holder runs it. */
    static Reactive.OnStore<Room> failing() {
      return r -> {
        throw new IllegalStateException("this write fails on purpose");
      };
    }

    void post(String text) {
      posts.update(n -> n + 1);
      messages.update(list -> list.add(new Message(list.size() + 1, text)));
    }

    /** A domain method: what it reads and writes, it does on the holder. */
    void postUnlessClosed(String text) {
      onStore(this, room -> {
        if (room.posts.get() < 100) {
          room.post(text);
        }
      });
    }
  }

  static final class RoomPage extends LiveComponent {
    @Override protected View setup() {
      Room room = useSharedStore(Room.class, "lobby");
      var said = action((String text) -> room.post(text));
      return () -> T.page("r", T.div(
        T.span("messages:" + room.messages.get().stream().map(Message::getText).collect(Collectors.joining(","))
          + ";posts:" + room.posts.get() + ";"),
        T.input().withId("post").onChange(e -> room.post(e.value())),
        T.input().withId("say").onChange(e -> said.run(e.value())),
        T.input().withId("domain").onChange(e -> room.postUnlessClosed(e.value()))));
    }
  }

  private Wires wires;
  private Peers.Transport before;

  @BeforeEach void wire() {
    before = Peers.transport;
    wires = new Wires();
    Peers.transport = wires;
  }

  @AfterEach void unwire() {
    Peers.transport = before;
    wires.pool.shutdownNow();
  }

  private Harness server(String url) {
    return server(url, "a shared secret for tests");
  }

  private Harness server(String url, String secret) {
    return server(url, c -> c.secret(secret));
  }

  /** A server of a and b, with the test's own settings of its cluster on top. */
  private Harness server(String url, java.util.function.Consumer<Cluster.Builder> settings) {
    return server(url, settings, RoomPage::new);
  }

  /** The same, serving page. */
  private Harness server(String url, java.util.function.Consumer<Cluster.Builder> settings,
      java.util.function.Supplier<LiveComponent> page) {
    Cluster.Builder cluster = Cluster.builder()
      .self(url)
      .discovery(new StaticDiscovery("http://a", "http://b"))
      .secret("a shared secret for tests")
      .term(Duration.ofSeconds(2));
    settings.accept(cluster);
    Harness h = new Harness(page, b -> b
      .withReconnectGrace(Duration.ofMillis(300))
      .withJson(new FieldJson())
      .withCluster(cluster.build()));
    wires.engines.put(url, h.engine);
    return h;
  }

  /** Leases kept in memory, as one database would keep them for every server, whose renewals fail when told to. */
  static final class FlakyLeases implements j2act.cluster.SharedLeases {
    private final Map<String, Lease> leases = new java.util.HashMap<>();
    final java.util.concurrent.atomic.AtomicInteger failRenewals = new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicInteger renewals = new java.util.concurrent.atomic.AtomicInteger();

    @Override public synchronized Lease acquire(String store, Node candidate, Duration term) {
      long now = System.currentTimeMillis();
      Lease current = leases.get(store);
      if (current != null && current.expiresAt > now) {
        return current;
      }
      Lease next = new Lease(store, candidate, current == null ? 1 : current.epoch + 1, now + term.toMillis());
      leases.put(store, next);
      return next;
    }

    /** While set, a renewal waits for it, as a call that hangs would. */
    volatile java.util.concurrent.CountDownLatch hang;

    /** While set, a renewal is refused, as when another server took the lease. */
    volatile boolean refuse;

    @Override public boolean renew(Lease lease, Duration term) {
      if (refuse) {
        return false;
      }
      java.util.concurrent.CountDownLatch h = hang;
      if (h != null) {
        try {
          h.await(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return renewNow(lease, term);
    }

    private synchronized boolean renewNow(Lease lease, Duration term) {
      renewals.incrementAndGet();
      if (failRenewals.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        throw new IllegalStateException("the database blinked");
      }
      Lease current = leases.get(lease.store);
      if (current == null || current.epoch != lease.epoch || !current.holder.equals(lease.holder)) {
        return false;
      }
      leases.put(lease.store, new Lease(lease.store, lease.holder, lease.epoch,
        System.currentTimeMillis() + term.toMillis()));
      return true;
    }

    /** While set, a release waits for it, as a database that answers late would. */
    volatile java.util.concurrent.CountDownLatch slowRelease;

    @Override public void release(Lease lease) {
      java.util.concurrent.CountDownLatch slow = slowRelease;
      if (slow != null) {
        try {
          slow.await(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      releaseNow(lease);
    }

    private synchronized void releaseNow(Lease lease) {
      Lease current = leases.get(lease.store);
      if (current != null && current.epoch == lease.epoch) {
        leases.remove(lease.store);
      }
    }

    @Override public synchronized Lease handOver(Lease lease, Node to, Duration term) {
      Lease current = leases.get(lease.store);
      if (current == null || current.epoch != lease.epoch || !current.holder.equals(lease.holder)) {
        return null;
      }
      Lease next = new Lease(lease.store, to, lease.epoch + 1, System.currentTimeMillis() + term.toMillis());
      leases.put(lease.store, next);
      return next;
    }
  }

  /** A renewal that fails, as on a database's blip, is tried again while the term lasts: the store stays as it is. */
  @Test
  void aRenewalThatFailsWhileTheTermLastsKeepsTheStore() {
    FlakyLeases leases = new FlakyLeases();
    try (Harness a = server("http://a", c -> c.leases(leases))) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      type(alice, "post", "kept");
      String id = a.engine.sharedId(Room.class, "lobby");
      Remote.Owned held = a.engine.peers.remote.owned(id);
      assertNotNull(held);
      leases.failRenewals.set(2);
      int before = leases.renewals.get();
      Harness.eventually(() -> leases.renewals.get() >= before + 4, "renewed again after the failures");
      assertTrue(a.engine.peers.remote.owned(id) == held, "the store is still the one it was");
      Room room = a.engine.sharedStore(Room.class, "lobby");
      assertEquals("kept", room.messages.get().get(0).getText());
    }
  }

  /**
   * A renewal that hangs past the lease's term ends the store here when the term runs out, not when the call returns:
   * from then on another server may hold it, and two holders must never write at once.
   */
  @Test
  void aStoreEndsWhenItsTermRunsOutWhateverTheRenewalDoes() {
    FlakyLeases leases = new FlakyLeases();
    java.util.concurrent.CountDownLatch hang = new java.util.concurrent.CountDownLatch(1);
    try (Harness a = server("http://a", c -> c.leases(leases))) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      type(alice, "post", "one");
      String id = a.engine.sharedId(Room.class, "lobby");
      assertNotNull(a.engine.peers.remote.owned(id));
      leases.hang = hang;
      long from = System.currentTimeMillis();
      Harness.eventually(() -> a.engine.peers.remote.owned(id) == null, "the store ended here");
      long took = System.currentTimeMillis() - from;
      assertTrue(took < 2_500, "it ended within its term of 2 s, after " + took + " ms");
    } finally {
      hang.countDown();
    }
  }

  /** A batch's answer is kept while its sender may send it again, however many batches come meanwhile. */
  @Test
  void aBatchIsRememberedForLongerThanItsSenderTriesHoweverManyCome() {
    Remote.Recent recent = new Remote.Recent(60_000);
    java.util.concurrent.CompletableFuture<Map<String, Object>> first = new java.util.concurrent.CompletableFuture<>();
    assertTrue(recent.putIfAbsent("first", first) == null);
    for (int i = 0; i < 20_000; i++) {
      recent.putIfAbsent("b" + i, java.util.concurrent.CompletableFuture.completedFuture(Map.of()));
    }
    first.complete(Map.of("ok", true));
    assertTrue(recent.putIfAbsent("first", new java.util.concurrent.CompletableFuture<>()) == first,
      "the first batch, sent again, is answered as it was");
    // And one answered longer ago than any sender tries goes.
    Remote.Recent brief = new Remote.Recent(50);
    brief.putIfAbsent("old", java.util.concurrent.CompletableFuture.completedFuture(Map.of()));
    Harness.eventually(() -> {
      brief.putIfAbsent("tick" + System.nanoTime(), java.util.concurrent.CompletableFuture.completedFuture(Map.of()));
      return brief.putIfAbsent("old", java.util.concurrent.CompletableFuture.completedFuture(Map.of())) == null;
    }, "an old answer goes");
  }

  /**
   * A store that moves is given only to a server that took it: one that refuses it, as one without its class would,
   * gives the lease back, and the next server takes it with its values.
   */
  @Test
  void aServerThatRefusesAStoreThatMovesDoesNotKeepItsLease() {
    FlakyLeases leases = new FlakyLeases();
    java.util.function.Consumer<Cluster.Builder> three = c -> c.leases(leases)
      .discovery(new StaticDiscovery("http://a", "http://b", "http://c"));
    Harness a = server("http://a", three);
    try (Harness b = server("http://b", three); Harness c = server("http://c", three)) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      type(alice, "post", "before");
      String id = a.engine.sharedId(Room.class, "lobby");
      assertNotNull(a.engine.peers.remote.owned(id), "A holds it");
      // The first server it goes to cannot make it: the class it names is not one it has.
      java.util.concurrent.atomic.AtomicReference<String> refusing = new java.util.concurrent.atomic.AtomicReference<>();
      wires.rewrite = (to, frame) -> frame.contains("\"peer\":\"take\"") && refusing.compareAndSet(null, to)
        ? frame.replace(Room.class.getName(), "j2act.NoSuchRoom") : frame;
      a.close();
      assertNotNull(refusing.get(), "a take was refused");
      Harness taking = refusing.get().equals("http://b") ? c : b;
      Harness refused = taking == b ? c : b;
      assertNotNull(taking.engine.peers.remote.owned(id), "the next server holds it");
      assertTrue(refused.engine.peers.remote.owned(id) == null, "the one that refused it holds nothing");
      Room room = taking.engine.sharedStore(Room.class, "lobby");
      assertEquals("before", room.messages.get().get(0).getText());
    } finally {
      a.close();
    }
  }

  private static int ids;

  private static void type(BrowserStoreTest.Page page, String field, String value) {
    String id = "t" + (++ids);
    int from = page.conn.size();
    page.engine.onMessage(page.conn, Json.object("type", "event", "id", id, "handler",
      Harness.handlerOn(page.html, "change", field), "value", value));
    page.conn.await(from, m -> "ack".equals(m.get("type")) && id.equals(m.get("id")));
  }

  @Test
  void pagesOnTwoServersShareAStoreOneOfThemHolds() {
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      assertTrue(alice.html.contains("messages:;posts:0;"), alice.html);
      assertTrue(bob.html.contains("messages:;posts:0;"), bob.html);
      SharedHub onA = a.engine.shared.values().iterator().next();
      SharedHub onB = b.engine.shared.values().iterator().next();
      assertTrue((onA.stub == null) != (onB.stub == null), "one server holds it, the other has a stub");

      int fromBob = bob.conn.size();
      type(alice, "post", "hi");
      bob.awaitPatch(fromBob, "messages:hi;posts:1;");
      int fromAlice = alice.conn.size();
      type(bob, "post", "hello");
      alice.awaitPatch(fromAlice, "messages:hi,hello;posts:2;");
    }
  }

  /**
   * ADR 0037: the holder sends what changed in each revision, and the other server applies it to its snapshot and its
   * copy, so its copy writes only what changed, as a page's copy does, and its pages get small changes too.
   */
  @Test
  void revisionsCrossServersAsWhatChanged() {
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      SharedHub onA = a.engine.shared.values().iterator().next();
      SharedHub onB = b.engine.shared.values().iterator().next();
      SharedHub stubbed = onA.stub != null ? onA : onB;
      BrowserStoreTest.Page reader = stubbed == onA ? alice : bob;
      BrowserStoreTest.Page writer = stubbed == onA ? bob : alice;
      StringBuilder want = new StringBuilder();
      for (int i = 1; i <= 25; i++) {
        int from = reader.conn.size();
        type(writer, "post", "m" + i);
        want.append(i == 1 ? "" : ",").append("m").append(i);
        reader.awaitPatch(from, "messages:" + want + ";posts:" + i + ";");
      }
      StubStoreCell copy = null;
      for (Stub.Stubbed cell : stubbed.stub.cells.values()) {
        if (cell instanceof StubStoreCell) {
          copy = (StubStoreCell) cell;
        }
      }
      assertNotNull(copy);
      StubStoreCell has = copy;
      int[] counts = new int[2];
      stubbed.hub.host.hop(() -> {
        counts[0] = has.copying.applied;
        counts[1] = has.copying.reconciled;
      });
      assertTrue(counts[0] >= 20 && counts[1] <= 3, counts[0] + " applied, " + counts[1] + " reconciled");
    }
  }

  @Test
  void anActionsWritesEndItWhenTheHolderHasThem() {
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      int fromAlice = alice.conn.size();
      int fromBob = bob.conn.size();
      type(bob, "say", "from an action");
      bob.awaitPatch(fromBob, "messages:from an action;posts:1;");
      alice.awaitPatch(fromAlice, "messages:from an action;posts:1;");
    }
  }

  @Test
  void aDomainMethodRunsOnTheHolder() {
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      int fromAlice = alice.conn.size();
      type(bob, "domain", "checked");
      type(alice, "domain", "here");
      alice.awaitPatch(fromAlice, "posts:2;");
      Room room = a.engine.sharedStore(Room.class, "lobby");
      Harness.eventually(() -> room.messages.get().size() == 2, "both landed");
    }
  }

  @Test
  void aLambdaThatCapturesWhatCannotTravelFailsWhereItIsWritten() {
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      J2Act stubbed = a.engine.shared.values().iterator().next().stub != null ? a.engine : b.engine;
      Room room = stubbed.sharedStore(Room.class, "lobby");
      List<String> notJson = new ArrayList<>(Arrays.asList("a list"));
      IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> room.messages.update(list -> list.add(new Message(9, notJson.get(0)))));
      assertTrue(e.getMessage().contains("captures a java.util.ArrayList"), e.getMessage());
      assertNotNull(room);
      assertEquals(0, room.posts.get().intValue());
    }
  }

  @Test
  void whenItsHolderDiesTheOtherServerTakesTheStoreOver() {
    Harness a = server("http://a");
    try (Harness b = server("http://b")) {
      // The first lookup decides the holder: A's, as A looks first.
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      assertTrue(a.engine.shared.values().iterator().next().stub == null, "A holds it");
      int fromBob = bob.conn.size();
      type(alice, "post", "before");
      bob.awaitPatch(fromBob, "messages:before;posts:1;");

      // A crashes, and with it the store's live values: B takes it over once the lease ran out.
      wires.engines.remove("http://a");
      wires.cut.add("http://a");
      a.close();
      Harness.eventually(() -> !b.engine.peers.remote.toString().isEmpty() && b.engine.peers.remote.owned(
        b.engine.sharedId(Room.class, "lobby")) != null, "B holds it now");
      // Bob's page reads the store B holds now, started anew: a post before that went to what A held, and is lost
      // with it, as its outcome was never known.
      bob.awaitPatch(fromBob, "messages:;posts:0;");
      fromBob = bob.conn.size();
      type(bob, "post", "after");
      bob.awaitPatch(fromBob, "messages:after;posts:1;");
    } finally {
      a.close();
    }
  }

  @Test
  void aServerWithoutTheSecretGetsNoLink() {
    try (Harness a = server("http://a"); Harness b = server("http://b", "another secret, not the cluster's")) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      Link link = b.engine.peers.link(Node.at("http://a"));
      Harness.eventually(() -> link.gone, "A closed it");
      assertTrue(!link.authed);
    }
  }

  /** A connection to a server's socket, as anyone on the network can open: what it got, and whether it was closed. */
  private static final class Raw implements Connection {
    final List<Map<String, String>> got = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile boolean closed;

    @Override public void send(String message) {
      got.add(Json.parseFlat(message));
    }

    @Override public void close() {
      closed = true;
    }

    String welcomed(String field) {
      Harness.eventually(() -> got.stream().anyMatch(m -> "welcome".equals(m.get("peer"))), "a welcome");
      return got.stream().filter(m -> "welcome".equals(m.get("peer"))).findFirst().get().get(field);
    }
  }

  /**
   * A welcome's proof can never stand for a proof: someone without the secret who has the server prove its own id
   * against a nonce on one connection, and hands that back as the proof on another, gets no link.
   */
  @Test
  void aProofTheServerGaveOnAnotherLinkIsRefused() {
    try (Harness a = server("http://a")) {
      Raw claiming = new Raw();
      Raw asking = new Raw();
      for (String claimed : java.util.Arrays.asList(a.engine.peers.self.id(), "someone")) {
        claiming.got.clear();
        asking.got.clear();
        a.engine.onMessage(claiming, Json.object("peer", "hello", "node", claimed, "url", "http://evil", "nonce", "n1"));
        String nonce = claiming.welcomed("nonce");
        a.engine.onMessage(asking, Json.object("peer", "hello", "node", "x", "url", "http://evil2", "nonce", nonce));
        String proof = asking.welcomed("proof");
        a.engine.onMessage(claiming, Json.object("peer", "proof", "proof", proof));
        Harness.eventually(() -> claiming.closed, "the claiming link is closed, as " + claimed);
        a.engine.onClose(claiming);
        a.engine.onClose(asking);
      }
      // Nor do parts come before a link proved itself.
      Raw parts = new Raw();
      a.engine.onMessage(parts, Json.object("peer", "part", "id", "1", "i", "0", "n", "10000", "text", "x"));
      Harness.eventually(() -> parts.closed, "parts before the handshake close the link");
    }
  }

  /**
   * Two servers that connect to each other at once have two links between them, one opened by each: both ends keep the
   * same one, so a link stays up and neither counts the other as down.
   */
  @Test
  void twoServersThatConnectAtOnceKeepOneLink() throws Exception {
    java.util.concurrent.CountDownLatch hold = new java.util.concurrent.CountDownLatch(1);
    wires.hold = hold;
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      Link fromA = a.engine.peers.link(Node.at("http://b"));
      Link fromB = b.engine.peers.link(Node.at("http://a"));
      // Both hellos are on their way before either handshake goes on.
      wires.hold = null;
      hold.countDown();
      Harness.eventually(() -> fromA.gone || fromA.authed, "A's link settled");
      Harness.eventually(() -> fromB.gone || fromB.authed, "B's link settled");
      Thread.sleep(300);
      Link aToB = a.engine.peers.link(Node.at("http://b"));
      Link bToA = b.engine.peers.link(Node.at("http://a"));
      Thread.sleep(300);
      assertTrue(aToB.authed && !aToB.gone, "A has a link to B");
      assertTrue(bToA.authed && !bToA.gone, "B has a link to A");
      assertTrue(aToB == a.engine.peers.link(Node.at("http://b")) && bToA == b.engine.peers.link(Node.at("http://a")),
        "and it stays the one");
      assertTrue(aToB.outbound != bToA.outbound, "the two ends of one connection");
      assertTrue(a.engine.peers.live().contains(Node.at("http://b")) && b.engine.peers.live().contains(Node.at("http://a")),
        "neither counts the other as down");
    } finally {
      hold.countDown();
    }
  }

  /**
   * A stub's value goes pending when its link to the holder goes; the holder's state at the very revision it had, as
   * a resubscription answers when nothing changed meanwhile, ends that.
   */
  @Test
  void aValuePendingForALostLinkTakesTheSameRevisionBack() {
    try (Harness a = server("http://a")) {
      BrowserStoreTest.Page page = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      Tab tab = a.engine.tab(page.tab);
      Object[] read = new Object[3];
      tab.host.hop(() -> {
        Feed feed = new Feed(tab.host, () -> { });
        Published.State had = new Published.State(true, "v", false, null, false, 5);
        feed.accept(had);
        feed.stale();
        try {
          read[0] = feed.read();
          feed.accept(new Published.State(true, "v", false, null, false, 5));
          read[1] = feed.read();
          // An older one, late, still changes nothing.
          feed.accept(new Published.State(true, "old", false, null, false, 4));
          read[2] = feed.read();
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      });
      assertTrue(read[0] instanceof java.util.concurrent.CompletableFuture, "pending while the link is gone");
      assertEquals("v", read[1], "the same revision, said again, ends it");
      assertEquals("v", read[2]);
    }
  }

  /**
   * A stub made again for a store the holder kept numbers its batches on from the last one this server sent: the
   * holder still answers ids it saw as applied, so a new stub reusing them would lose its writes.
   */
  @Test
  void aStubMadeAgainSendsBatchesTheHolderHasNotSeen() {
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      int fromAlice = alice.conn.size();
      type(bob, "post", "one");
      alice.awaitPatch(fromAlice, "messages:one;");
      // Bob leaves: B's tab, and with it its stub of the room, ends; A's page keeps the room.
      b.engine.onClose(bob.conn);
      Harness.eventually(() -> b.engine.shared.isEmpty(), "B's stub of the room ended");
      BrowserStoreTest.Page again = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      fromAlice = alice.conn.size();
      type(again, "post", "two");
      alice.awaitPatch(fromAlice, "messages:one,two;");
    }
  }

  /**
   * A page's first lookup of a store and another server opening it here, at once, make one store: both take the
   * same lock, so the second finds what the first made.
   */
  @Test
  void aLookupAndAnOpenAtOnceMakeOneStore() throws Exception {
    try (Harness a = server("http://a")) {
      java.util.concurrent.ExecutorService two = Executors.newFixedThreadPool(2);
      try {
        for (int i = 0; i < 60; i++) {
          String key = "room" + i;
          String id = a.engine.sharedId(Room.class, key);
          j2act.cluster.SharedLeases.Lease lease = a.engine.leases().acquire(id, a.engine.peers.self, Duration.ofSeconds(5));
          java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
          java.util.concurrent.Future<Room> looked = two.submit(() -> {
            start.await();
            return a.engine.sharedStore(Room.class, key);
          });
          java.util.concurrent.Future<?> opened = two.submit(() -> {
            start.await();
            a.engine.openOwned(id, Room.class.getName(), a.engine.json.write(key), String.class.getName(), lease);
            return null;
          });
          Room room = looked.get(10, java.util.concurrent.TimeUnit.SECONDS);
          opened.get(10, java.util.concurrent.TimeUnit.SECONDS);
          assertTrue(a.engine.peers.remote.owned(id).entry.store == room, "one store for " + key);
        }
      } finally {
        two.shutdownNow();
      }
    }
  }

  /**
   * A link that goes while a stub's open is on its way fails the open and tells the stub, and both ask again: one
   * open comes of it, so the holder counts one hold for the stub, and none once the stub lets go.
   */
  @Test
  void aLinkLostDuringAnOpenLeavesOneHold() throws Exception {
    FlakyLeases leases = new FlakyLeases();
    try (Harness a = server("http://a", c -> c.leases(leases)); Harness b = server("http://b", c -> c.leases(leases))) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      String id = a.engine.sharedId(Room.class, "lobby");
      Remote.Owned held = a.engine.peers.remote.owned(id);
      assertNotNull(held, "A holds it");
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      java.util.function.IntSupplier holds = () -> held.holds.values().stream().mapToInt(java.util.Set::size).sum();
      Harness.eventually(() -> holds.getAsInt() == 1, "B's stub holds it");
      java.util.concurrent.CountDownLatch hold = new java.util.concurrent.CountDownLatch(1);
      wires.hold = hold;
      // The link goes: the stub opens it again on a new one, whose open waits on its way.
      Link first = b.engine.peers.link(Node.at("http://a"));
      first.close();
      Harness.eventually(() -> {
        Link now = b.engine.peers.link(Node.at("http://a"));
        return now != first && !now.gone;
      }, "B dials A again");
      Thread.sleep(1_000);
      // And that one goes too, with the open on it.
      b.engine.peers.link(Node.at("http://a")).close();
      wires.hold = null;
      hold.countDown();
      Harness.eventually(() -> holds.getAsInt() >= 1, "B opened it again");
      Thread.sleep(2_000);
      assertEquals(1, holds.getAsInt(), "one hold for B's one stub");
      b.engine.onClose(bob.conn);
      Harness.eventually(() -> holds.getAsInt() == 0, "none once B's stub let go");
    }
  }

  /**
   * A link that goes while its open is still being made on the holder leaves no hold behind: the open that finishes
   * after the link went gives its hold back, so the store can retire once nothing else holds it.
   */
  @Test
  void anOpenThatFinishesAfterItsLinkWentLeavesNoHold() throws Exception {
    FlakyLeases leases = new FlakyLeases();
    java.util.concurrent.CountDownLatch making = new java.util.concurrent.CountDownLatch(1);
    try (Harness a = server("http://a", c -> c.leases(leases)); Harness b = server("http://b", c -> c.leases(leases))) {
      String id = a.engine.sharedId(Room.class, "lobby");
      // A holds the lease, and has not made the room yet.
      leases.acquire(id, a.engine.peers.self, Duration.ofSeconds(30));
      Room.made.set(0);
      // The first room made is B's stub's, the second A's own, which waits.
      Room.waitAt = 2;
      Room.making = making;
      // Code on B looks it up, outside any page: B's stub opens it on A.
      Thread looking = new Thread(() -> b.engine.sharedStore(Room.class, "lobby"));
      looking.setDaemon(true);
      looking.start();
      Harness.eventually(() -> Room.made.get() >= 2, "A makes the room for B's open");
      b.engine.peers.link(Node.at("http://a")).close();
      Thread.sleep(200);
      making.countDown();
      Harness.eventually(() -> a.engine.peers.remote.owned(id) != null, "A holds the room");
      Remote.Owned held = a.engine.peers.remote.owned(id);
      Thread.sleep(1_500);
      assertTrue(held.holds.keySet().stream().noneMatch(l -> l.gone), "no hold for a link that went: " + held.holds);
      assertTrue(held.readers.keySet().stream().noneMatch(l -> l.gone), "nor a reader");
    } finally {
      Room.making = null;
      making.countDown();
    }
  }

  @SharedScoped
  public static class Loads extends Store {
    static final java.util.concurrent.atomic.AtomicInteger ATTEMPTS = new java.util.concurrent.atomic.AtomicInteger();
    static volatile java.util.concurrent.CompletableFuture<String> landing;
    private static final AsyncSupplier<String> LOAD = () -> {
      ATTEMPTS.incrementAndGet();
      return landing;
    };
    final Memo<String> value = Reactive.createMemo(LOAD);
  }

  static final class RetriesLoad extends LiveComponent {
    @Override protected View setup() {
      Loads loads = useSharedStore(Loads.class, "loads");
      return () -> T.page("l", T.div(
        Reactive.errored(() -> T.span("value:" + loads.value.get() + ";"))
          .withFallback((e, reset) -> T.button("again").onClick(click -> reset.run()))));
    }
  }

  /**
   * A reset errored(...) on a server with a stub of the store loads it again where the store lives, as it does on the
   * server holding it: the holder runs the load, and its value reaches the page.
   */
  @Test
  void aResetOnAStubsServerLoadsAgainOnTheHolder() {
    FlakyLeases leases = new FlakyLeases();
    Loads.ATTEMPTS.set(0);
    Loads.landing = java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("fails on purpose"));
    try (Harness a = server("http://a", c -> c.leases(leases), RetriesLoad::new);
         Harness b = server("http://b", c -> c.leases(leases), RetriesLoad::new)) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      assertTrue(a.engine.peers.remote.owned(a.engine.sharedId(Loads.class, "loads")) != null, "A holds it");
      Harness.eventually(() -> bob.html.contains(">again<")
        || !bob.conn.since(0, m -> "patch".equals(m.get("type")) && m.get("html").contains(">again<")).isEmpty(),
        "Bob's page shows the failure");
      int attempts = Loads.ATTEMPTS.get();
      Loads.landing = java.util.concurrent.CompletableFuture.completedFuture("there");
      List<Map<String, String>> shown = bob.conn.since(0, m -> "patch".equals(m.get("type"))
        && m.get("html").contains(">again<"));
      String html = shown.isEmpty() ? bob.html : shown.get(shown.size() - 1).get("html");
      int from = bob.conn.size();
      bob.engine.onMessage(bob.conn, Json.object("type", "event", "id", "again", "handler",
        Harness.clickOn(html, "again"), "value", ""));
      Harness.eventually(() -> Loads.ATTEMPTS.get() > attempts, "the holder loads it again");
      bob.awaitPatch(from, "value:there;");
    }
  }

  @SharedScoped
  public static class Tags extends Store {
    final Stored<List<String>> tags = Reactive.createOptimisticStore(new ArrayList<String>());
  }

  static final java.util.concurrent.CompletableFuture<?>[] TAGGING = new java.util.concurrent.CompletableFuture<?>[1];

  static final class TagsPage extends LiveComponent {
    @Override protected View setup() {
      Tags tags = useSharedStore(Tags.class, "tags");
      var tag = action((String t) -> {
        tags.tags.update(d -> d.add(t));
        TAGGING[0].join();
        return null;
      });
      return () -> T.page("t", T.div(T.span("tags:" + String.join(",", tags.tags.get()) + ";"),
        T.button("tag").onClick(e -> tag.run("x"))));
    }
  }

  /**
   * An optimistic store held on another server takes an action's writes as guesses on the action's page at once, as
   * one held here does, not only once the action ended and the holder had them.
   */
  @Test
  void anOptimisticStoreHeldElsewhereShowsAnActionsGuessAtOnce() {
    FlakyLeases leases = new FlakyLeases();
    TAGGING[0] = new java.util.concurrent.CompletableFuture<>();
    try (Harness a = server("http://a", c -> c.leases(leases), TagsPage::new);
         Harness b = server("http://b", c -> c.leases(leases), TagsPage::new)) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      assertTrue(a.engine.peers.remote.owned(a.engine.sharedId(Tags.class, "tags")) != null, "A holds it");
      int from = bob.conn.size();
      bob.engine.onMessage(bob.conn, Json.object("type", "event", "id", "tag", "handler",
        Harness.clickOn(bob.html, "tag"), "value", ""));
      bob.awaitPatch(from, "tags:x;");
      // Still held: what shows is the guess.
      assertTrue(!TAGGING[0].isDone());
    } finally {
      TAGGING[0].complete(null);
    }
  }

  /**
   * An open whose answer comes after its call timed out, and the open the stub sends again, hold the store once: the
   * holder counts one hold per stub, however often it opens.
   */
  @Test
  void anOpenAskedAgainAfterATimeoutHoldsOnce() throws Exception {
    FlakyLeases leases = new FlakyLeases();
    java.util.concurrent.CountDownLatch making = new java.util.concurrent.CountDownLatch(1);
    java.util.function.Consumer<Cluster.Builder> quick = c -> c.leases(leases).callTimeout(Duration.ofMillis(400));
    try (Harness a = server("http://a", quick); Harness b = server("http://b", quick)) {
      String id = a.engine.sharedId(Room.class, "lobby");
      leases.acquire(id, a.engine.peers.self, Duration.ofSeconds(30));
      Room.made.set(0);
      Room.waitAt = 2;
      Room.making = making;
      // Code on B looks it up and keeps it, as a page would: B's stub opens it on A, and asks again when it must.
      Thread looking = new Thread(() -> {
        b.engine.sharedStore(Room.class, "lobby");
        b.engine.holdShared(b.engine.shared.values().iterator().next());
      });
      looking.setDaemon(true);
      looking.start();
      Harness.eventually(() -> Room.made.get() >= 2, "A makes the room for B's open");
      // Longer than B waits for the answer, and then for its retry: B asks again meanwhile.
      Thread.sleep(4_000);
      making.countDown();
      Harness.eventually(() -> a.engine.peers.remote.owned(id) != null, "A holds the room");
      Remote.Owned held = a.engine.peers.remote.owned(id);
      java.util.function.IntSupplier holds = () -> held.holds.values().stream().mapToInt(java.util.Set::size).sum();
      Harness.eventually(() -> holds.getAsInt() >= 1, "B holds it");
      Thread.sleep(1_500);
      assertEquals(1, holds.getAsInt(), "one hold for B's one stub");
    } finally {
      Room.making = null;
      making.countDown();
    }
  }

  /**
   * What waits on a stub for a revision of a store that then starts anew, as after its holder died, goes on: no
   * revision of the start before ever comes, and a click waiting on it would hold its tab's events for good.
   */
  @Test
  void whatWaitsForARevisionOfAStartThatEndedGoesOn() throws Exception {
    Harness a = server("http://a");
    try (Harness b = server("http://b")) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      String id = b.engine.sharedId(Room.class, "lobby");
      Stub stub = b.engine.peers.stubs.get(id);
      assertNotNull(stub, "B has a stub of it");
      java.util.concurrent.CountDownLatch went = new java.util.concurrent.CountDownLatch(1);
      Map<String, Long> far = new java.util.HashMap<>();
      for (String address : stub.cells.keySet()) {
        far.put(address, 1_000_000L);
      }
      stub.whenAt(far, went::countDown);
      wires.engines.remove("http://a");
      wires.cut.add("http://a");
      a.close();
      Harness.eventually(() -> b.engine.peers.remote.owned(id) != null, "B holds it now");
      assertTrue(went.await(10, java.util.concurrent.TimeUnit.SECONDS), "what waited went on");
      assertTrue(bob != null);
    } finally {
      a.close();
    }
  }

  static final java.util.concurrent.atomic.AtomicInteger ROWS = new java.util.concurrent.atomic.AtomicInteger();
  /** The server whose pages' rows ROWS counts. */
  static volatile J2Act countOn;

  static final class RowsPage extends LiveComponent {
    @Override protected View setup() {
      Room room = useSharedStore(Room.class, "lobby");
      return () -> T.page("r", T.div(KeyedListTest.keyed(room.messages.get(), Message::getId, m -> {
        // Captures nothing, so it is the same row function on every run of the view, as a plain build keeps rows.
        if (Tab.current().engine == countOn) {
          ROWS.incrementAndGet();
        }
        return T.div(T.span(m.getText()));
      })), T.span("posts:" + room.posts.get() + ";"));
    }
  }

  /**
   * A page on a stub's server runs each row once as it loads, as one on the holder's does, though its view runs once
   * for each value of the store that comes: a run that stopped for a value not come yet made the list and its rows,
   * which the next run's list takes over (ADR 0036).
   */
  @Test
  void aPageOnAStubsServerRunsEachRowOnceAsItLoads() {
    FlakyLeases leases = new FlakyLeases();
    try (Harness a = server("http://a", c -> c.leases(leases), RowsPage::new);
         Harness b = server("http://b", c -> c.leases(leases), RowsPage::new)) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      Room room = a.engine.sharedStore(Room.class, "lobby");
      for (int i = 1; i <= 3; i++) {
        room.post("m" + i);
      }
      Harness.eventually(() -> room.messages.get().size() == 3, "the room has its lines");
      ROWS.set(0);
      countOn = b.engine;
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      Harness.eventually(() -> bob.html.contains(">m3<")
        || !bob.conn.since(0, m -> m.toString().contains(">m3<")).isEmpty(), "Bob's page shows the lines");
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      assertEquals(3, ROWS.get(), "one run of each row as the page loads");
    }
  }

  /** The same page with its row function as the enhancer leaves one that captures: a bridge kept by what it holds. */
  static final class BridgedRowsPage extends LiveComponent {
    @Override protected View setup() {
      Room room = useSharedStore(Room.class, "lobby");
      String held = "held";
      return () -> {
        // A new row function on every run of the view, as a capturing lambda is: its rows are kept by what it holds.
        java.util.function.Function<Message, DomContent> row =
          (java.util.function.Function<Message, DomContent> & j2act.internal.regions.Regions.Bridged) m ->
            j2act.internal.regions.Regions.row(new Object[] {held, m}, () -> {
              if (Tab.current().engine == countOn) {
                ROWS.incrementAndGet();
              }
              return T.div(T.span(held + ":" + m.getText()));
            });
        return T.page("r", T.div(KeyedListTest.keyed(room.messages.get(), Message::getId, row)),
          T.span("posts:" + room.posts.get() + ";"));
      };
    }
  }

  /** The same, with rows the enhancer's bridge keeps: a row the stopped run made is kept as the bridge finds it. */
  @Test
  void bridgedRowsOnAStubsServerRunOnceAsThePageLoads() {
    FlakyLeases leases = new FlakyLeases();
    try (Harness a = server("http://a", c -> c.leases(leases), BridgedRowsPage::new);
         Harness b = server("http://b", c -> c.leases(leases), BridgedRowsPage::new)) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      Room room = a.engine.sharedStore(Room.class, "lobby");
      for (int i = 1; i <= 3; i++) {
        room.post("m" + i);
      }
      Harness.eventually(() -> room.messages.get().size() == 3, "the room has its lines");
      ROWS.set(0);
      countOn = b.engine;
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      Harness.eventually(() -> bob.html.contains("held:m3")
        || !bob.conn.since(0, m -> m.toString().contains("held:m3")).isEmpty(), "Bob's page shows the lines");
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      assertEquals(3, ROWS.get(), "one run of each row as the page loads");
    }
  }

  /**
   * A server that loses a store's lease while its own pages use the store has those pages mount again: their
   * components hold the store object that ended here, and look it up anew where it lives now.
   */
  @Test
  void pagesOnAServerThatLostTheLeaseMountAgain() {
    FlakyLeases leases = new FlakyLeases();
    try (Harness a = server("http://a", c -> c.leases(leases))) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      String id = a.engine.sharedId(Room.class, "lobby");
      assertNotNull(a.engine.peers.remote.owned(id), "A holds it");
      int from = alice.conn.size();
      leases.refuse = true;
      alice.conn.await(from, m -> "expired".equals(m.get("type")));
      assertTrue(a.engine.peers.remote.owned(id) == null, "the store ended here");
    }
  }

  /**
   * A store that ended here and is opened here again before its lease's release landed gets a lease of its own, once
   * the release landed: never the old one, which the release would end under it.
   */
  @Test
  void aStoreOpenedAgainWhileItsLeaseIsReleasedHoldsALeaseOfItsOwn() throws Exception {
    FlakyLeases leases = new FlakyLeases();
    java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
    try (Harness a = server("http://a", c -> c.leases(leases))) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      String id = a.engine.sharedId(Room.class, "lobby");
      long first = a.engine.peers.remote.owned(id).lease.epoch;
      leases.slowRelease = slow;
      // Alice leaves: after the grace window the room ends, and its lease's release waits.
      a.engine.onClose(alice.conn);
      Harness.eventually(() -> a.engine.peers.remote.owned(id) == null, "the room ended here");
      new Thread(() -> {
        try {
          Thread.sleep(500);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        slow.countDown();
      }).start();
      // Code here opens it again meanwhile, and keeps it.
      a.engine.sharedStore(Room.class, "lobby");
      a.engine.holdShared(a.engine.shared.values().iterator().next());
      Remote.Owned now = a.engine.peers.remote.owned(id);
      assertNotNull(now, "A holds it again");
      // The release landed by now: the lease it held is not the one it released, so it renews and keeps it.
      slow.countDown();
      int renewals = leases.renewals.get();
      Harness.eventually(() -> leases.renewals.get() >= renewals + 2, "renewed since");
      assertTrue(a.engine.peers.remote.owned(id) == now, "it keeps its lease, epoch " + now.lease.epoch + " (first "
        + first + ")");
    } finally {
      slow.countDown();
    }
  }

  static final java.util.Map<String, java.util.concurrent.CompletableFuture<String>> FAILING =
    new java.util.concurrent.ConcurrentHashMap<>();

  /** An action whose write to the room throws where the room is. */
  static final class FailingWritePage extends LiveComponent {
    @Override protected View setup() {
      Room room = useSharedStore(Room.class, "lobby");
      String server = Tab.current().engine.peers.self.url();
      var fails = action(() -> {
        onStore(room, r -> {
          throw new IllegalStateException("this write fails on purpose");
        });
        return "landed";
      });
      return () -> T.page("f", T.div(T.span("posts:" + room.posts.get() + ";"),
        T.button("fail").onClick(e -> FAILING.put(server, fails.run()))));
    }
  }

  /**
   * An action whose write throws where the store is fails, on the server holding the store and on another: the writes
   * around it cannot be taken back, but the action does not say they all landed.
   */
  @Test
  void anActionWhoseWriteThrowsWhereTheStoreIsFails() throws Exception {
    FlakyLeases leases = new FlakyLeases();
    FAILING.clear();
    try (Harness a = server("http://a", c -> c.leases(leases), FailingWritePage::new);
         Harness b = server("http://b", c -> c.leases(leases), FailingWritePage::new)) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      assertNotNull(a.engine.peers.remote.owned(a.engine.sharedId(Room.class, "lobby")), "A holds it");
      for (BrowserStoreTest.Page page : java.util.Arrays.asList(alice, bob)) {
        page.engine.onMessage(page.conn, Json.object("type", "event", "id", "f", "handler",
          Harness.clickOn(page.html, "fail"), "value", ""));
      }
      for (String server : java.util.Arrays.asList("http://a", "http://b")) {
        Harness.eventually(() -> FAILING.containsKey(server), "the action ran on " + server);
        java.util.concurrent.ExecutionException failed = assertThrows(java.util.concurrent.ExecutionException.class,
          () -> FAILING.get(server).get(10, java.util.concurrent.TimeUnit.SECONDS), "it fails on " + server);
        assertTrue(String.valueOf(failed.getCause()).contains("fails on purpose"), String.valueOf(failed.getCause()));
      }
    }
  }

  /**
   * A batch whose write threw is answered as failed by the server the store moves to as well: one that comes again
   * after the hand-off, as when its first answer was lost, fails there too, and is not applied again.
   */
  @Test
  void aBatchThatFailedFailsAgainWhereTheStoreMoved() throws Exception {
    Harness a = server("http://a");
    try (Harness b = server("http://b")) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      String id = a.engine.sharedId(Room.class, "lobby");
      SharedHub held = a.engine.peers.remote.owned(id).entry;
      Link link = b.engine.peers.link(Node.at("http://a"));
      Map<String, Object> batch = Peers.message("batch", "store", id, "gen", held.generation, "id", "failed-once");
      List<Object> ops = new ArrayList<>();
      ops.add(Ops.call(held.store, Room.failing(), b.engine));
      batch.put("ops", ops);
      Map<String, Object> first = b.engine.peers.await(b.engine.peers.ask(link, new java.util.LinkedHashMap<>(batch)));
      assertEquals(false, first.get("ok"));
      assertTrue(String.valueOf(first.get("error")).contains("fails on purpose"), String.valueOf(first.get("error")));

      a.close();
      Remote.Owned moved = b.engine.peers.remote.owned(id);
      assertNotNull(moved, "B holds it as soon as A is gone");
      java.util.concurrent.CompletableFuture<Map<String, Object>> again = new java.util.concurrent.CompletableFuture<>();
      java.util.concurrent.CompletableFuture<Map<String, Object>> answer = moved.batches.putIfAbsent("failed-once",
        again);
      assertNotNull(answer, "B answers it as A did, without applying it");
      Map<String, Object> second = answer.get(5, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(false, second.get("ok"));
      assertTrue(String.valueOf(second.get("error")).contains("fails on purpose"), String.valueOf(second.get("error")));
    } finally {
      a.close();
    }
  }

  /** A room whose making waits while making is set, as a store that loads something first would. */
  @SharedScoped
  public static class SlowRoom extends Store {
    static volatile java.util.concurrent.CountDownLatch making;
    final Signal<Integer> posts = createSignal(0);

    public SlowRoom() {
      java.util.concurrent.CountDownLatch m = making;
      if (m != null) {
        try {
          m.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  /**
   * A server that stops and hears nothing back from the one it hands a store to, here since that one takes longer
   * than callTimeout to make it, asks whether it took it before taking the lease back: it is taking it still, so the
   * lease stays there, nobody else is given the store, and it goes on there.
   */
  @Test
  void aHandOffWithNoAnswerAsksBeforeTakingTheLeaseBack() {
    FlakyLeases leases = new FlakyLeases();
    Harness a = server("http://a", c -> c.leases(leases).callTimeout(Duration.ofMillis(300)));
    try (Harness b = server("http://b", c -> c.leases(leases).callTimeout(Duration.ofMillis(300)))) {
      SlowRoom room = a.engine.sharedStore(SlowRoom.class, "slow");
      SharedHub held = a.engine.shared.values().iterator().next();
      a.engine.holdShared(held);
      String id = a.engine.sharedId(SlowRoom.class, "slow");
      assertNotNull(a.engine.peers.remote.owned(id), "A holds it");
      held.hub.host.job(() -> room.posts.set(4));
      Harness.eventually(() -> room.posts.get() == 4, "set on A");

      java.util.concurrent.CountDownLatch making = new java.util.concurrent.CountDownLatch(1);
      SlowRoom.making = making;
      new Thread(() -> {
        try {
          Thread.sleep(1000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        making.countDown();
      }).start();
      a.close();
      Harness.eventually(() -> b.engine.peers.remote.owned(id) != null, "B took it once it made it");
      Remote.Owned there = b.engine.peers.remote.owned(id);
      j2act.cluster.SharedLeases.Lease lease;
      synchronized (leases) {
        lease = leases.leases.get(id);
      }
      assertEquals(Node.at("http://b"), lease.holder, "the lease is B's, where the store is");
      assertEquals(lease.epoch, there.lease.epoch);
      assertEquals(4, b.engine.sharedStore(SlowRoom.class, "slow").posts.get().intValue(), "with its value");
    } finally {
      SlowRoom.making = null;
      a.close();
    }
  }

  static final java.util.Map<String, java.util.concurrent.CompletableFuture<String>> POSTED =
    new java.util.concurrent.ConcurrentHashMap<>();

  /** An action that posts to the room. */
  static final class PostingPage extends LiveComponent {
    @Override protected View setup() {
      Room room = useSharedStore(Room.class, "lobby");
      String server = Tab.current().engine.peers.self.url();
      var posts = action(() -> {
        room.post("from an action");
        return "posted";
      });
      return () -> T.page("p", T.div(T.span("posts:" + room.posts.get() + ";"),
        T.button("post").onClick(e -> POSTED.put(server, posts.run()))));
    }
  }

  /**
   * A store frozen to move takes no write from this server's own pages: what it had has gone, so a write would be lost
   * there. The action fails instead of saying it landed.
   */
  @Test
  void aStoreThatIsMovingRefusesWritesHere() throws Exception {
    POSTED.clear();
    try (Harness a = server("http://a", c -> { }, PostingPage::new)) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      String id = a.engine.sharedId(Room.class, "lobby");
      SharedHub held = a.engine.peers.remote.owned(id).entry;
      held.hub.host.job(() -> held.moving = true);
      alice.engine.onMessage(alice.conn, Json.object("type", "event", "id", "p", "handler",
        Harness.clickOn(alice.html, "post"), "value", ""));
      Harness.eventually(() -> POSTED.containsKey("http://a"), "the action ran");
      java.util.concurrent.ExecutionException failed = assertThrows(java.util.concurrent.ExecutionException.class,
        () -> POSTED.get("http://a").get(10, java.util.concurrent.TimeUnit.SECONDS));
      assertTrue(String.valueOf(failed.getCause()).contains("moving"), String.valueOf(failed.getCause()));
      assertEquals(0, ((Room) held.store).posts.get().intValue(), "nothing landed");
      held.moving = false;
    }
  }

  /** Keys that write alike, as 1 and 1L, are other stores in a cluster too, as they are on one server. */
  @Test
  void keysThatWriteAlikeAreOtherStoresInACluster() {
    try (Harness a = server("http://a")) {
      assertTrue(!a.engine.sharedId(Room.class, 1).equals(a.engine.sharedId(Room.class, 1L)),
        a.engine.sharedId(Room.class, 1));
      assertEquals(a.engine.sharedId(Room.class, "lobby"), a.engine.sharedId(Room.class, "lobby"));
    }
  }

  @Test
  void aBatchThatComesTwiceIsAppliedOnce() throws Exception {
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      SharedHub held = a.engine.shared.values().iterator().next();
      Link link = b.engine.peers.link(Node.at("http://a"));
      Map<String, Object> batch = Peers.message("batch", "store", b.engine.sharedId(Room.class, "lobby"),
        "gen", held.generation, "id", "twice");
      List<Object> ops = new ArrayList<>();
      ops.add(Ops.set(held.store.scope.cells.get(1), 5, b.engine));
      batch.put("ops", ops);
      Map<String, Object> first = b.engine.peers.await(b.engine.peers.ask(link, new java.util.LinkedHashMap<>(batch)));
      Room room = (Room) held.store;
      room.posts.set(7);
      Harness.eventually(() -> room.posts.get() == 7, "set here meanwhile");
      Map<String, Object> second = b.engine.peers.await(b.engine.peers.ask(link, new java.util.LinkedHashMap<>(batch)));
      assertEquals(true, first.get("ok"));
      assertEquals(true, second.get("ok"));
      Thread.sleep(100);
      assertEquals(7, room.posts.get().intValue(), "the second came again and was not applied");
    }
  }

  @Test
  void onlyApplicationCodeOfTheSameBuildRunsFromAnotherServer() throws Exception {
    try (Harness a = server("http://a")) {
      Room.Lambda lambda = new Room.Lambda();
      Map<String, Object> encoded = Lambdas.encode((Signal.Update<Integer>) n -> n + lambda.step, a.engine);
      Map<String, Object> notOurs = new java.util.LinkedHashMap<>(encoded);
      notOurs.put("capturing", "java.lang.String");
      assertThrows(SecurityException.class, () -> Lambdas.decode(notOurs, a.engine, new ArrayList<>()));
      Map<String, Object> otherBuild = new java.util.LinkedHashMap<>(encoded);
      otherBuild.put("build", "another");
      // This lambda is the test's, so its package has to be allowed; a store's or a component's needs nothing.
      List<String> tests = Arrays.asList("j2act");
      assertThrows(SecurityException.class, () -> Lambdas.decode(encoded, a.engine, new ArrayList<>()));
      IllegalStateException e = assertThrows(IllegalStateException.class,
        () -> Lambdas.decode(otherBuild, a.engine, tests));
      assertTrue(e.getMessage().contains("another build"), e.getMessage());
      @SuppressWarnings("unchecked")
      java.util.function.UnaryOperator<Integer> back = (java.util.function.UnaryOperator<Integer>) Lambdas.decode(
        encoded, a.engine, tests);
      assertEquals(Integer.valueOf(3), back.apply(1));
    }
  }

  /** What a delete button on the stub's server shows: whether the store still lets anyone delete. */
  @SharedScoped
  public static class Board extends Store {
    final Signal<Boolean> open = createSignal(true);
    final Signal<Integer> deletes = createSignal(0);
  }

  static final class BoardPage extends LiveComponent {
    @Override protected View setup() {
      Board board = useSharedStore(Board.class, "board");
      return () -> T.page("b", T.div(
        T.span("open:" + board.open.get() + ";deletes:" + board.deletes.get() + ";"),
        board.open.get() ? T.button("delete").onClick(e -> board.deletes.update(n -> n + 1)) : null));
    }
  }

  private Harness boardServer(String url) {
    Harness h = new Harness(BoardPage::new, b -> b
      .withReconnectGrace(Duration.ofMillis(300))
      .withJson(new FieldJson())
      .withCluster(Cluster.builder()
        .self(url)
        .discovery(new StaticDiscovery("http://a", "http://b"))
        .secret("a shared secret for tests")
        .term(Duration.ofSeconds(2))
        .build()));
    wires.engines.put(url, h.engine);
    return h;
  }

  @Test
  void aClickFromBeforeAChangeTheHolderHasWaitsAndIsRefusedOnTheOtherServer() throws Exception {
    try (Harness a = boardServer("http://a"); Harness b = boardServer("http://b")) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      assertTrue(a.engine.shared.values().iterator().next().stub == null, "A holds it");
      Board held = a.engine.sharedStore(Board.class, "board");
      // The holder closes the board, and Bob's click, from before he heard, reaches B before the change does.
      java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
      SharedHub stub = b.engine.shared.values().iterator().next();
      stub.hub.host.job(() -> {
        try {
          release.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      held.open.set(false);
      Harness.eventually(() -> !held.open.get(), "the holder has it");
      String id = "x" + (++ids);
      bob.engine.onMessage(bob.conn, Json.object("type", "event", "id", id, "handler", Harness.clickOn(bob.html,
        "delete"), "value", ""));
      Thread.sleep(100);
      release.countDown();
      Map<String, String> ack = bob.conn.await(0, m -> "ack".equals(m.get("type")) && id.equals(m.get("id")));
      assertEquals("false", ack.get("ok"), "the button was gone once Bob's page caught up");
      Thread.sleep(200);
      assertEquals(0, held.deletes.get().intValue());
    }
  }

  private static int sizeOn(ReactiveHost host) {
    java.util.concurrent.CompletableFuture<Integer> size = new java.util.concurrent.CompletableFuture<>();
    host.job(() -> size.complete(host.published().size()));
    try {
      return size.get(5, java.util.concurrent.TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aServerWhosePagesAreAllHiddenHearsNothingFromTheHolderUntilOneIsShown() {
    try (Harness a = server("http://a"); Harness b = server("http://b")) {
      Room room = a.engine.sharedStore(Room.class, "lobby");
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      ReactiveHost held = a.engine.peers.remote.owned(a.engine.sharedId(Room.class, "lobby")).entry.hub.host;
      Harness.eventually(() -> sizeOn(held) == 2, "B reads both values: " + sizeOn(held));
      bob.engine.onMessage(bob.conn, Json.object("type", "visibility", "hidden", "true"));
      Harness.eventually(() -> sizeOn(held) == 0, "B's only page is hidden: A sends B nothing");
      int from = bob.conn.size();
      room.post("while hidden");
      Thread.sleep(150);
      assertTrue(bob.conn.since(from, m -> "patch".equals(m.get("type"))).isEmpty(), "nothing reached the page");
      bob.engine.onMessage(bob.conn, Json.object("type", "visibility", "hidden", "false"));
      bob.awaitPatch(from, "messages:while hidden;posts:1;");
      Harness.eventually(() -> sizeOn(held) == 2, "B reads them again");
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aHolderThatStopsHandsItsStoresOverWithTheirValues() {
    Harness a = server("http://a");
    try (Harness b = server("http://b")) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      String id = a.engine.sharedId(Room.class, "lobby");
      assertNotNull(a.engine.peers.remote.owned(id), "A holds it");
      int fromBob = bob.conn.size();
      type(alice, "post", "before");
      bob.awaitPatch(fromBob, "messages:before;posts:1;");

      // A stops: the room goes to B as it was, not only its Retained State, of which it has none.
      a.close();
      assertNotNull(b.engine.peers.remote.owned(id), "B holds it as soon as A is gone");
      fromBob = bob.conn.size();
      type(bob, "post", "after");
      bob.awaitPatch(fromBob, "messages:before,after;posts:2;");
      Room room = b.engine.sharedStore(Room.class, "lobby");
      assertEquals(2, room.posts.get().intValue());
    } finally {
      a.close();
    }
  }

  @Test
  void aBatchThatReachesTheHolderAsTheStoreMovesLandsOnceWhereItWent() throws Exception {
    Harness a = server("http://a");
    try (Harness b = server("http://b")) {
      BrowserStoreTest.Page alice = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty()).connect();
      BrowserStoreTest.Page bob = new BrowserStoreTest.Page(b.engine, "/", Exchange.empty()).connect();
      String id = a.engine.sharedId(Room.class, "lobby");
      SharedHub held = a.engine.peers.remote.owned(id).entry;
      int fromBob = bob.conn.size();
      type(alice, "post", "before");
      bob.awaitPatch(fromBob, "messages:before;posts:1;");

      // The holder's lane is busy; it starts to stop, so the store freezes next, and Bob's batch comes after that.
      java.util.concurrent.CountDownLatch busy = new java.util.concurrent.CountDownLatch(1);
      held.hub.host.job(() -> {
        try {
          busy.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      Thread stopping = new Thread(a::close);
      stopping.start();
      Thread.sleep(150);
      fromBob = bob.conn.size();
      type(bob, "post", "during");
      Thread.sleep(150);
      busy.countDown();
      stopping.join(10_000);
      bob.awaitPatch(fromBob, "messages:before,during;posts:2;");
      Room room = b.engine.sharedStore(Room.class, "lobby");
      Thread.sleep(300);
      assertEquals(2, room.posts.get().intValue(), "applied once, on B");
    } finally {
      a.close();
    }
  }

  // ---- a browser's stores in a cluster

  @BrowserScoped
  public static class Cart extends Store {
    final Signal<Integer> items = createSignal(0);
    final Stored<List<Message>> notes = createStore(new ArrayList<>());

    void add(int n) {
      items.update(k -> k + n);
    }

    void note(String text) {
      notes.update(list -> list.add(new Message(list.size() + 1, text)));
    }
  }

  static final class CartPage extends LiveComponent {
    @Override protected View setup() {
      Cart cart = Reactive.useBrowserStore(Cart.class);
      return () -> T.page("c", T.div(
        T.span("items:" + cart.items.get() + ";notes:" + cart.notes.get().stream().map(Message::getText)
          .collect(Collectors.joining(",")) + ";"),
        T.input().withId("add").onChange(e -> cart.add(Integer.parseInt(e.value()))),
        T.input().withId("note").onChange(e -> cart.note(e.value()))));
    }
  }

  private Harness browserServer(String url) {
    return browserServer(url, "http://a", "http://b");
  }

  private Harness browserServer(String url, String... cluster) {
    Harness h = new Harness(CartPage::new, b -> b
      .withReconnectGrace(Duration.ofMillis(300))
      .withJson(new FieldJson())
      .withIdentity(ex -> ex.cookie("user").map(u -> AuthCtx.of(u, java.util.Collections.emptySet()))
        .orElse(AuthCtx.anonymous()))
      .withCluster(Cluster.builder()
        .self(url)
        .discovery(new StaticDiscovery(cluster))
        .secret("a shared secret for tests")
        .term(Duration.ofSeconds(2))
        .build()));
    wires.engines.put(url, h.engine);
    return h;
  }

  private static Browser browserOn(Harness h) {
    return h.engine.browsers.values().iterator().next();
  }

  @Test
  void aBrowsersTabsOnTwoServersShareItsStoresOneServerHolds() {
    try (Harness a = browserServer("http://a"); Harness b = browserServer("http://b")) {
      BrowserStoreTest.Page first = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty());
      String cookie = BrowserStoreTest.cookieValue(first.result.setCookies());
      first.connect();
      BrowserStoreTest.Page second = new BrowserStoreTest.Page(b.engine, "/", BrowserStoreTest.withCookie(cookie))
        .connect();
      assertTrue(second.html.contains("items:0;notes:;"), second.html);
      assertTrue((browserOn(a).cluster.stub == null) != (browserOn(b).cluster.stub == null),
        "one server holds its stores, the other has a stub");
      assertEquals(browserOn(a).id(), browserOn(b).id(), "the same browser on both");

      int from = second.conn.size();
      type(first, "add", "2");
      second.awaitPatch(from, "items:2;");
      from = first.conn.size();
      type(second, "note", "from b");
      first.awaitPatch(from, "notes:from b;");
      Harness.eventually(() -> browserOn(a).tabCount() == 2 && browserOn(b).tabCount() == 2,
        "each server counts both tabs: " + browserOn(a).tabCount() + ", " + browserOn(b).tabCount());
      from = second.conn.size();
      assertEquals(2, browserOn(a).requestPause(), "its tab here and the one on B");
      second.conn.await(from, m -> "pauseRequested".equals(m.get("type")));
      from = first.conn.size();
      browserOn(b).requestPause();
      first.conn.await(from, m -> "pauseRequested".equals(m.get("type")));
      second.bye();
      Harness.eventually(() -> browserOn(a).tabCount() == 1, "the tab on B went: " + browserOn(a).tabCount());
    }
  }

  @Test
  void aTabOfAnotherUserOnTheOtherServerGetsABrowserOfItsOwn() {
    try (Harness a = browserServer("http://a"); Harness b = browserServer("http://b")) {
      BrowserStoreTest.Page ada = new BrowserStoreTest.Page(a.engine, "/", userOnly("ada"));
      String cookie = BrowserStoreTest.cookieValue(ada.result.setCookies());
      ada.connect();
      type(ada, "add", "7");
      // The browser is Ada's, which server B hears from the server holding it, not from anything it has itself.
      BrowserStoreTest.Page eve = new BrowserStoreTest.Page(b.engine, "/", BrowserStoreTest.withCookieAs(cookie, "eve"));
      assertTrue(eve.html.contains("items:0;"), "nothing of Ada's: " + eve.html);
      String fresh = BrowserStoreTest.cookieValue(eve.result.setCookies());
      assertTrue(!fresh.equals(cookie), "a cookie of its own");
      BrowserStoreTest.Page adaOnB = new BrowserStoreTest.Page(b.engine, "/", BrowserStoreTest.withCookieAs(cookie,
        "ada"));
      assertTrue(adaOnB.html.contains("items:7;"), "Ada's own tab there has it: " + adaOnB.html);
    }
  }

  private static Exchange userOnly(String user) {
    return Exchange.of(java.util.Collections.singletonMap("user", user), java.util.Collections.emptyMap());
  }

  /**
   * A browser's stores move twice before any tab asks for them on the server between: what came with them there goes
   * on to the next, though no store of it was made in between.
   */
  @Test
  void aBrowsersValuesNotAskedForMoveOnAgain() {
    Harness a = browserServer("http://a", "http://a", "http://b", "http://c");
    Harness b = browserServer("http://b", "http://a", "http://b", "http://c");
    Harness c = browserServer("http://c", "http://a", "http://b", "http://c");
    try {
      BrowserStoreTest.Page first = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty());
      String cookie = BrowserStoreTest.cookieValue(first.result.setCookies());
      first.connect();
      int from = first.conn.size();
      type(first, "add", "7");
      first.awaitPatch(from, "items:7;");
      String storeId = J2Act.browserStoreId(browserOn(a).id());

      a.close();
      Harness between = b.engine.peers.remote.owned(storeId) != null ? b : c;
      Harness last = between == b ? c : b;
      assertNotNull(between.engine.peers.remote.owned(storeId), "one of B and C holds it");
      between.close();
      assertNotNull(last.engine.peers.remote.owned(storeId), "the other holds it next");
      BrowserStoreTest.Page later = new BrowserStoreTest.Page(last.engine, "/", BrowserStoreTest.withCookie(cookie));
      assertTrue(later.html.contains("items:7;"), later.html);
    } finally {
      a.close();
      b.close();
      c.close();
    }
  }

  @Test
  void aServerThatStopsHandsABrowsersStoresOverWithTheirValues() {
    Harness a = browserServer("http://a");
    try (Harness b = browserServer("http://b")) {
      BrowserStoreTest.Page first = new BrowserStoreTest.Page(a.engine, "/", Exchange.empty());
      String cookie = BrowserStoreTest.cookieValue(first.result.setCookies());
      first.connect();
      BrowserStoreTest.Page second = new BrowserStoreTest.Page(b.engine, "/", BrowserStoreTest.withCookie(cookie))
        .connect();
      assertTrue(browserOn(a).cluster.stub == null, "A holds it");
      int from = second.conn.size();
      type(first, "add", "2");
      type(first, "note", "kept");
      second.awaitPatch(from, "items:2;notes:kept;");

      a.close();
      String storeId = J2Act.browserStoreId(browserOn(b).id());
      assertNotNull(b.engine.peers.remote.owned(storeId), "B holds it as soon as A is gone");
      from = second.conn.size();
      type(second, "add", "3");
      second.awaitPatch(from, "items:5;notes:kept;");
      BrowserStoreTest.Page third = new BrowserStoreTest.Page(b.engine, "/", BrowserStoreTest.withCookie(cookie));
      assertTrue(third.html.contains("items:5;notes:kept;"), third.html);
    } finally {
      a.close();
    }
  }
}
