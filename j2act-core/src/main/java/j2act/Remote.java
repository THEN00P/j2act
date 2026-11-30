package j2act;

import j2act.cluster.Node;
import j2act.cluster.SharedLeases;
import j2act.internal.json.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The shared stores this server holds for the cluster (ADR 0037), as other servers reach them: what they open, the
 * values they subscribe to, sent once per server for all its pages, and their batches of writes, each applied at most
 * once however often it comes. A lease says this server holds a store; it renews it while it has the store, and when
 * it cannot, the store ends here and its readers hear it is gone.
 */
final class Remote {

  private final Peers peers;
  private final J2Act engine;

  /** A store held here for the cluster. */
  static final class Owned {
    final String store;
    final SharedHub entry;
    volatile SharedLeases.Lease lease;
    /** Per server, what reads its values here. */
    final Map<Link, Reader> readers = new ConcurrentHashMap<>();
    /**
     * Per server, the stubs there that opened the store and did not close it, by the id each opens it with: an open
     * that comes again, as after one whose answer came too late, holds nothing more.
     */
    final Map<Link, java.util.Set<String>> holds = new ConcurrentHashMap<>();
    /** Batches by id, applied or being applied, with their answer, while their sender may send them again. */
    final Recent batches;

    /**
     * The batches applied here by id, with when and how they went, while their senders may send them again, so a
     * server the store moves to answers one that comes again as this one did, a failure as a failure. Lane-only, the
     * store's: recorded in the job that applied the batch, so a store that moves has every batch it applied.
     */
    final java.util.LinkedHashMap<String, Applied> applied = new java.util.LinkedHashMap<>();
    private final long keepMillis;
    Owned(String store, SharedHub entry, SharedLeases.Lease lease, long keepMillis) {
      this.store = store;
      this.entry = entry;
      this.lease = lease;
      this.keepMillis = keepMillis;
      this.batches = new Recent(keepMillis);
    }

    void applied(String id, String error) {
      long now = System.currentTimeMillis();
      applied.put(id, new Applied(now, error));
      for (java.util.Iterator<Applied> it = applied.values().iterator(); it.hasNext(); ) {
        if (it.next().at > now - keepMillis) {
          break;
        }
        it.remove();
      }
    }
  }

  /** A batch applied: when, and the error of the write that threw, or null when all of them landed. */
  static final class Applied {
    final long at;
    final String error;

    Applied(long at, String error) {
      this.at = at;
      this.error = error;
    }
  }

  /** The answer to a batch that was applied, as its sender gets it, here or from a server the store moved to. */
  static Map<String, Object> appliedAnswer(String error) {
    return Peers.message("result", "ok", error == null, "error", error);
  }

  /**
   * Batches by id with their answers, kept until no sender sends them again (ADR 0037): a batch being applied is never
   * dropped, and one answered stays for longer than a sender tries, however many come meanwhile. Any thread.
   */
  static final class Recent {
    private static final class Entry {
      final CompletableFuture<Map<String, Object>> answer;
      final long since;
      volatile long answeredAt = Long.MAX_VALUE;

      Entry(CompletableFuture<Map<String, Object>> answer, long since) {
        this.answer = answer;
        this.since = since;
      }
    }

    private final long keepMillis;
    private final LinkedHashMap<String, Entry> byId = new LinkedHashMap<>();

    Recent(long keepMillis) {
      this.keepMillis = keepMillis;
    }

    /** The answer of the batch with this id, if it came before; else answer is its answer from now on, and null. */
    synchronized CompletableFuture<Map<String, Object>> putIfAbsent(String id,
        CompletableFuture<Map<String, Object>> answer) {
      long now = System.currentTimeMillis();
      drop(now);
      Entry had = byId.get(id);
      if (had != null) {
        return had.answer;
      }
      Entry entry = new Entry(answer, now);
      byId.put(id, entry);
      answer.whenComplete((a, e) -> entry.answeredAt = System.currentTimeMillis());
      return null;
    }

    synchronized void remove(String id, CompletableFuture<Map<String, Object>> answer) {
      Entry had = byId.get(id);
      if (had != null && had.answer == answer) {
        byId.remove(id);
      }
    }

    /** Those answered longer ago than any sender tries, oldest first, up to the first that came since. */
    private void drop(long now) {
      for (java.util.Iterator<Entry> it = byId.values().iterator(); it.hasNext(); ) {
        Entry e = it.next();
        if (e.since > now - keepMillis) {
          break;
        }
        if (e.answeredAt <= now - keepMillis) {
          it.remove();
        }
      }
    }
  }

  private final Map<String, Owned> owned = new ConcurrentHashMap<>();

  Remote(Peers peers) {
    this.peers = peers;
    this.engine = peers.engine;
  }

  /** A store this server holds now, by its lease; renewed while it lives here. */
  void own(String store, SharedHub entry, SharedLeases.Lease lease) {
    own(store, entry, lease, java.util.Collections.emptyMap());
  }

  /**
   * The same, for a store that moved here: the batches the server it came from applied, by id with the error of each
   * that failed or null, are answered as they went there.
   */
  void own(String store, SharedHub entry, SharedLeases.Lease lease, Map<String, String> applied) {
    Owned o = new Owned(store, entry, lease, keepMillis());
    applied.forEach((id, error) -> {
      o.applied(id, error);
      o.batches.putIfAbsent(id, CompletableFuture.completedFuture(appliedAnswer(error)));
    });
    owned.put(store, o);
    renewLater(o);
    watch(o);
  }

