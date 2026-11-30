package j2act;

import j2act.cluster.Node;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A shared store held by another server, as this one has it (ADR 0037): a hub of its own here whose values come from
 * the holder, once for all the pages here that read them, and whose writes go there, one batch per job, applied there
 * at most once. While the holder cannot be reached, its values stay as they were and show as pending, and its writes
 * fail; when the lease says another server holds it now, this one goes on with that one.
 */
final class Stub {

  /** A value of the stub's: fed from the holder. */
  interface Stubbed {
    Feed feed();

    Cell cell();
  }

  private final Peers peers;
  private final J2Act engine;
  final SharedHub entry;
  /** The store's id in the cluster. */
  final String store;
  private final String type;
  private final String key;
  private final String keyType;
  private volatile Node owner;
  private volatile Link link;
  /** The holder's start of the store this stub talks to, and its lease's epoch. */
  private volatile String generation;
  private volatile long epoch = -1;
  private volatile boolean live;
  private volatile boolean closed;
  /** A retry is scheduled: the next failure waits for it, so one open at a time is ever asked (retryLater). */
  private final java.util.concurrent.atomic.AtomicBoolean retrying = new java.util.concurrent.atomic.AtomicBoolean();
  /** Which open is the current one: an answer to an older one changes nothing here. */
  private final java.util.concurrent.atomic.AtomicLong opens = new java.util.concurrent.atomic.AtomicLong();
  /**
   * Who opens the store, the same for every open and close of this stub: the holder counts one hold for it however
   * often it opens, as after an open whose answer came too late and was asked again.
   */
  private final String opener;
  final Map<String, Stubbed> cells = new ConcurrentHashMap<>();
  /** What pages here read of it. Lane-only, the stub's. */
  private final Set<String> subscribed = new LinkedHashSet<>();
  /** The writes of the job running, to go as one batch when it ends. Lane-only. */
  private List<Map<String, Object>> ops = new ArrayList<>();
  /**
   * The answer to the batch a job sent, for a page's delivery to wait on: a page's graph runs that job on its own
   * thread, holding the stub's lane, and takes it right after.
   */
  private static final ThreadLocal<CompletableFuture<Void>> SENT = new ThreadLocal<>();

  Stub(Peers peers, SharedHub entry, String store, String type, String key, String keyType) {
    this.peers = peers;
    this.engine = peers.engine;
    this.entry = entry;
    this.store = store;
    this.type = type;
    this.key = key;
    this.keyType = keyType;
    this.opener = peers.self.id() + ":" + peers.batchIds.incrementAndGet();
  }

  /** For a browser's stub (ADR 0037): what its open says besides the store, the identity of its tabs here. */
  private final Map<String, Object> opening = new ConcurrentHashMap<>();
  /** For a browser's stub: whether the holder let it open, the browser being this principal's or nobody's. */
  private final CompletableFuture<Boolean> mine = new CompletableFuture<>();
  /** For a browser's stub: its tabs here, to tell the holder again after a new link. */
  private volatile int tabsHere = -1;

  /** A browser's stub opens with its storage id, its principal and the identity its holder's code reads. */
  void opening(String storageId, String principal, AuthCtx auth) {
    opening.put("storage", storageId);
    if (principal != null) {
      opening.put("principal", principal);
    }
    opening.put("auth", Remote.authJson(auth));
  }

  /** The principal the browser's tabs here have now, for its next open and for the holder now. */
  void principal(String principal) {
    opening.put("principal", principal);
    Link l = link;
    if (live && l != null) {
      l.send(Peers.message("bprincipal", "store", store, "gen", generation, "principal", principal));
    }
  }