  Owned owned(String store) {
    return owned.get(store);
  }

  /**
   * How long a batch's id is kept: longer than a sender sends it again (Stub.send, until its call's timeout), with
   * room for a clock or a queue that runs late.
   */
  private long keepMillis() {
    return Math.max(60_000, 3 * peers.cluster.callTimeout().toMillis());
  }

  /** How long before a lease's term ends the store stops here: a clock that runs a little apart must not see two holders. */
  private long margin() {
    return Math.min(1000, peers.cluster.term().toMillis() / 10);
  }

  /** Whether o's lease, as far as this server can tell, is still its own to write under. */
  private boolean leaseLasts(Owned o) {
    return System.currentTimeMillis() < o.lease.expiresAt - margin();
  }

  /**
   * Ends the store here when its lease's term runs out unrenewed, whatever kept the renewal from happening: a thread
   * pool that refused it, a call that hangs past the term. From then on another server may hold it (ADR 0037).
   */
  private void watch(Owned o) {
    engine.afterMillis(Math.max(0, o.lease.expiresAt - margin() - System.currentTimeMillis()), () -> {
      if (owned.get(o.store) != o) {
        return;
      }
      if (leaseLasts(o)) {
        watch(o);
        return;
      }
      engine.log(System.Logger.Level.WARNING, "the lease of " + o.entry.describe() + " ran out unrenewed; it ends here",
        null);
      lose(o);
    });
  }

  private void renewLater(Owned o) {
    renewLater(o, Math.max(200, peers.cluster.term().toMillis() / 3));
  }

  /**
   * Renews the lease after delay. A renewal that fails, as on a database's or a home's blip, or that finds no thread
   * to run on, is tried again while the term lasts; the store ends here when the lease is refused, or its term runs
   * out first, after which another server may hold it (ADR 0037).
   */
  private void renewLater(Owned o, long delay) {
    engine.afterMillis(delay, () -> engine.work.execute(this, () -> renew(o),
      () -> renewFailed(o, new IllegalStateException("no thread to renew the lease on"))));
  }

  private void renew(Owned o) {
    if (owned.get(o.store) != o) {
      return;
    }
    // Its term counts from before it was asked: the lease's keeper counted it from when the renewal reached it.
    long asked = System.currentTimeMillis();
    boolean kept;
    try {
      kept = engine.leases().renew(o.lease, peers.cluster.term());
    } catch (RuntimeException e) {
      renewFailed(o, e);
      return;
    }
    if (kept) {
      o.lease = new SharedLeases.Lease(o.lease.store, o.lease.holder, o.lease.epoch, asked + peers.cluster.term().toMillis());
      renewLater(o);
    } else {
      // Another server may hold it now: what is here is no longer the store (ADR 0037).
      engine.log(System.Logger.Level.WARNING, "the lease of " + o.entry.describe() + " is gone; it ends here", null);
      lose(o);
    }
  }

  private void renewFailed(Owned o, RuntimeException e) {
    if (owned.get(o.store) != o) {
      return;
    }
    long left = o.lease.expiresAt - margin() - System.currentTimeMillis();
    if (left > 0) {
      engine.log(System.Logger.Level.WARNING, "renewing the lease of " + o.entry.describe() + " failed; trying"
        + " again while its term lasts", e);
      renewLater(o, Math.max(100, Math.min(left / 3, peers.cluster.term().toMillis() / 3)));
      return;
    }
    engine.log(System.Logger.Level.WARNING, "renewing the lease of " + o.entry.describe() + " failed; it ends here", e);
    lose(o);
  }

  /** The store ends here: its lease goes, and its readers hear it is gone. */
  void ended(SharedHub entry) {
    for (Owned o : new ArrayList<>(owned.values())) {
      if (o.entry == entry) {
        // Pending from now on: a store opened here again meanwhile gets its lease once this one let go of it, anew,
        // and never the lease this release would end under it.
        CompletableFuture<Void> done = new CompletableFuture<>();
        releasing.put(o.store, done);
        owned.remove(o.store, o);
        Runnable finished = () -> {
          releasing.remove(o.store, done);
          done.complete(null);
        };
        engine.work.execute(this, () -> {
          try {
            engine.leases().release(o.lease);
          } catch (RuntimeException e) {
            engine.log(System.Logger.Level.WARNING, "releasing a lease failed", e);
          } finally {
            finished.run();
          }
        }, finished);
        tellGone(o);
      }
    }
  }

  /** Releases of leases of stores that ended here, by store, while they are on their way. */
  private final Map<String, CompletableFuture<Void>> releasing = new ConcurrentHashMap<>();