  /** Blocking, up to millis: true once the holder opened the browser here, false when it is another principal's. */
  Boolean whetherMine(long millis) {
    try {
      return mine.get(millis, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.TimeoutException e) {
      // Out of reach for now: it shows as loading until the holder answers.
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (java.util.concurrent.ExecutionException e) {
      return null;
    }
  }

  /** How many of a browser's tabs are on this server: the holder hears it. */
  void tabs(int count) {
    tabsHere = count;
    Link l = link;
    if (live && l != null) {
      l.send(Peers.message("btabs", "store", store, "gen", generation, "n", (long) count));
    }
  }

  /** For a browser's stub: a tab of it here has had its socket, so the browser's effects may run on the holder. */
  private volatile boolean tabLive;

  void live() {
    tabLive = true;
    Link l = link;
    if (live && l != null) {
      l.send(Peers.message("blive", "store", store, "gen", generation));
    }
  }

  /** browser().requestPause() here: the holder asks its tabs of the browser and the other servers theirs. */
  void pauseAll() {
    Link l = link;
    if (live && l != null) {
      l.send(Peers.message("bpause", "store", store, "gen", generation));
    }
  }

  /** Talks to holder from now on. */
  void start(Node holder) {
    owner = holder;
    connect();
  }

  private void connect() {
    if (closed) {
      return;
    }
    Node to = owner;
    Link l;
    try {
      l = to.equals(peers.self) ? peers.loopback() : peers.link(to);
    } catch (RuntimeException e) {
      retryLater();
      return;
    }
    link = l;
    long attempt = opens.incrementAndGet();
    Map<String, Object> open = Peers.message("open", "store", store, "type", type, "key", key, "keyType", keyType,
      "opener", opener);
    open.putAll(opening);
    peers.ask(l, open)
      .whenComplete((answer, error) -> {
        if (attempt != opens.get()) {
          // Another open went since, as this stub: the holder counts the one hold for both.
          return;
        }
        if (error != null || answer == null) {
          retryLater();
          return;
        }
        if (Boolean.TRUE.equals(answer.get("ok"))) {
          String gen = (String) answer.get("gen");
          Browser browser = entry.browser;
          if (browser != null && answer.get("principal") != null) {
            synchronized (browser) {
              if (browser.principal == null) {
                browser.principal = (String) answer.get("principal");
              }
            }
          }
          entry.hub.host.job(() -> opened(l, gen, ((Number) answer.get("epoch")).longValue()));
        } else if (Boolean.TRUE.equals(answer.get("elsewhere"))) {
          // The browser is another principal's (ADR 0030): nothing of it shows here.
          mine.complete(false);
        } else if (answer.get("holder") != null) {
          owner = Node.at((String) answer.get("holder"));
          connect();
        } else {
          engine.log(System.Logger.Level.WARNING, "opening " + entry.describe() + " at " + to + " failed: "
            + answer.get("error"), null);
          retryLater();
        }
      });
  }

  /** Lane-only. The holder has the store: what pages here read, it sends from now on. */
  private void opened(Link l, String gen, long leaseEpoch) {
    if (closed) {
      l.send(Peers.message("close", "store", store, "gen", gen, "opener", opener));
      return;
    }
    boolean restarted = generation != null && !generation.equals(gen);
    generation = gen;
    epoch = leaseEpoch;
    live = true;
    for (Stubbed cell : cells.values()) {
      if (restarted) {
        // Another start of the store numbers its revisions anew.
        cell.feed().restart();
      }
    }
    if (restarted) {
      // What waited for revisions of the start before never gets them: it goes on, and a click is checked again
      // against the store as it is now.
      List<Map.Entry<Map<String, Long>, Runnable>> waited = new ArrayList<>(waitingFor);
      waitingFor.clear();
      for (Map.Entry<Map<String, Long>, Runnable> w : waited) {
        w.getValue().run();
      }
    }
    for (String address : subscribed) {
      l.send(Peers.message("sub", "store", store, "gen", gen, "addr", address));
    }
    if (tabsHere >= 0) {
      l.send(Peers.message("btabs", "store", store, "gen", gen, "n", (long) tabsHere));
    }
    if (tabLive) {
      l.send(Peers.message("blive", "store", store, "gen", gen));
    }
    mine.complete(true);
  }

  /** For a browser's stub: what the holder says of it. Any thread. */
  void onBrowser(String type, Map<String, Object> m) {
    Browser browser = entry.browser;
    if (browser == null || !m.get("gen").equals(generation)) {
      return;
    }
    switch (type) {
      case "belse":
        browser.elsewhere = ((Number) m.get("n")).intValue();
        return;
      case "bpauseHere":
        browser.pauseHere();
        return;
      case "bprincipalIs":
        engine.browserPrincipalHeard(browser, (String) m.get("principal"));
        return;
      default:
    }
  }

  /** The holder could not be reached or said no: the lease is asked again after a while. */
  private void retryLater() {
    if (closed) {
      return;
    }
    entry.hub.host.job(this::stale);
    if (!retrying.compareAndSet(false, true)) {
      // One is scheduled already: a link that goes fails its open and tells the stub, and both end here.
      return;
    }
    engine.afterMillis(Math.max(500, peers.cluster.term().toMillis() / 3), () -> engine.work.execute(this, () -> {
      retrying.set(false);
      try {
        owner = engine.leases().acquire(store, peers.self, peers.cluster.term()).holder;
        if (owner.equals(peers.self)) {
          engine.openOwned(store, type, key, keyType, engine.leases().acquire(store, peers.self, peers.cluster.term()));
        }
      } catch (RuntimeException e) {
        engine.log(System.Logger.Level.WARNING, "asking who holds " + entry.describe() + " failed", e);
      }
      connect();
    }, () -> {
      retrying.set(false);
      retryLater();
    }));
  }

  /** Lane-only. A page here reads the value at address: the holder sends it. */
  void subscribe(String address) {
    if (subscribed.add(address) && live) {
      link.send(Peers.message("sub", "store", store, "gen", generation, "addr", address));
    }
  }

  /** A page here reset an errored(...) around the value at address, which failed to load: the holder loads it again. */
  void retry(String address) {
    Link l = link;
    if (live && l != null) {
      l.send(Peers.message("retry", "store", store, "gen", generation, "addr", address));
    }
  }

  /** Lane-only. Nothing here reads it any more. */
  void unsubscribe(String address) {
    if (subscribed.remove(address) && live) {
      link.send(Peers.message("unsub", "store", store, "gen", generation, "addr", address));
    }
  }

  /** A revision from the holder. Any thread. */
  @SuppressWarnings("unchecked")
  void onRevision(Map<String, Object> m) {
    if (!m.get("gen").equals(generation)) {
      return;
    }
    long revision = ((Number) m.get("revision")).longValue();
    List<Object> updates = (List<Object>) m.get("updates");
    entry.hub.host.job(() -> {
      for (Object u : updates) {
        Map<String, Object> update = (Map<String, Object>) u;
        Stubbed cell = cells.get((String) update.get("addr"));
        if (cell != null) {
          Published.State state = state(cell, (Map<String, Object>) update.get("s"), revision);
          if (state != null) {
            cell.feed().accept(state);
          } else {
            // Changes from a revision it does not have: the whole value comes again.
            String address = (String) update.get("addr");
            if (subscribed.remove(address) && live) {
              link.send(Peers.message("unsub", "store", store, "gen", generation, "addr", address));
            }
            subscribe(address);
          }
        }
      }
      // After this job's end, when the stub has published them to its pages.
      for (java.util.Iterator<Map.Entry<Map<String, Long>, Runnable>> it = waitingFor.iterator(); it.hasNext(); ) {
        Map.Entry<Map<String, Long>, Runnable> waiting = it.next();
        if (has(waiting.getKey())) {
          it.remove();
          entry.hub.host.later(waiting.getValue());
        }
      }
    });
  }

  @SuppressWarnings("unchecked")
  private Published.State state(Stubbed cell, Map<String, Object> s, long revision) {
    boolean has = Boolean.TRUE.equals(s.get("has"));
    Object value = null;
    String error = (String) s.get("e");
    Throwable failure = error == null ? null : new IllegalStateException(error);
    if (has && s.get("c") != null) {
      // What changed since revision cf, applied to the snapshot this server has of it (ADR 0037).
      long from = ((Number) s.get("cf")).longValue();
      Feed feed = cell.feed();
      Object before = feed.value();
      if (feed.revision() != from || before == null) {
        return null;
      }
      try {
        String address = cell.cell().address;
        j2act.internal.store.Changes changes = j2act.internal.store.Changes.unwire((List<Object>) s.get("c"),
          Ops.typeOf(entry.storeAt(address), address), engine.json::read);
        return new Published.State(true, changes.onto(before), Boolean.TRUE.equals(s.get("p")), null,
          Boolean.TRUE.equals(s.get("f")), revision).withChanges(changes, from);
      } catch (RuntimeException e) {
        engine.log(System.Logger.Level.DEBUG, "changes of " + cell.cell().address + " did not apply; the value comes"
          + " again", e);
        return null;
      }
    }
    if (has) {
      try {
        value = engine.json.read((String) s.get("v"), Ops.typeOf(entry.storeAt(cell.cell().address), cell.cell().address));
      } catch (RuntimeException e) {
        has = false;
        failure = e;
      }
    }
    return new Published.State(has, value, Boolean.TRUE.equals(s.get("p")), failure, Boolean.TRUE.equals(s.get("f")),
      revision);
  }

  /** The holder ended the store, or lost it. Any thread. */
  void onGone(Map<String, Object> m) {
    if (m.get("gen").equals(generation)) {
      live = false;
      retryLater();
    }
  }

  /**
   * The holder stopped and handed the store to another server, the same instance there (ADR 0037): this stub goes on
   * with that one at once, and what it sent and was not applied goes there.
   */
  void onMoved(Map<String, Object> m) {
    if (m.get("gen").equals(generation)) {
      live = false;
      owner = Node.at((String) m.get("holder"));
      connect();
    }
  }

  /** A link went: if it was the one to the holder, the store is out of reach until the lease is asked again. */
  void lost(Link l) {
    if (l == link) {
      live = false;
      retryLater();
    }
  }

  /** Lane-only. Every value shows what it had, as pending. */
  private void stale() {
    for (Stubbed cell : cells.values()) {
      cell.feed().stale();
    }
  }

  // ---- checks of what a click was rendered from

  /** How a click waits for the stubs to have what their holders have changed since: run(then) runs then after it. */
  interface Behind {
    void run(Runnable then);
  }

  /**
   * Asks the servers holding these reads' stores whether the parts are still what the stubs have, at the revisions the
   * stubs have them. Completes with null when they all hold, or with what waits until the stubs have the revisions
   * that changed them.
   */
  @SuppressWarnings("unchecked")
  static CompletableFuture<Behind> check(List<SharedRead> reads) {
    Map<Stub, List<SharedRead>> byStub = new LinkedHashMap<>();
    for (SharedRead read : reads) {
      Stub stub = read.source.tab.cluster.stub;
      byStub.computeIfAbsent(stub, s -> new ArrayList<>()).add(read);
    }
    List<CompletableFuture<Map<Stub, Map<String, Long>>>> asked = new ArrayList<>();
    for (Map.Entry<Stub, List<SharedRead>> e : byStub.entrySet()) {
      asked.add(e.getKey().ask(e.getValue()));
    }
    return CompletableFuture.allOf(asked.toArray(new CompletableFuture<?>[0])).thenApply(v -> {
      Map<Stub, Map<String, Long>> behind = new LinkedHashMap<>();
      for (CompletableFuture<Map<Stub, Map<String, Long>>> a : asked) {
        behind.putAll(a.join());
      }
      if (behind.isEmpty()) {
        return null;
      }
      return then -> {
        // Each stub counts down on its own hub's lane, so two can at once.
        java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger(behind.size());
        behind.forEach((stub, revisions) -> stub.whenAt(revisions, () -> {
          if (left.decrementAndGet() == 0) {
            then.run();
          }
        }));
      };
    });
  }

  private CompletableFuture<Map<Stub, Map<String, Long>>> ask(List<SharedRead> reads) {
    if (!live) {
      return CompletableFuture.completedFuture(java.util.Collections.emptyMap());
    }
    List<Object> out = new ArrayList<>();
    for (SharedRead read : reads) {
      Stubbed cell = cells.get(read.source.address);
      if (cell == null) {
        continue;
      }
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("addr", read.source.address);
      r.put("kind", (long) read.kind());
      r.put("revision", cell.feed().revision());
      if (read.keys() != null) {
        List<Object> keys = new ArrayList<>();
        for (Object key : read.keys()) {
          Object wired = j2act.internal.store.Paths.wire(key);
          keys.add(wired instanceof String || wired instanceof Number || wired instanceof Boolean || wired == null
            || wired instanceof Map ? wired : String.valueOf(wired));
        }
        r.put("keys", keys);
      }
      out.add(r);
    }
    Map<String, Object> m = Peers.message("check", "store", store, "gen", generation);
    m.put("reads", out);
    return peers.ask(link, m).handle((answer, error) -> {
      if (error != null || answer == null || answer.get("changed") == null) {
        // No answer: the store is out of reach, and its writes fail anyway.
        return java.util.Collections.<Stub, Map<String, Long>>emptyMap();
      }
      Map<String, Long> changed = new LinkedHashMap<>();
      for (Object c : (List<Object>) answer.get("changed")) {
        Map<String, Object> one = (Map<String, Object>) c;
        changed.put((String) one.get("addr"), ((Number) one.get("revision")).longValue());
      }
      return changed.isEmpty() ? java.util.Collections.<Stub, Map<String, Long>>emptyMap()
        : java.util.Collections.singletonMap(this, changed);
    });
  }

  /** Waiting for revisions of the holder's, with what runs once the stub has them. Lane-only. */
  private final List<Map.Entry<Map<String, Long>, Runnable>> waitingFor = new ArrayList<>();

  /**
   * Runs then once the stub has these revisions of its values, on its own lane, or once the store started anew and
   * no revision of the start before will come.
   */
  void whenAt(Map<String, Long> revisions, Runnable then) {
    entry.hub.host.job(() -> {
      if (has(revisions)) {
        then.run();
      } else {
        waitingFor.add(new java.util.AbstractMap.SimpleImmutableEntry<>(revisions, then));
      }
    });
  }

  private boolean has(Map<String, Long> revisions) {
    for (Map.Entry<String, Long> e : revisions.entrySet()) {
      Stubbed cell = cells.get(e.getKey());
      if (cell != null && cell.feed().revision() < e.getValue()) {
        return false;
      }
    }
    return true;
  }

  // ---- writes

  /** Lane-only. A write of this job's, to go with the job's others. */
  void op(Map<String, Object> op) {
    ops.add(op);
  }

  /** Lane-only. onStore's body, to run on the holder with the store. */
  void call(Store store, Object body) {
    ops.add(Ops.call(store, body, engine));
  }

  /** Lane-only, at the end of a job: its writes go to the holder as one batch. */
  void flush() {
    if (ops.isEmpty()) {
      return;
    }
    List<Map<String, Object>> batch = ops;
    ops = new ArrayList<>();
    // Numbered for this server's life, not the stub's: a stub made again for a store the holder kept must not reuse
    // an id it still answers as applied.
    String id = peers.self.id() + ":" + store + ":" + peers.batchIds.incrementAndGet();
    CompletableFuture<Void> answered = new CompletableFuture<>();
    SENT.set(answered);
    long deadline = System.currentTimeMillis() + peers.cluster.callTimeout().toMillis();
    send(id, batch, answered, deadline, generation);
  }

  /** The answer the batch a job on this thread just sent will get, once; null if it sent none. */
  static CompletableFuture<Void> takeSent() {
    CompletableFuture<Void> b = SENT.get();
    SENT.remove();
    return b;
  }

  /**
   * Sends a batch until the holder answers, the same id each time, so it is applied once however often it went; past
   * the deadline, or once the store started anew, its outcome is unknown and what made it fails.
   */
  private void send(String id, List<Map<String, Object>> batch, CompletableFuture<Void> answered, long deadline,
      String gen) {
    if (System.currentTimeMillis() > deadline || gen == null || !gen.equals(generation)) {
      fail(answered, "the server holding " + entry.describe() + " did not answer in " + peers.cluster.callTimeout()
        + ", so whether the writes landed is not known (ADR 0037)");
      return;
    }
    if (!live) {
      engine.afterMillis(200, () -> send(id, batch, answered, deadline, gen));
      return;
    }
    Map<String, Object> m = Peers.message("batch", "store", store, "gen", gen, "id", id);
    m.put("ops", new ArrayList<>(batch));
    peers.ask(link, m).whenComplete((answer, error) -> {
      if (error != null || Boolean.TRUE.equals(answer.get("moved"))) {
        // Lost on the way, or not applied as the store moved: again, to whichever server has it then.
        engine.afterMillis(200, () -> send(id, batch, answered, deadline, gen));
      } else if (Boolean.TRUE.equals(answer.get("ok"))) {
        // On the stub's lane, after the revision the holder sent before this answer.
        entry.hub.host.job(() -> answered.complete(null));
      } else {
        fail(answered, "the server holding " + entry.describe() + " refused the writes: " + answer.get("error"));
      }
    });
  }

  private void fail(CompletableFuture<Void> answered, String why) {
    engine.log(System.Logger.Level.WARNING, why, null);
    entry.hub.host.job(() -> answered.completeExceptionally(new IllegalStateException(why)));
  }

  /** The store ends here: the holder hears this server lets go. */
  void close() {
    closed = true;
    Link l = link;
    if (live && l != null) {
      l.send(Peers.message("close", "store", store, "gen", generation, "opener", opener));
    }
  }

  static Map<String, Object> keyed(Object... keysAndValues) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      m.put((String) keysAndValues[i], keysAndValues[i + 1]);
    }
    return m;
  }
}