  /**
   * Blocking. The lease of store, for this server if nobody holds it: once a release of it this server has on its way
   * landed, so a store made here again holds a lease of its own, not one about to be released (ADR 0037).
   */
  SharedLeases.Lease acquire(String store) {
    CompletableFuture<Void> pending = releasing.get(store);
    if (pending != null) {
      try {
        pending.get(peers.cluster.callTimeout().toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
      } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException e) {
        // It still goes on: the lease it gets then is that one, which the release ends; renewing it says so.
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    return engine.leases().acquire(store, peers.self, peers.cluster.term());
  }

  private void lose(Owned o) {
    owned.remove(o.store, o);
    tellGone(o);
    engine.endShared(o.entry);
    // Its pages here mount again, and find the store where its lease is now.
    engine.remountUsers(o.entry);
  }

  private void tellGone(Owned o) {
    for (Link link : o.readers.keySet()) {
      link.send(Peers.message("gone", "store", o.store, "gen", o.entry.generation));
    }
    for (Link link : o.holds.keySet()) {
      if (!o.readers.containsKey(link)) {
        link.send(Peers.message("gone", "store", o.store, "gen", o.entry.generation));
      }
    }
  }

  void close() {
    for (Owned o : new ArrayList<>(owned.values())) {
      tellGone(o);
      try {
        engine.leases().release(o.lease);
      } catch (RuntimeException e) {
        // closing anyway
      }
    }
    owned.clear();
  }

  /** The browsers whose stores this server holds for the cluster. */
  List<Browser> browsersHeld() {
    List<Browser> held = new ArrayList<>();
    for (Owned o : owned.values()) {
      if (o.entry.browser != null) {
        held.add(o.entry.browser);
      }
    }
    return held;
  }

  /** What this server holds now, for a home server asking who holds a store. */
  SharedLeases.Lease leaseOf(String store) {
    Owned o = owned.get(store);
    return o == null ? null : o.lease;
  }

  // ---- moving a store as this server stops (ADR 0037)

  /**
   * This server stops: each store it holds moves to another server up now, with its values, before close() ends it
   * here, so a rolling deploy keeps a room's messages and not only its Retained State. A store that could not move by
   * the deadline ends here as before, saving its Retained State.
   */
  void handOff(long deadlineNanos) {
    // Those counted out too: a socket this server's own web server closed as it stops counts a server out that is up.
    if (owned.isEmpty()) {
      return;
    }
    java.util.Set<Node> others = new java.util.LinkedHashSet<>(peers.live());
    others.addAll(peers.everyOther());
    others.remove(peers.self);
    if (others.isEmpty()) {
      return;
    }
    List<CompletableFuture<Void>> moves = new ArrayList<>();
    for (Owned o : new ArrayList<>(owned.values())) {
      moves.add(moveToOneOf(o, new ArrayList<>(others)).exceptionally(e -> {
        engine.log(System.Logger.Level.WARNING, o.entry.describe() + " could not move to another server; it ends"
          + " here with its Retained State", e);
        o.entry.moving = false;
        return null;
      }));
    }
    try {
      CompletableFuture.allOf(moves.toArray(new CompletableFuture<?>[0]))
        .get(Math.max(0, deadlineNanos - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS);
    } catch (java.util.concurrent.TimeoutException e) {
      engine.log(System.Logger.Level.WARNING, "not every shared store moved before the server stopped", null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.util.concurrent.ExecutionException e) {
      // each logged its own
    }
  }

  /**
   * Freezes the store, then gives it to the first of candidates, in the order its id hashes with theirs, that answers:
   * so the stores of a server that stops spread over the others, each the same way on every try.
   */
  private CompletableFuture<Void> moveToOneOf(Owned o, List<Node> candidates) {
    CompletableFuture<Map<String, Object>> frozen = new CompletableFuture<>();
    o.entry.hub.host.job(() -> {
      try {
        frozen.complete(freeze(o));
      } catch (RuntimeException | Error e) {
        frozen.completeExceptionally(e);
      }
    });
    List<Node> order = new ArrayList<>();
    List<Node> left = new ArrayList<>(candidates);
    while (!left.isEmpty()) {
      Node next = peers.homeLeases.home(o.store, left);
      order.add(next);
      left.remove(next);
    }
    return frozen.thenCompose(state -> {
      CompletableFuture<Void> moved = new CompletableFuture<>();
      engine.work.execute(this, () -> {
        try {
          moved.complete(give(o, state, order));
        } catch (RuntimeException e) {
          moved.completeExceptionally(e);
        }
      }, () -> moved.completeExceptionally(new IllegalStateException("no thread to move it on")));
      return moved;
    });
  }

  /** Blocking. The store goes to the first server of order that answers; the lease goes only to one that did. */
  private Void give(Owned o, Map<String, Object> state, List<Node> order) {
    RuntimeException last = null;
    for (Node to : order) {
      Link link;
      try {
        link = peers.link(to);
        // Up and answering, before the lease is its: a lease given to a server that is gone helps nobody.
        peers.await(peers.ask(link, Peers.message("who", "store", o.store)));
      } catch (RuntimeException e) {
        last = e;
        continue;
      }
      SharedLeases.Lease next = engine.leases().handOver(o.lease, to, peers.cluster.term());
      if (next == null) {
        throw new IllegalStateException("its lease is no longer this server's");
      }
      Map<String, Object> take = new LinkedHashMap<>(state);
      take.put("epoch", next.epoch);
      take.put("expires", next.expiresAt);
      RuntimeException failed = null;
      try {
        Map<String, Object> answer = peers.await(peers.ask(link, take));
        if (!Boolean.TRUE.equals(answer.get("ok"))) {
          failed = new IllegalStateException(to + " did not take it: " + answer.get("error"));
        }
      } catch (RuntimeException e) {
        // No answer: it may have taken the store. It says now, and if it has not started to, it never will.
        Boolean took = untake(link, o.store, next.epoch);
        if (took == null) {
          // Not known: the lease stays where it went, and the store ends here as after a crash there, its
          // Retained State saved. Were it given to another server, two could hold it.
          throw new IllegalStateException(to + " did not say whether it took " + o.entry.describe() + ", so it"
            + " goes nowhere else", e);
        }
        if (!took) {
          failed = e;
        }
      }
      if (failed != null) {
        // The lease comes back here, and the next server is asked: a lease where the store is not helps nobody.
        SharedLeases.Lease back = engine.leases().handOver(next, peers.self, peers.cluster.term());
        if (back != null) {
          o.lease = back;
          last = failed;
          continue;
        }
        // It could not come back, so the server it went to has it: it took the store after all if it says it holds.
        if (!holds(link, o.store)) {
          throw failed;
        }
      }
      owned.remove(o.store, o);
      o.entry.handedOff = true;
      tellMoved(o, to);
      engine.endShared(o.entry);
      return null;
    }
    throw last != null ? last : new IllegalStateException("no other server answered");
  }

  /**
   * Blocking. Asks the server a take went to without an answer whether it took the store at epoch, and makes it refuse
   * that take from now on if it has not started it: true when it took it, false when it never will, null when it is
   * taking it still or did not answer.
   */
  private Boolean untake(Link link, String store, long epoch) {
    try {
      Map<String, Object> answer = peers.await(peers.ask(link, Peers.message("untake", "store", store, "epoch",
        epoch)));
      return Boolean.TRUE.equals(answer.get("taking")) ? null : Boolean.TRUE.equals(answer.get("held"));
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Takes that were called off, by store, with the epoch each came with and when: one that arrives late is refused.
   * Guarded by the store's lock in takeLocks.
   */
  private final Map<String, long[]> untaken = new ConcurrentHashMap<>();
  /** The stores being taken here now. Guarded by the store's lock in takeLocks. */
  private final java.util.Set<String> taking = ConcurrentHashMap.newKeySet();
  /** A take's start and the question whether it came are one at a time per store. */
  private final Object[] takeLocks = new Object[64];

  {
    for (int i = 0; i < takeLocks.length; i++) {
      takeLocks[i] = new Object();
    }
  }

  private Object takeLock(String store) {
    return takeLocks[Math.floorMod(store.hashCode(), takeLocks.length)];
  }

  /** The other end of untake(...). */
  private void untake(Link link, Map<String, Object> m) {
    String store = (String) m.get("store");
    long epoch = ((Number) m.get("epoch")).longValue();
    boolean held;
    boolean busy;
    synchronized (takeLock(store)) {
      Owned o = owned.get(store);
      held = o != null && o.lease.epoch >= epoch;
      busy = !held && taking.contains(store);
      if (!held && !busy) {
        long now = System.currentTimeMillis();
        untaken.values().removeIf(e -> e[1] < now - keepMillis());
        untaken.put(store, new long[] {epoch, now});
      }
    }
    link.send(Peers.answer(m, "held", held, "taking", busy));
  }

  /** Blocking. Whether the server at the end of link says it holds store. */
  private boolean holds(Link link, String store) {
    try {
      return Boolean.TRUE.equals(peers.await(peers.ask(link, Peers.message("who", "store", store))).get("held"));
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * Lane-only, the store's. Stops it here: no revision goes to another server from now on, nor is a batch applied,
   * and what it has goes in one message, its plain values as JSON beside its Retained State. What is computed from them
   * computes again where it goes.
   */
  private Map<String, Object> freeze(Owned o) {
    o.entry.moving = true;
    Tab hub = o.entry.hub;
    ReactiveHost host = hub.host;
    hub.snapshot.persisting();
    for (Reader reader : o.readers.values()) {
      host.published().forget(reader);
    }
    Map<String, String> values = new LinkedHashMap<>();
    // What came with it from a server before and was not asked for yet, as a browser's store no tab here opened: it
    // goes on as it came; what is here now goes over it.
    Map<String, String> notYetAsked = hub.handed;
    if (notYetAsked != null) {
      values.putAll(notYetAsked);
    }
    for (Cell cell : hub.cells.values()) {
      Object value;
      if (cell.disposed || cell.owner == null || cell.owner.store == null) {
        // The hub's own cells, as its route, are not the store's.
        continue;
      }
      if (cell instanceof ValueCell && ((ValueCell) cell).plain() && ((ValueCell) cell).retainedName == null) {
        value = ((ValueCell) cell).committed();
      } else if (cell instanceof StoreCell && ((StoreCell) cell).deriveNode() == null) {
        value = ((StoreCell) cell).snapshotHere();
      } else {
        continue;
      }
      try {
        values.put(cell.address, engine.json.write(value));
      } catch (RuntimeException e) {
        engine.log(System.Logger.Level.WARNING, cell.address + " of " + o.entry.describe() + " cannot be written as"
          + " JSON, so it starts from its initial value on the server the store moves to", e);
      }
    }
    Map<String, String> applied = new LinkedHashMap<>();
    o.applied.forEach((id, a) -> applied.put(id, a.error));
    SharedHub e = o.entry;
    SharedHub.Handed handed;
    if (e.browser != null) {
      String principal;
      synchronized (e.browser) {
        principal = e.browser.principal;
      }
      handed = new SharedHub.Handed(SharedHub.Handed.BROWSER, e.browser.id, null, e.browser.storageId, principal,
        authJson(hub.currentAuth()), e.generation, host.published().revision, values,
        new LinkedHashMap<>(hub.snapshot.values()), applied);
    } else {
      handed = new SharedHub.Handed(e.type.getName(), e.key == Store.APPLICATION ? null : engine.json.write(e.key),
        e.key == Store.APPLICATION ? null : e.key.getClass().getName(), null, null, null, e.generation,
        host.published().revision, values, new LinkedHashMap<>(hub.snapshot.values()), applied);
    }
    Map<String, Object> m = handed.wire();
    m.put("store", o.store);
    return m;
  }

  /** The servers that read or hold the store go on with the one it moved to. */
  private void tellMoved(Owned o, Node to) {
    java.util.Set<Link> told = new java.util.HashSet<>();
    told.addAll(o.readers.keySet());
    told.addAll(o.holds.keySet());
    for (Link link : told) {
      link.send(Peers.message("moved", "store", o.store, "gen", o.entry.generation, "holder", to.url()));
    }
  }

  /** Another server stops and hands this one a store it held, with its values (ADR 0037). */
  private void take(Link link, Map<String, Object> m) {
    try {
      SharedLeases.Lease lease = new SharedLeases.Lease((String) m.get("store"), peers.self,
        ((Number) m.get("epoch")).longValue(), ((Number) m.get("expires")).longValue());
      synchronized (takeLock(lease.store)) {
        long[] off = untaken.get(lease.store);
        if (off != null && off[0] >= lease.epoch) {
          throw new IllegalStateException("the server that stopped called this take off");
        }
        taking.add(lease.store);
      }
      try {
        engine.take(lease, SharedHub.Handed.read(m));
      } finally {
        synchronized (takeLock(lease.store)) {
          taking.remove(lease.store);
        }
      }
      link.send(Peers.answer(m, "ok", true));
    } catch (RuntimeException e) {
      engine.log(System.Logger.Level.WARNING, "a store another server handed this one could not start here", e);
      link.send(Peers.answer(m, "ok", false, "error", e.getMessage()));
    }
  }

  // ---- what other servers send

  @SuppressWarnings("unchecked")
  void dispatch(Link link, String type, Map<String, Object> m) {
    switch (type) {
      case "open":
        engine.work.execute(this, () -> open(link, m), () -> { });
        return;
      case "close": {
        Owned o = live(m);
        if (o != null) {
          letGo(o, link, (String) m.get("opener"));
        }
        return;
      }
      case "sub":
        subscribe(link, m);
        return;
      case "retry":
        retry(m);
        return;
      case "unsub":
        unsubscribe(link, m);
        return;
      case "batch":
        engine.work.execute(this, () -> batch(link, m), () -> { });
        return;
      case "check":
        check(link, m);
        return;
      case "take":
        engine.work.execute(this, () -> take(link, m), () -> { });
        return;
      case "untake":
        engine.work.execute(this, () -> untake(link, m), () -> { });
        return;
      case "btabs":
      case "bpause":
      case "bprincipal":
      case "blive":
        browserMessage(link, type, m);
        return;
      default:
        peers.engine.stub(link, type, m);
    }
  }

  /** The store, if it lives here as the generation the message names. */
  private Owned live(Map<String, Object> m) {
    Owned o = owned.get((String) m.get("store"));
    return o != null && o.entry.generation.equals(m.get("gen")) ? o : null;
  }

  private void open(Link link, Map<String, Object> m) {
    String store = (String) m.get("store");
    Owned o = owned.get(store);
    if (o == null) {
      SharedLeases.Lease lease = acquire(store);
      if (!lease.holder.equals(peers.self)) {
        link.send(Peers.answer(m, "ok", false, "holder", lease.holder.url()));
        return;
      }
      try {
        if ("browser".equals(m.get("type"))) {
          if (!engine.openBrowserHere(store, (String) m.get("key"), (String) m.get("storage"),
              (String) m.get("principal"), authOf(m.get("auth")), lease)) {
            link.send(Peers.answer(m, "ok", false, "elsewhere", true));
            return;
          }
        } else {
          engine.openOwned(store, (String) m.get("type"), (String) m.get("key"), (String) m.get("keyType"), lease);
        }
      } catch (RuntimeException e) {
        link.send(Peers.answer(m, "ok", false, "error", e.getMessage()));
        return;
      }
      o = owned.get(store);
    }
    if (o == null) {
      link.send(Peers.answer(m, "ok", false, "error", "the store could not start here"));
      return;
    }
    if (o.entry.moving) {
      link.send(Peers.answer(m, "ok", false, "error", "the store is moving to another server"));
      return;
    }
    if (!engine.holdShared(o.entry)) {
      link.send(Peers.answer(m, "ok", false, "error", "the store is ending here"));
      return;
    }
    String bound = null;
    Browser browser = o.entry.browser;
    if (browser != null) {
      // A browser is one principal's (ADR 0030): one of another's gets nothing of it, as on one server.
      String principal = (String) m.get("principal");
      synchronized (browser) {
        bound = browser.principal;
        if (bound == null && principal != null) {
          engine.recordPrincipal(browser, principal);
          bound = principal;
        }
      }
      if (bound != null && !bound.equals(principal)) {
        engine.letGoShared(o.entry);
        link.send(Peers.answer(m, "ok", false, "elsewhere", true));
        return;
      }
    }
    String opener = String.valueOf(m.get("opener"));
    if (!o.holds.computeIfAbsent(link, l -> ConcurrentHashMap.newKeySet()).add(opener)) {
      // That stub holds it already: this open, as one sent again after a late answer, holds nothing more.
      engine.letGoShared(o.entry);
    }
    if (link.gone) {
      // The link went while this open was on its way: what lost() let go of did not have this hold yet.
      java.util.Set<String> holds = o.holds.remove(link);
      for (int i = 0; holds != null && i < holds.size(); i++) {
        engine.letGoShared(o.entry);
      }
      return;
    }
    link.send(Peers.answer(m, "ok", true, "gen", o.entry.generation, "epoch", o.lease.epoch, "principal", bound));
  }

  // ---- browsers whose stores this server holds for the cluster (ADR 0037)

  /** The identity a browser's tabs have, as a holder's code reads it: name, roles and claims as JSON. */
  static String authJson(AuthCtx auth) {
    Map<String, Object> a = new LinkedHashMap<>();
    if (auth != null && !auth.isAnonymous()) {
      a.put("name", auth.name());
      a.put("roles", new ArrayList<Object>(auth.roles()));
      Map<String, Object> claims = new LinkedHashMap<>();
      for (String key : claimKeys(auth)) {
        Object value = auth.claim(key);
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) {
          claims.put(key, value);
        } else {
          claims.put(key, String.valueOf(value));
        }
      }
      a.put("claims", claims);
    }
    return json(a);
  }

  private static java.util.Set<String> claimKeys(AuthCtx auth) {
    return auth.claimKeys();
  }

  /** A hub's id in the cluster. */
  String storeOf(SharedHub entry) {
    return entry.browser != null ? J2Act.browserStoreId(entry.browser.id) : engine.sharedId(entry.type, entry.key);
  }

  @SuppressWarnings("unchecked")
  static AuthCtx authOf(Object json) {
    if (json == null) {
      return AuthCtx.anonymous();
    }
    Map<String, Object> a = (Map<String, Object>) Json.parse((String) json);
    if (a.get("name") == null) {
      return AuthCtx.anonymous();
    }
    java.util.Set<String> roles = new java.util.LinkedHashSet<>();
    for (Object role : (List<Object>) a.get("roles")) {
      roles.add((String) role);
    }
    Map<String, Object> claims = a.get("claims") == null ? java.util.Collections.emptyMap()
      : (Map<String, Object>) a.get("claims");
    return AuthCtx.of((String) a.get("name"), roles, claims);
  }

  /** Per server, how many tabs of a browser held here it has. */
  private final Map<String, Map<Link, Integer>> browserTabs = new ConcurrentHashMap<>();

  /** A browser's tabs on this server came or went: the holder hears, or as the holder, each server hears. */
  void tabsChanged(SharedHub entry, int count) {
    if (entry.stub != null) {
      entry.stub.tabs(count);
      return;
    }
    Owned o = owned.get(storeOf(entry));
    if (o != null) {
      tellTabs(o);
    }
  }

  /** As the holder: each server hears how many tabs of the browser the others have. */
  private void tellTabs(Owned o) {
    Map<Link, Integer> counts = browserTabs.getOrDefault(o.store, java.util.Collections.emptyMap());
    int total = o.entry.browser.tabs.size();
    for (int n : counts.values()) {
      total += n;
    }
    for (Map.Entry<Link, Integer> e : counts.entrySet()) {
      e.getKey().send(Peers.message("belse", "store", o.store, "gen", o.entry.generation, "n",
        (long) (total - e.getValue())));
    }
  }

  /** As the holder: a browser's tabs on other servers. */
  int tabsElsewhere(SharedHub entry) {
    int n = 0;
    for (int count : browserTabs.getOrDefault(storeOf(entry), java.util.Collections.emptyMap()).values()) {
      n += count;
    }
    return n;
  }

  /** browser().requestPause(): the other servers with tabs of it ask theirs; how many tabs they have. */
  int pauseElsewhere(SharedHub entry) {
    if (entry.stub != null) {
      entry.stub.pauseAll();
      return entry.browser.elsewhere;
    }
    String store = storeOf(entry);
    for (Link link : browserTabs.getOrDefault(store, java.util.Collections.emptyMap()).keySet()) {
      link.send(Peers.message("bpauseHere", "store", store, "gen", entry.generation));
    }
    return tabsElsewhere(entry);
  }

  /** As the holder: the browser is principal's now; the servers with tabs of it hear. */
  void principalIs(SharedHub entry, String principal) {
    Owned o = owned.get(storeOf(entry));
    if (o == null) {
      return;
    }
    java.util.Set<Link> told = new java.util.HashSet<>(o.holds.keySet());
    told.addAll(browserTabs.getOrDefault(o.store, java.util.Collections.emptyMap()).keySet());
    for (Link link : told) {
      link.send(Peers.message("bprincipalIs", "store", o.store, "gen", o.entry.generation, "principal", principal));
    }
  }

  /** What a server with tabs of a browser held here says of them. */
  private void browserMessage(Link link, String type, Map<String, Object> m) {
    Owned o = live(m);
    if (o == null || o.entry.browser == null) {
      return;
    }
    Browser browser = o.entry.browser;
    switch (type) {
      case "blive":
        browser.hub.goLive();
        return;
      case "btabs":
        browserTabs.computeIfAbsent(o.store, s -> new ConcurrentHashMap<>()).put(link, ((Number) m.get("n")).intValue());
        tellTabs(o);
        return;
      case "bpause": {
        browser.pauseHere();
        for (Link other : browserTabs.getOrDefault(o.store, java.util.Collections.emptyMap()).keySet()) {
          if (other != link) {
            other.send(Peers.message("bpauseHere", "store", o.store, "gen", o.entry.generation));
          }
        }
        return;
      }
      case "bprincipal": {
        String principal = (String) m.get("principal");
        String bound;
        synchronized (browser) {
          bound = browser.principal;
          if (bound == null && principal != null) {
            engine.recordPrincipal(browser, principal);
            return;
          }
        }
        if (bound != null && !bound.equals(principal)) {
          link.send(Peers.message("bprincipalIs", "store", o.store, "gen", o.entry.generation, "principal", bound));
        }
        return;
      }
      default:
    }
  }

  /** The stub there that opened it as opener closes it: its hold goes, once. */
  private void letGo(Owned o, Link link, String opener) {
    java.util.Set<String> held = o.holds.get(link);
    if (held != null && held.remove(opener)) {
      engine.letGoShared(o.entry);
    }
  }

  /** The server at the other end of link is gone: what it read and held here goes. */
  void lost(Link link) {
    for (Map.Entry<String, Map<Link, Integer>> e : browserTabs.entrySet()) {
      if (e.getValue().remove(link) != null) {
        Owned o = owned.get(e.getKey());
        if (o != null) {
          tellTabs(o);
        }
      }
    }
    for (Owned o : owned.values()) {
      Reader reader = o.readers.remove(link);
      if (reader != null) {
        o.entry.hub.host.job(() -> o.entry.hub.host.published().forget(reader));
      }
      java.util.Set<String> holds = o.holds.remove(link);
      for (int i = 0; holds != null && i < holds.size(); i++) {
        engine.letGoShared(o.entry);
      }
    }
  }

  private void subscribe(Link link, Map<String, Object> m) {
    Owned o = live(m);
    if (o == null) {
      link.send(Peers.message("gone", "store", m.get("store"), "gen", m.get("gen")));
      return;
    }
    String address = (String) m.get("addr");
    Reader reader = o.readers.computeIfAbsent(link, l -> new Reader(o, l));
    ReactiveHost host = o.entry.hub.host;
    host.job(() -> {
      if (link.gone) {
        // Gone before this ran: lost() forgot what it read, and nothing is to read for it from now on.
        if (o.readers.remove(link, reader)) {
          host.published().forget(reader);
        }
        return;
      }
      Cell cell = o.entry.cellAt(address);
      // A store moving sends nothing more: the server it moves to starts from what it had (ADR 0037).
      if (cell == null || o.entry.moving) {
        return;
      }
      Published.State first = host.published().subscribe(cell, reader);
      List<Published.Update> updates = new ArrayList<>();
      updates.add(new Published.Update(cell, first));
      reader.deliver(host, first.revision, updates);
    });
  }

  /**
   * A page on another server reset an errored(...) around a value of the store that failed to load: it loads again
   * here, as a page's mirror on this server asks it to (Feed's retry), and what it gives goes out as a revision.
   */
  private void retry(Map<String, Object> m) {
    Owned o = live(m);
    if (o == null) {
      return;
    }
    String address = (String) m.get("addr");
    ReactiveHost host = o.entry.hub.host;
    host.job(() -> {
      Cell cell = o.entry.cellAt(address);
      Tracking.in(o.entry.hub, null, () -> {
        if (cell instanceof StoreCell && ((StoreCell) cell).deriveNode() != null) {
          host.rt.refresh(((StoreCell) cell).deriveNode());
        } else if (cell instanceof ValueCell) {
          host.rt.refresh(((ValueCell) cell).node);
        }
        return null;
      });
    });
  }

  private void unsubscribe(Link link, Map<String, Object> m) {
    Owned o = live(m);
    Reader reader = o == null ? null : o.readers.get(link);
    if (reader == null) {
      return;
    }
    String address = (String) m.get("addr");
    ReactiveHost host = o.entry.hub.host;
    host.job(() -> {
      Cell cell = o.entry.hub.cells.get(address);
      if (cell != null) {
        host.published().unsubscribe(cell, reader);
      }
    });
  }

  /**
   * A batch of writes from another server: decoded first, so one that cannot run here changes nothing, then applied
   * in one job of the store's, as one revision, and answered after it went out. A batch that comes again, as after a
   * lost link, is answered as the first time and not applied again.
   */
  @SuppressWarnings("unchecked")
  private void batch(Link link, Map<String, Object> m) {
    Owned o = live(m);
    if (o == null) {
      link.send(Peers.answer(m, "ok", false, "error", "the store this batch was for has ended (ADR 0037)"));
      return;
    }
    String id = (String) m.get("id");
    CompletableFuture<Map<String, Object>> done = new CompletableFuture<>();
    CompletableFuture<Map<String, Object>> first = o.batches.putIfAbsent(id, done);
    if (first != null) {
      first.thenAccept(answer -> link.send(Peers.answer(m, "ok", answer.get("ok"), "moved", answer.get("moved"),
        "error", answer.get("error"))));
      return;
    }
    done.thenAccept(answer -> link.send(Peers.answer(m, "ok", answer.get("ok"), "moved", answer.get("moved"),
      "error", answer.get("error"))));
    List<Runnable> writes = new ArrayList<>();
    try {
      for (Object op : (List<Object>) m.get("ops")) {
        writes.add(Ops.decode(o.entry, (Map<String, Object>) op, engine, peers.cluster.remoteCode()));
      }
    } catch (RuntimeException e) {
      engine.log(System.Logger.Level.WARNING, "a batch for " + o.entry.describe() + " from " + link.node
        + " cannot run here", e);
      done.complete(Peers.message("result", "ok", false, "error", e.getMessage()));
      return;
    }
    ReactiveHost host = o.entry.hub.host;
    host.job(() -> {
      if (o.entry.moving || !leaseLasts(o)) {
        // Not applied here: it goes again to the server the store moves to, or that holds it once this lease lapsed,
        // which has what this one applied.
        o.batches.remove(id, done);
        done.complete(Peers.message("result", "ok", false, "moved", true, "error", o.entry.moving ? "the store is moving"
          : "the store's lease ran out here"));
        return;
      }
      Throwable failed = host.applyHere(null, writes);
      // A write that threw here did not land, though those around it did: the sender's action fails, as it would here,
      // and fails as well when it comes again to a server the store moved to.
      String error = failed == null ? null : String.valueOf(failed.getMessage());
      o.applied(id, error);
      host.job(() -> done.complete(appliedAnswer(error)));
    });
  }

  /**
   * Whether what a click on another server was rendered from still holds here (ADR 0037): each part, at the revision
   * that server has it, against what this store last published. The answer names each that changed and its revision now.
   */
  @SuppressWarnings("unchecked")
  private void check(Link link, Map<String, Object> m) {
    Owned o = live(m);
    if (o == null || o.entry.moving) {
      link.send(Peers.answer(m, "changed", null));
      return;
    }
    List<Object> changed = new ArrayList<>();
    for (Object r : (List<Object>) m.get("reads")) {
      Map<String, Object> read = (Map<String, Object>) r;
      Cell cell = o.entry.hub.cells.get((String) read.get("addr"));
      Published.State now = cell == null ? null : o.entry.hub.host.lastState(cell);
      if (now == null) {
        continue;
      }
      long revision = ((Number) read.get("revision")).longValue();
      Published.State then = now;
      while (then != null && then.revision != revision) {
        then = then.before;
      }
      List<Object> wired = (List<Object>) read.get("keys");
      List<Object> keys = null;
      if (wired != null) {
        keys = new ArrayList<>(wired.size());
        for (Object key : wired) {
          keys.add(j2act.internal.store.Paths.unwire(key));
        }
      }
      boolean holds = then != null && new SharedRead(null, cell, keys == null ? null : keys.toArray(),
        ((Number) read.get("kind")).intValue(), then.value, false).holds();
      if (!holds) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("addr", cell.address);
        c.put("revision", now.revision);
        changed.add(c);
      }
    }
    link.send(Peers.answer(m, "changed", changed));
  }

  /** One server reading a store held here: what it reads goes to it once, for all its pages. */
  final class Reader implements Published.Reader {
    private final Owned owned;
    private final Link link;
    /** The revision of each value this server was last sent, so the next can go as what changed since (ADR 0037). */
    private final Map<String, Long> sent = new java.util.concurrent.ConcurrentHashMap<>();

    Reader(Owned owned, Link link) {
      this.owned = owned;
      this.link = link;
    }

    @Override public void deliver(ReactiveHost from, long revision, List<Published.Update> updates) {
      List<Object> out = new ArrayList<>();
      for (Published.Update update : updates) {
        Map<String, Object> state = new LinkedHashMap<>();
        Published.State s = update.state;
        state.put("has", s.hasValue);
        state.put("p", s.pending);
        state.put("f", s.failed);
        if (s.error != null) {
          state.put("e", s.error.getClass().getName() + ": " + s.error.getMessage());
        }
        Long had = sent.get(update.cell.address);
        boolean changes = s.hasValue && s.changes != null && had != null && had == s.changesFrom;
        if (changes) {
          // What changed since the revision it has: the server applies it to its snapshot.
          try {
            state.put("c", s.changes.wire(engine.json::write));
            state.put("cf", s.changesFrom);
          } catch (RuntimeException e) {
            changes = false;
            state.remove("c");
          }
        }
        if (s.hasValue && !changes) {
          try {
            state.put("v", engine.json.write(s.value));
          } catch (RuntimeException e) {
            state.put("e", "the value cannot be written as JSON: " + e.getMessage());
            state.put("has", false);
          }
        }
        sent.put(update.cell.address, revision);
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("addr", update.cell.address);
        u.put("s", state);
        out.add(u);
      }
      link.send(Peers.message("rev", "store", owned.store, "gen", owned.entry.generation, "epoch", owned.lease.epoch,
        "revision", revision, "updates", out));
    }
  }

  static String json(Object value) {
    StringBuilder b = new StringBuilder();
    Json.write(value, b);
    return b.toString();
  }
}
