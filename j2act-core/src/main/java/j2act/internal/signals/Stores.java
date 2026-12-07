package j2act.internal.signals;
// Port of @solidjs/signals at 68406c2. Copyright (c) 2023-2025 Ryan Carniato, MIT License; see NOTICE.

import static j2act.internal.signals.Constants.*;

import j2act.internal.signals.Node.Link;
import j2act.internal.signals.Scheduler.Transaction;
import j2act.internal.signals.StoreTarget.StoreFamily;
import j2act.internal.signals.StoreTarget.WrittenKeys;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Port of @solidjs/signals store/store.ts at 68406c2: plain stores. A store is a tree of slot nodes and
 * nothing else carries reactive state: a leaf node per tracked or written key, presence nodes, the deep
 * witness, and the container node, whose value is the committed backing and whose staging is the pending
 * backing the draft writes. The committed backing is shared with the application until the first write
 * copies it and its ancestors, and changes at one moment, the flush's commit.
 *
 * A JS proxy's traps are the methods get, has, ownKeys, set and delete here, and what they ask of an object
 * goes through {@link StoreShape}. Left out with what JavaScript needs them for: the prototype overlay,
 * accessor properties and descriptors, the list driver's shallow slot view (a speed-up), and dev and observe output.
 */
public final class Stores {
  /** The container node's key, Solid's $TRACK. */
  static final Object TRACK = new Object() {
    @Override public String toString() {
      return "$TRACK";
    }
  };
  /** A store target's guess carrier's key, Solid's $PATCH: one per lane (StoreOptimistic, S2). */
  static final Object PATCH = new Object() {
    @Override public String toString() {
      return "$PATCH";
    }
  };
  /** The deep witness's key. */
  static final Object DEEP = new Object() {
    @Override public String toString() {
      return "$DEEP";
    }
  };
  /** The written-keys bound is unusable: an array's length was written. */
  static final WrittenKeys WK_ALL = new WrittenKeys();

  static final String ASYNC_STORE_SETTER_MESSAGE =
    "[ASYNC_STORE_SETTER] Store setter callback returned a Promise. A store setter is a synchronous transaction: "
      + "the draft closes when the callback returns, so writes after an `await` are lost. "
      + "Move the await into an action() and call the setter from there.";

  /** store/hooks.ts OptHooks: what an optimistic store adds. Null until one is built. */
  interface OptHooks {
    Object draft(StoreTarget t);

    Object writes(StoreTarget t, Object pb);

    Object view(StoreTarget t, Object src, boolean writer);

    void sweep();

    /**
     * A setter's draft read key: a live guess of it is one a guess written next derives from (#4788); shape: a
     * presence read of key, or enumeration (null key), of the key set (#4812).
     */
    void drafted(StoreTarget t, Object key, boolean shape);

    /** S2, the carrier arms: a key read served through the carrier, NOT_PENDING for none. */
    Object read(StoreTarget t, Object key);

    /** null is Solid's undefined: no guess. */
    Boolean has(StoreTarget t, Object key);

    /** NO_GUESS, null for a key guessed away, or the guessed value in a one-element array. */
    Object descriptor(StoreTarget t, Object key);

    /** The frame an enumeration reads, NOT_PENDING for none. */
    Object frame(StoreTarget t);

    /** Whether a landing on key is the carrier's to tell (the key's leaf is silent). */
    boolean covers(StoreTarget t, Object key, boolean shape);

    /** A landing's truth, judged against the live carriers. */
    void judge(StoreTarget t, Object truth);

    void reconcile(Object draft, Object incoming, Function<Object, Object> keyFn);

    /** viewed: a returned landing, diffed against the view, which holds a lent row already (#4918). */
    void pair(StoreTarget t, Object pb, boolean viewed);

    /** Returns, for a refresh, the leaves its wake skips. */
    java.util.function.Predicate<Node> ask(StoreFamily fam);

    void park(Transaction t);

    boolean stands(StoreTarget t);
  }

  /** store/hooks.ts AffectsHooks: affects() on a store. */
  interface AffectsHooks {
    void born(StoreTarget t, Node node, Object key);

    void witness(StoreTarget t, Object key);
  }

  /** An optimistic store has no guess for a key. */
  static final Object NO_GUESS = new Object();

  private final Runtime rt;
  private StoreShape shape;
  /** raw to target for plain stores; a family has its own map, so one raw wraps once per family. */
  private Map<Object, WeakReference<StoreTarget>> storeLookup;
  /** Solid's $OWNER stamp: the backings the store allocated, each with its owning target. */
  private Map<Object, WeakReference<StoreTarget>> owned;
  /**
   * The raws a plain store ever tracked field by field, for as long as each raw lives. Solid's lookup keeps a raw's
   * proxy while the raw lives; the lookup here keeps its target only while something else does, so whether a raw was
   * tracked, which a shallow store must refuse (R41/R44), cannot depend on when the collector ran.
   */
  private Map<Object, Boolean> deepTracked;
  OptHooks optHooks;
  AffectsHooks affectsHooks;
  /** A projection's draft writes carry it: the derive is the author (store/types.ts). */
  boolean writeOverride;

  /**
   * What the last snapshot built for a raw, when the shape keeps snapshots: the object, then what each object
   * key of the raw walked to. A write to the raw drops it; a key that walks to something else rebuilds it. Each is
   * held weakly: the target holds the raw, and so would keep its own key, and an object nobody holds any more has
   * no identity left to keep, so it is built again.
   */
  private Map<Object, Object[]> snapshots;

  /** Writes a backing: every write to one goes here, so a kept snapshot of it is dropped. */
  private void rawSet(Object raw, Object key, Object value) {
    if (snapshots != null) {
      snapshots.remove(raw);
    }
    shape.set(raw, key, value);
  }

  private void rawDelete(Object raw, Object key) {
    if (snapshots != null) {
      snapshots.remove(raw);
    }
    shape.delete(raw, key);
  }

  /** Slot nodes whose last subscriber left while they still held a staging. */
  private final Set<Node> deferredReleases = new LinkedHashSet<>();
  private List<StoreTarget> foldList = new ArrayList<>();
  private List<Object> foldOlds = new ArrayList<>();
  private Map<StoreTarget, Integer> foldIndex;
  private boolean directCommit;
  private boolean userWrite;
  /** A hold whose staging the outermost user setter read from its draft (#5046). */
  private Transaction draftReadTx;
  private boolean heldDerivationHit;
  private int writing;
  private Set<Object> writeScopes;
  private final Set<StoreTarget> pendingNotify = new LinkedHashSet<>();
  private final Map<Object, Map<Object, Boolean>> frameRaws = new IdentityHashMap<>();

  Stores(Runtime rt) {
    this.rt = rt;
  }

  private Scheduler s() {
    return rt.scheduler;
  }

  /** The objects this runtime's stores hold. Set once, before the first store. */
  void install(StoreShape shape) {
    if (this.shape == shape) {
      return;
    }
    if (this.shape != null) {
      throw new IllegalStateException("a runtime's stores have one shape");
    }
    this.shape = shape;
    this.storeLookup = shape.identityMap();
    this.owned = shape.identityMap();
    this.deepTracked = shape.identityMap();
    this.snapshots = shape.keepsSnapshots() ? shape.identityMap() : null;
    Scheduler q = s();
    rt.graph.slotUnobservedHook = node -> {
      if (slotKept(node)) {
        deferredReleases.add(node);
      } else {
        releaseSlot(node);
      }
    };
    q.storeParkHook = this::storePark;
    q.storeCommitHook = () -> {
      drainFolds();
      if (optHooks != null) {
        optHooks.sweep();
      }
    };
    q.slotFlightHook = n -> {
      StoreFamily fam = n.host instanceof StoreTarget ? ((StoreTarget) n.host).fam : null;
      return fam != null && fam.node != null && (fam.node.statusFlags & STATUS_PENDING) != 0;
    };
    q.storeNodeHook = (t, key) -> getNode((StoreTarget) t, key);
    q.storeWrappableHook = shape::isWrappable;
  }

  StoreShape shape() {
    if (shape == null) {
      throw new IllegalStateException("no store shape: the runtime was given none");
    }
    return shape;
  }

  /** Solid's `value[$TARGET] !== undefined`: the value is a store's view. */
  boolean isView(Object v) {
    return v != null && shape.isObject(v) && shape.targetOf(v) != null;
  }

  boolean same(Object a, Object b) {
    return a == b || (a != null && b != null && shape.same(a, b));
  }

  private boolean isUndefined(Object v) {
    return v == shape.undefined() || (v != null && shape.undefined() != null && shape.same(v, shape.undefined()));
  }

  // ---- target.ts: lookup and ownership

  private static <T> T deref(WeakReference<T> ref) {
    return ref != null ? ref.get() : null;
  }

  private Map<Object, WeakReference<StoreTarget>> lookupMap(StoreFamily fam) {
    if (fam == null) {
      return storeLookup;
    }
    if (fam.mapRefs == null) {
      fam.mapRefs = shape.identityMap();
    }
    return fam.mapRefs;
  }

  /**
   * What a target's backing is now, for the backings a write replaced. A store's object is one object wherever the
   * store holds it, as Solid's, which writes into it in place: one list under two keys shows a write through either.
   * Here a write gives the target a new backing instead (a copy, so what was published or held keeps the old one),
   * which goes into the one place the target knows, its parent's slot; another place holding the old object still
   * finds the target while it lives, through the lookup, and finds this once nothing kept the target: the old object
   * points here, and this at the backing the target has now, whichever target it is then. A target has one holder,
   * which a target made again for the holder's backing takes up (Moves.to), so every object it had points at its
   * backing now in one step. Lane-only.
   */
  static final class Moved {
    Object now;
  }

  /**
   * One family's moved objects, or the plain stores'. An object a write replaced keeps its holder, and the holder its
   * backing, as Solid's WeakMap keeps a target while its raw lives. Java has no such map: an entry whose backing
   * reaches its own key, an object in a cycle, would keep itself, so the sweep (sweepMoves) lets go of those the
   * store no longer reaches.
   */
  static final class Moves {
    final StoreFamily fam;
    final Map<Object, Moved> from;
    /** A holder's backing to the holder, weakly: a target made for that backing takes the holder. */
    final Map<Object, WeakReference<Moved>> to;

    Moves(StoreFamily fam, StoreShape shape) {
      this.fam = fam;
      this.from = shape.identityMap();
      this.to = shape.identityMap();
    }
  }

  private Moves plainMoves;
  /** Every Moves made, for the sweep; a family's goes with it. */
  private final List<WeakReference<Moves>> allMoves = new ArrayList<>();
  /** Objects recorded as moved since the last sweep, and how many entries the last sweep kept. */
  private int movesAdded;
  private int movesKept;
  /** How many moved objects are recorded before the first sweep looks at them. */
  static int sweepAfter = 4096;

  private Moves moves(StoreFamily fam, boolean create) {
    Moves m = fam == null ? plainMoves : fam.moves;
    if (m == null && create) {
      m = new Moves(fam, shape);
      if (fam == null) {
        plainMoves = m;
      } else {
        fam.moves = m;
      }
      allMoves.add(new WeakReference<>(m));
    }
    return m;
  }

  /**
   * The committed backing of t went from old to now, which Solid would have written in place: old, wherever the
   * store still holds it, stands for now.
   */
  private void moved(StoreTarget t, Object old, Object now) {
    if (old == null || now == null || same(old, now) || isView(old) || isView(now) || !shape.isWrappable(old)) {
      return;
    }
    Moves ms = moves(t.fam, true);
    Moved m = t.moved;
    if (m == null) {
      m = t.moved = new Moved();
    }
    m.now = now;
    if (ms.from.put(old, m) == null) {
      movesAdded++;
    }
    ms.to.put(now, new WeakReference<>(m));
  }

  /** The holder a target made for value takes up: value is what an earlier target of its family became. */
  private Moved movedTo(Object value, StoreFamily fam) {
    Moves ms = moves(fam, false);
    Moved m = ms != null && shape.isWrappable(value) ? deref(ms.to.get(value)) : null;
    return m != null && same(m.now, value) ? m : null;
  }

  /** What raw stands for in fam when a write replaced it: its target's backing now; null if no write did. */
  private Moved movedNow(Object raw, StoreFamily fam) {
    Moves ms = moves(fam, false);
    Moved m = ms != null ? ms.from.get(raw) : null;
    return m == null || same(m.now, raw) ? null : m;
  }

  /** raw no longer stands for the target it stood for, as Solid deletes or rebinds its lookup: nor for what it became. */
  private void forgetMoved(Object raw, StoreFamily fam) {
    Moves ms = moves(fam, false);
    if (ms != null && raw != null) {
      ms.from.remove(raw);
    }
  }

  /** Sweeps once enough was recorded since the last sweep: as many as it kept, and at least sweepAfter. */
  private void sweepMovesIfDue() {
    if (movesAdded >= Math.max(sweepAfter, movesKept)) {
      sweepMoves();
    }
  }

  /**
   * Lets go of what only a cycle keeps. An entry for an object no live target's backing reaches, which its own
   * holder's backing reaches, keeps itself: nothing else would ever let it go. What the store no longer reaches and
   * only a reader still holds (a record get() handed out) keeps its entry while the reader holds it.
   */
  void sweepMoves() {
    movesAdded = 0;
    int kept = 0;
    for (Iterator<WeakReference<Moves>> it = allMoves.iterator(); it.hasNext();) {
      Moves ms = it.next().get();
      if (ms == null) {
        it.remove();
        continue;
      }
      kept += sweep(ms);
    }
    movesKept = kept;
  }

  private int sweep(Moves ms) {
    Map<Object, Boolean> reached = shape.identityMap();
    ArrayDeque<Object> todo = new ArrayDeque<>();
    for (StoreTarget t : liveTargets(ms.fam)) {
      push(todo, t.v);
      push(todo, t.pb);
    }
    reach(ms, todo, reached, null, null);
    List<Object> dropped = new ArrayList<>();
    for (Map.Entry<Object, Moved> e : new ArrayList<>(ms.from.entrySet())) {
      Object old = e.getKey();
      if (reached.containsKey(old)) {
        continue;
      }
      // Does its own backing reach it, through what the store no longer reaches?
      Map<Object, Boolean> seen = shape.identityMap();
      push(todo, e.getValue().now);
      if (reach(ms, todo, seen, reached, old)) {
        dropped.add(old);
      }
    }
    for (Object old : dropped) {
      ms.from.remove(old);
    }
    return ms.from.size();
  }

  private void push(ArrayDeque<Object> todo, Object o) {
    if (o != null && shape.isObject(o)) {
      todo.push(o);
    }
  }

  /**
   * Marks into seen what todo's objects reach, as a read through them would, an object a write replaced reaching
   * what it became, passing over what stop holds; stops at target when it is reached, and returns whether it was.
   */
  private boolean reach(Moves ms, ArrayDeque<Object> todo, Map<Object, Boolean> seen, Map<Object, Boolean> stop,
      Object target) {
    while (!todo.isEmpty()) {
      Object o = todo.pop();
      StoreTarget v = shape.targetOf(o);
      if (v != null && same(v.px, o)) {
        push(todo, v.v);
        push(todo, v.pb);
        continue;
      }
      if (!shape.isWrappable(o) || isRawValue(o) || (stop != null && stop.containsKey(o))
          || seen.put(o, Boolean.TRUE) != null) {
        continue;
      }
      if (target != null && same(o, target)) {
        todo.clear();
        return true;
      }
      Moved m = ms.from.get(o);
      if (m != null) {
        push(todo, m.now);
      }
      for (Object key : shape.keys(o)) {
        push(todo, shape.get(o, key));
      }
    }
    return false;
  }

  /**
   * The targets of fam (null: the plain stores') the store is reached through: its roots, and records something reads.
   * A record nothing reads that GC has not cleared yet is no way in, or what it held would keep its cycle until then.
   */
  private List<StoreTarget> liveTargets(StoreFamily fam) {
    List<StoreTarget> out = new ArrayList<>();
    for (StoreTarget t : allTargets(fam)) {
      if (t.u == null || read(t)) {
        out.add(t);
      }
    }
    return out;
  }

  private static boolean read(StoreTarget t) {
    return subscribed(t.k) || subscribed(t.dk) || subscribed(t.n) || subscribed(t.h);
  }

  private static boolean subscribed(Node node) {
    return node != null && node.subs != null;
  }

  private static boolean subscribed(Map<Object, Node> nodes) {
    if (nodes != null) {
      for (Node node : nodes.values()) {
        if (subscribed(node)) {
          return true;
        }
      }
    }
    return false;
  }

  private List<StoreTarget> allTargets(StoreFamily fam) {
    List<StoreTarget> out = new ArrayList<>();
    Map<Object, WeakReference<StoreTarget>> lookup = fam == null ? storeLookup : fam.mapRefs;
    if (lookup != null) {
      for (WeakReference<StoreTarget> ref : new ArrayList<>(lookup.values())) {
        StoreTarget t = deref(ref);
        if (t != null && t.fam == fam) {
          out.add(t);
        }
      }
    }
    for (WeakReference<StoreTarget> ref : new ArrayList<>(owned.values())) {
      StoreTarget t = deref(ref);
      if (t != null && t.fam == fam) {
        out.add(t);
      }
    }
    return out;
  }

  void setLookup(Object raw, StoreTarget t) {
    Moves ms = moves(t.fam, false);
    Moved was = ms != null ? ms.from.get(raw) : null;
    if (was != null && was != t.moved) {
      forgetMoved(raw, t.fam);
    }
    lookupMap(t.fam).put(raw, new WeakReference<>(t));
  }

  boolean isOwned(Object raw) {
    return deref(owned.get(raw)) != null;
  }

  /** The target wrapping raw in fam, or in the plain lookup. An owned raw answers from its stamp. */
  StoreTarget lookupTarget(Object raw, StoreFamily fam) {
    StoreTarget owner = deref(owned.get(raw));
    return owner != null && owner.fam == fam ? owner : deref(lookupMap(fam).get(raw));
  }

  // ---- wrap / dedupe

  private StoreTarget createTarget(Object value, StoreTarget parent, Object parentKey, StoreFamily fam) {
    StoreTarget t = new StoreTarget();
    if (fam == null) {
      deepTracked.put(value, Boolean.TRUE);
    }
    t.v = value;
    t.ch = isView(value);
    t.u = parent;
    t.pk = parentKey;
    t.fam = fam;
    t.o = fam != null && fam.opt;
    t.slotEquals = (a, b) -> same(a, b) || sameLogicalSlot(t, a, b);
    // A guess never sits on the container: it is the target's carrier's (StoreOptimistic, S2).
    t.containerEquals = this::same;
    t.px = shape.view(t);
    t.moved = movedTo(value, fam);
    setLookup(value, t);
    return t;
  }

  Object wrap(Object value, StoreTarget parent, Object parentKey) {
    return wrap(value, parent, parentKey, parent != null ? parent.fam : null);
  }

  // ---- raw marking (types.ts, R42 / RUL-12: a value is never both wrapped and raw)

  private Map<Object, Boolean> rawValues;
  boolean rawValuesUsed;

  boolean isRawValue(Object value) {
    return rawValuesUsed && value != null && rawValues.containsKey(value);
  }

  /** Marks a value so no store ever wraps it (sticky; it reads as a leaf). */
  Object markRaw(Object value) {
    if (shape.isWrappable(value)) {
      rawMark(value);
    }
    return value;
  }

  private void rawMark(Object value) {
    if (rawValues == null) {
      rawValues = shape.identityMap();
    }
    rawValuesUsed = true;
    rawValues.put(value, Boolean.TRUE);
  }

  /** A shallow store's ingested record: raw by contract (values served verbatim, slots replaced by reference). */
  void markRawOne(Object v) {
    markRawOne(v, null);
  }

  /** key: where v sits in the shallow store, for the message; null when not known. */
  private void markRawOne(Object v, Object key) {
    if (shape.isWrappable(v)) {
      if (shape.targetOf(v) != null) {
        return;
      }
      if (lookupTarget(v, null) != null || deepTracked.containsKey(v)) {
        throw new IllegalStateException(sharedRow(v, key));
      }
      rawMark(v);
    }
  }

  /** Why a row cannot go into a shallow store (R41/R44: one value is never both wrapped and raw), and what to do. */
  private static String sharedRow(Object row, Object key) {
    return "A shallow store holds its rows as they are, by reference, and the " + (key != null ? "row at " + key : "row")
      + " (a " + row.getClass().getSimpleName() + ") is an object another store already tracks field by field. One"
      + " object cannot be both, since that store would stop seeing changes to it. This happens when the rows come"
      + " from another store's get() before anything wrote them: those are that store's own objects. Give the shallow"
      + " store objects of its own: copies of the rows, or the rows as they were loaded (ADR 0035).";
  }

  void markRawIngest(Object container) {
    if (shape.isArray(container)) {
      for (int i = 0, len = shape.length(container); i < len; i++) {
        markRawOne(shape.get(container, i), i);
      }
    } else {
      for (Object k : shape.keys(container)) {
        markRawOne(shape.get(container, k), k);
      }
    }
  }

  /** A shallow target's value: a store's view joins the draft as any child would; anything else is served raw. */
  private Object serveShallow(StoreTarget target, Object key, Object v) {
    if (v != null && shape.isObject(v) && shape.targetOf(v) != null) {
      return draftServe(target, wrap(v, target, key));
    }
    return v;
  }

  Object wrap(Object value, StoreTarget parent, Object parentKey, StoreFamily fam) {
    // markRaw'd values never wrap through ANY store (R42).
    if (rawValuesUsed && isRawValue(value)) {
      return value;
    }
    StoreTarget existing = lookupTarget(value, fam);
    if (existing != null) {
      return existing.px;
    }
    StoreTarget t = shape.targetOf(value);
    if (t != null && same(t.px, value)) {
      if (fam == null || t.fam == fam) {
        return value;
      }
      // A view of another family wraps into this one, chained to it: writes stay apart.
      return createTarget(value, parent, parentKey, fam).px;
    }
    Moved m = shape.isWrappable(value) ? movedNow(value, fam) : null;
    if (m != null) {
      // An object a write replaced, at a place the write did not reach, and its target gone: it is what it became.
      existing = lookupTarget(m.now, fam);
      return existing != null ? existing.px : createTarget(m.now, parent, parentKey, fam).px;
    }
    return createTarget(value, parent, parentKey, fam).px;
  }

  /** Unwrap our own views to their current backing; leave everything else. */
  Object unwrapValue(Object v) {
    if (v == null || !shape.isObject(v)) {
      return v;
    }
    StoreTarget t = shape.targetOf(v);
    if (t != null && (same(t.px, v) || lookupTarget(v, t.fam) == t) && t.v != null) {
      return t.pb != null ? t.pb : t.v;
    }
    return v;
  }

  // ---- nodes: pure subscription points

  static boolean sameKey(Object a, Object b) {
    return java.util.Objects.equals(a, b);
  }

  /** A container node's value as a backing: the base an arrangement guess is shown over, else the value. */
  private boolean sameLogicalSlot(StoreTarget target, Object a, Object b) {
    if (a == null || b == null || !shape.isObject(a) || !shape.isObject(b)) {
      return false;
    }
    StoreTarget at = lookupTarget(a, target.fam);
    return at != null && at == lookupTarget(b, target.fam);
  }

  private void releaseSlot(Node node) {
    StoreTarget t = (StoreTarget) node.host;
    Object key = node.key;
    if (key == TRACK) {
      if (t.k == node) {
        t.k = null;
      }
    } else if (key == PATCH) {
      // A guess carrier lives and dies with its lane (StoreOptimistic.sweep).
      return;
    } else if (key == DEEP) {
      if (t.dk == node) {
        t.dk = null;
      }
    } else if (t.n != null && t.n.get(key) == node) {
      t.n.remove(key);
      // An emptied map is dropped (#5024): the target outlives its readers while the app holds the raw object.
      if (--t.nc == 0) {
        t.n = null;
      }
    } else if (t.h != null && t.h.get(key) == node) {
      t.h.remove(key);
      if (t.h.isEmpty()) {
        t.h = null;
      }
    }
    if (t.fam != null && t.nc == 0 && t.k == null && t.dk == null && t.h == null) {
      t.fam.live.remove(t);
    }
  }

  private void noteNode(StoreTarget target, Node node, Object key) {
    if (target.fam != null) {
      target.fam.live.add(target);
    }
    StoreTarget.markDescendants(target);
    if (affectsHooks != null) {
      affectsHooks.born(target, node, key);
    }
  }

  /** A slot whose value has a staging, a lane value or a container the frame holds is kept. */
  private boolean slotKept(Node node) {
    StoreTarget host = (StoreTarget) node.host;
    return node.pendingValue != NOT_PENDING || (node.config & CONFIG_OVERRIDE) != 0
      || (host.k != null && (host.k.config & CONFIG_HELD) != 0);
  }

  /** A slot node born while its target has a staging takes it as its own. */
  private void bornStaged(StoreTarget target, Node node, Object staged, Object key) {
    if (node.equals != null && node.equals.test(node.value, staged)) {
      return;
    }
    Scheduler q = s();
    q.queuePendingNode(node);
    node.pendingValue = staged;
    Node k = target.k;
    if (k == null) {
      return;
    }
    if (q.laneStageHook != null && (k.config & (CONFIG_OVERRIDE | CONFIG_GUESS)) == CONFIG_OVERRIDE) {
      holdWithDerive(target, node, q.txOf(k));
    } else if ((k.config & CONFIG_HELD) != 0 && heldKeyChanged(target, key, true)) {
      Transaction l = q.txOf(k);
      if ((k.config & CONFIG_OVERRIDE) == 0 || l.folded != null) {
        q.holdNode(node, Scheduler.resolveTx(l.parent != null ? l.parent : l));
      }
    }
    if ((k.config & CONFIG_PROMOTED) != 0) {
      rt.core.notePromotedWrite(node);
    }
  }

  Node getNode(StoreTarget target, Object key) {
    if (target.n == null) {
      target.n = new SlotMap<>();
    }
    Node node = target.n.get(key);
    if (node == null) {
      Object pb = target.pb;
      node = rt.core.slotSignal(shape.get(committed(target), key), target.slotEquals, target, key, false);
      if (pb != null) {
        bornStaged(target, node, shape.get(pb, key), key);
      }
      target.n.put(key, node);
      target.nc++;
      noteNode(target, node, key);
    }
    return node;
  }

  Node getHasNode(StoreTarget target, Object key) {
    if (target.h == null) {
      target.h = new SlotMap<>();
    }
    Node node = target.h.get(key);
    if (node == null) {
      node = rt.core.slotSignal(shape.has(committed(target), key), Node.IS_EQUAL, target, key, false);
      Object pb = target.pb;
      if (pb != null) {
        bornStaged(target, node, shape.has(pb, key), key);
      }
      target.h.put(key, node);
      noteNode(target, node, key);
    }
    return node;
  }

  Node getContainerNode(StoreTarget target) {
    Node k = target.k;
    if (k == null) {
      k = target.k = rt.core.slotSignal(target.v, target.containerEquals, target, TRACK, false);
      noteNode(target, k, TRACK);
      if (target.pb != null && !directCommit) {
        k.value = preBatch(target);
        k.pendingValue = target.pb;
        s().queuePendingNode(k);
      }
    }
    return k;
  }

  /** The pending backing staged on the container node, when something could read the frame through it. */
  private void stageOn(StoreTarget target, Object pb) {
    Scheduler q = s();
    if (target.k == null && q.passLane == null && (rt.core.context == null || q.running) && !deriveHolds(target)) {
      return;
    }
    Node k = getContainerNode(target);
    if (k.pendingValue == NOT_PENDING) {
      q.queuePendingNode(k);
    }
    k.pendingValue = pb;
    if (rt.core.context != null) {
      rt.core.notePromotedWrite(k);
    }
    if (target.fam != null && !userWrite) {
      holdWithDerive(target, k, q.passLane);
    }
  }

  private boolean deriveHolds(StoreTarget target) {
    Node fw = target.fam != null ? target.fam.node : null;
    return fw != null && !userWrite && (fw.config & CONFIG_HELD) != 0;
  }

  private void storePark(Transaction t) {
    for (int i = 0; i < foldList.size(); i++) {
      StoreTarget target = foldList.get(i);
      if (target.k == null && target.pb != null) {
        s().holdNode(getContainerNode(target), t);
      }
    }
    if (optHooks != null) {
      optHooks.park(t);
    }
  }

  private Node getDeepNode(StoreTarget target) {
    Node dk = target.dk;
    if (dk == null) {
      dk = target.dk = rt.core.slotSignal(0, null, target, DEEP, false);
      noteNode(target, dk, DEEP);
    }
    return dk;
  }

  void bumpDeep(StoreTarget t) {
    if (t.dk != null) {
      rt.core.setSignal(t.dk, 1);
    }
  }

  private void notifyContainer(Node k, Object pb) {
    Scheduler q = s();
    // Not a derive's lane pass that listed the container already: there is no guess to land on (#4843).
    if ((k.config & (CONFIG_OVERRIDE | CONFIG_GUESS)) == (CONFIG_OVERRIDE | CONFIG_GUESS)) {
      rt.core.setSignal(k, pb);
    } else {
      if ((k.config & CONFIG_HELD) != 0) {
        q.joinFuture(q.txOf(k));
      }
      q.insertSubs(k);
      q.schedule();
    }
  }

  // ---- cloning

  /** A copy of source the store owns, stamped with its target. */
  Object cloneRaw(Object source, StoreTarget t) {
    Object clone = shape.clone(source);
    owned.put(clone, new WeakReference<>(t));
    return clone;
  }

  // ---- pending backing

  /** The backing the draft writes: a copy made at the first write of the batch. */
  private Object ensurePB(StoreTarget target) {
    Object pb = target.pb;
    if (optHooks != null && target.o && userWrite && !pendingNotify.contains(target)) {
      return target.pb = optHooks.draft(target);
    }
    if (pb != null && !isOwned(pb)) {
      pb = target.pb = cloneRaw(pb, target);
      Node k = target.k;
      if (k != null && (k.config & CONFIG_HELD) == 0) {
        k.pendingValue = pb;
      }
    } else if (pb == null) {
      if (!directCommit) {
        queueFold(target);
      }
      try {
        pb = target.pb = cloneRaw(target.v, target);
      } catch (Errors.NotReadyError e) {
        // #4808: a nested write through a chained store still loading its first answer (the clone reads it) is
        // dropped, as a write to a loading store is: the first answer replaces it (A25).
        return DROPPED;
      }
      if (!directCommit) {
        stageOn(target, pb);
      }
    }
    return pb;
  }

  /** What a dropped write writes into: Solid's throwaway {} (#4808). */
  private static final Object DROPPED = new Object();

  /** The committed backing and its ancestors' become the store's own: the path is copied once. */
  private void privatizeCommitted(StoreTarget target) {
    if (isOwned(target.v)) {
      return;
    }
    Object before = target.v;
    target.v = cloneRaw(before, target);
    target.ch = false;
    moved(target, before, target.v);
    if (target.u != null) {
      privatizeCommitted(target.u);
      Object pv = target.u.v;
      Object slot = parentSlotKey(target, before);
      if (same(shape.get(pv, slot), before)) {
        rawSet(pv, slot, target.v);
      }
    }
  }

  /** The key this target sits at in its parent, followed when a row moved in an array. */
  private Object parentSlotKey(StoreTarget target, Object expected) {
    Object pk = target.pk;
    Object pv = target.u.v;
    Object at = shape.get(pv, pk);
    if (same(at, expected) || same(at, target.v) || !shape.isArray(pv)) {
      return pk;
    }
    int n = shape.length(pv);
    for (int i = 0; i < n; i++) {
      if (same(shape.get(pv, i), expected)) {
        target.pk = i;
        return i;
      }
    }
    return pk;
  }

  /** The adoption channel: incoming becomes the backing, with no copy and no write to what was given. */
  void adoptPB(StoreTarget target, Object incoming, boolean notify) {
    if (!directCommit) {
      queueFold(target);
    }
    Object base = target.pb != null ? target.pb : target.v;
    // #4146 for an adoption (#5005): before a user's adoption swaps a held container's staging, its keys get their
    // leaves, born from the two frames, so a change stages on its key as a trap write's would.
    if (userWrite && target.k != null && (target.k.config & CONFIG_HELD) != 0 && !shape.isArray(base)) {
      Set<Object> keys = new LinkedHashSet<>(shape.keys(base));
      keys.addAll(shape.keys(incoming));
      for (Object key : keys) {
        deferredReleases.add(getNode(target, key));
      }
    }
    if (directCommit) {
      target.pb = null;
      if (target.k != null) {
        target.k.value = incoming;
      }
    } else {
      target.pb = incoming;
      stageOn(target, incoming);
    }
    // The outgoing object still stands for the target where Solid's lookup still finds it (an ordinary adoption), and
    // not where it was disowned (another entity at a keyed root), as Solid deletes its lookup there.
    if (lookupTarget(target.v, target.fam) == target) {
      moved(target, target.v, incoming);
    }
    target.v = incoming;
    target.ch = isView(incoming);
    target.wk = null;
    StoreTarget owner = deref(owned.get(incoming));
    if (owner != null && owner.fam == target.fam) {
      owned.put(incoming, new WeakReference<>(target));
    } else {
      setLookup(incoming, target);
    }
    // S2: the landing reaches each live guess carrier as the truth it is judged against.
    if (optHooks != null && target.o) {
      optHooks.judge(target, incoming);
    }
    if (notify && !same(base, incoming)) {
      notifyFold(target, base, incoming);
    }
  }

  // ---- fold: the commit of pending backings

  private void queueFold(StoreTarget target) {
    if (target.pb != null) {
      return;
    }
    s().schedule();
    if (foldIndex != null) {
      foldIndex.put(target, foldList.size());
    }
    foldList.add(target);
    foldOlds.add(target.v);
  }

  /** The backing a target had before this batch. */
  private Object preBatch(StoreTarget t) {
    if (foldIndex == null) {
      foldIndex = new IdentityHashMap<>();
      for (int i = 0; i < foldList.size(); i++) {
        foldIndex.put(foldList.get(i), i);
      }
    }
    Integer at = foldIndex.get(t);
    return at == null ? t.v : foldOlds.get(at);
  }

  private void drainFolds() {
    if (!foldList.isEmpty()) {
      List<StoreTarget> list = foldList;
      List<Object> olds = foldOlds;
      foldList = new ArrayList<>();
      foldOlds = new ArrayList<>();
      foldIndex = null;
      for (int i = 0; i < list.size(); i++) {
        StoreTarget t = list.get(i);
        if (t.pb == null) {
          continue;
        }
        Node k = t.k;
        if (k != null && k.pendingValue != NOT_PENDING) {
          foldList.add(t);
          foldOlds.add(olds.get(i));
        } else {
          foldTarget(t, olds.get(i));
        }
      }
    }
    if (!deferredReleases.isEmpty()) {
      for (Node node : new ArrayList<>(deferredReleases)) {
        if (node.subs == null && !slotKept(node)) {
          deferredReleases.remove(node);
          releaseSlot(node);
        }
      }
    }
    if (foldList.isEmpty()) {
      sweepMovesIfDue();
    }
  }

  /** Runs fn with commits made at once: a projection's creation run. */
  void runDirect(Runnable fn) {
    boolean was = directCommit;
    directCommit = true;
    try {
      fn.run();
    } finally {
      directCommit = was;
    }
  }

  private void copyKeys(Object to, Object from, Collection<Object> keys) {
    for (Object key : keys) {
      rawSet(to, key, shape.get(from, key));
    }
  }

  private void foldTarget(StoreTarget t, Object old) {
    Node k = t.k;
    Object pb = t.pb;
    if (pb != null) {
      if (same(pb, t.v)) {
        // adopted: the backing is in place
      } else if (!same(t.v, old)) {
        // The committed backing moved under this batch: its writes go onto it.
        privatizeCommitted(t);
        Object v = t.v;
        WrittenKeys wk = t.wk;
        if (wk != null && wk != WK_ALL) {
          for (WrittenKeys w = wk; w != null; w = w.u) {
            for (Object key : w) {
              if (shape.has(pb, key)) {
                rawSet(v, key, shape.get(pb, key));
              } else {
                rawDelete(v, key);
              }
            }
          }
        } else {
          copyKeys(v, pb, shape.keys(pb));
          if (shape.isArray(pb)) {
            rawSet(v, StoreShape.LENGTH, shape.length(pb));
          } else {
            for (Object key : shape.keys(old)) {
              if (!shape.has(pb, key)) {
                rawDelete(v, key);
              }
            }
          }
        }
      } else {
        moved(t, t.v, pb);
        t.v = pb;
        t.ch = isView(pb);
      }
      t.pb = null;
      t.wk = null;
    }
    if (k != null) {
      if (k.subs == null) {
        t.k = null;
      } else {
        k.value = t.v;
      }
    }
    if (!same(t.v, old) && t.u != null) {
      Object slot = parentSlotKey(t, old);
      if (same(shape.get(t.u.v, slot), old)) {
        privatizeCommitted(t.u);
        rawSet(t.u.v, slot, t.v);
      }
      // The parent's writes of this batch, staged on a copy made before this fold, fold after it and become its
      // backing when nothing moved its committed one, which a backing the store owns already does not (privatize
      // writes into it in place): that copy holds the child too, or the parent's fold drops what the child wrote, and
      // only the child's target, which nothing need keep, still has it.
      Object upb = t.u.pb;
      if (upb != null && !same(upb, t.u.v) && isOwned(upb)) {
        Object at = slotHolding(upb, slot, old);
        if (at != null) {
          rawSet(upb, at, t.v);
        }
      }
    }
  }

  /** Where container holds expected: at key, or, in a list whose rows moved, wherever it is now; null if nowhere. */
  private Object slotHolding(Object container, Object key, Object expected) {
    if (shape.has(container, key) && same(shape.get(container, key), expected)) {
      return key;
    }
    if (shape.isArray(container)) {
      for (int i = 0, n = shape.length(container); i < n; i++) {
        if (same(shape.get(container, i), expected)) {
          return i;
        }
      }
    }
    return null;
  }

  // ---- write notification

  boolean userWriting() {
    return userWrite;
  }

  /** A user's write to a key a derived store's derive holds in another transaction. */
  private boolean heldDerivation(StoreTarget t, Node node, Object key) {
    if (t.fam == null || !userWrite) {
      return false;
    }
    Scheduler q = s();
    if (node != null) {
      return (node.config & (CONFIG_HELD | CONFIG_MANUAL_WRITE)) == CONFIG_HELD && q.txOf(node) != q.flushTransaction;
    }
    Node k = t.k;
    return k != null && (k.config & CONFIG_HELD) != 0 && q.txOf(k) != q.flushTransaction && heldKeyChanged(t, key, true);
  }

  /** The outermost setter's exit: one node write per changed observed key, so holds and lanes engage now. */
  private void notifyWrites(StoreTarget t) {
    Object pb = t.pb;
    if (pb == null) {
      return;
    }
    if (optHooks != null && t.o) {
      if (userWrite) {
        t.pb = null;
        t.wk = null;
        t.pb = optHooks.writes(t, pb);
        return;
      }
      // The derive's draft: new rows under guessed rows are paired first; the frame then reaches each live carrier.
      optHooks.pair(t, pb, false);
      optHooks.judge(t, pb);
    }
    Object old = t.v;
    Map<Object, Node> nodes = t.n;
    WrittenKeys wk0 = t.wk;
    Collection<Object> writtenKeys = wk0 == WK_ALL ? null : wk0;
    if (t.fam != null && !heldDerivationHit && writtenKeys != null) {
      for (Object key : writtenKeys) {
        if (heldDerivation(t, nodes != null ? nodes.get(key) : null, key)) {
          heldDerivationHit = true;
          break;
        }
      }
    }
    if (nodes != null) {
      Collection<Object> keys = writtenKeys != null ? new ArrayList<>(writtenKeys) : new ArrayList<>(nodes.keySet());
      for (Object key : keys) {
        Node node = nodes.get(key);
        if (node == null) {
          continue;
        }
        // A key a live guess covers: the carrier's judgement of this landing tells its readers; the leaf records (S2).
        if (optHooks != null && t.o && optHooks.covers(t, key, false)) {
          coveredSet(node, shape.get(pb, key));
          continue;
        }
        rt.core.setSignal(node, shape.get(pb, key));
        if (t.fam != null) {
          if (!userWrite) {
            node.config &= ~CONFIG_MANUAL_WRITE;
            holdWithDerive(t, node, s().passLane);
          } else {
            node.config |= CONFIG_MANUAL_WRITE;
          }
        }
      }
    }
    Map<Object, Node> has = t.h;
    if (has != null) {
      Collection<Object> keys = writtenKeys != null ? new ArrayList<>(writtenKeys) : new ArrayList<>(has.keySet());
      for (Object key : keys) {
        Node node = has.get(key);
        if (node != null) {
          if (optHooks != null && t.o && optHooks.covers(t, key, true)) {
            coveredSet(node, shape.has(pb, key));
            continue;
          }
          rt.core.setSignal(node, shape.has(pb, key));
          if (t.fam != null && !userWrite) {
            holdWithDerive(t, node, s().passLane);
          }
        }
      }
    }
    if (t.dk != null) {
      for (Object key : writtenKeys != null ? writtenKeys : shape.keys(pb)) {
        Object nv = shape.get(pb, key);
        Object ov = shape.get(old, key);
        if (nv != null && shape.isObject(nv) ? !targetsEqual(ov, nv) : !same(ov, nv)) {
          bumpDeep(t);
          break;
        }
      }
    }
    Node k = t.k;
    if (k != null && (k.subs != null || (k.config & CONFIG_OVERRIDE) != 0)) {
      boolean changed = shape.isArray(pb) && shape.isArray(old) ? arrayStructureChanged(old, pb) : membershipChanged(old, pb);
      if (changed) {
        notifyContainer(k, pb);
      }
    }
  }

  boolean targetsEqual(Object ov, Object nv) {
    if (ov == null || nv == null || !shape.isObject(ov) || !shape.isObject(nv)) {
      return false;
    }
    StoreTarget ot = lookupTarget(ov, null);
    return ot != null && ot == lookupTarget(nv, null);
  }

  boolean arrayStructureChanged(Object old, Object neu) {
    int n = shape.length(neu);
    if (shape.length(old) != n) {
      return true;
    }
    for (int i = 0; i < n; i++) {
      Object ov = shape.get(old, i);
      Object nv = shape.get(neu, i);
      if (!same(ov, nv) && !targetsEqual(ov, nv)) {
        return true;
      }
    }
    return false;
  }

  boolean membershipChanged(Object old, Object neu) {
    List<Object> nk = shape.keys(neu);
    if (shape.keys(old).size() != nk.size()) {
      return true;
    }
    for (Object key : nk) {
      if (!shape.has(old, key)) {
        return true;
      }
    }
    return false;
  }

  void notifyKeyDiff(Node node, Object key, Object old, Object neu) {
    Object ov = shape.get(old, key);
    Object nv = shape.get(neu, key);
    if (isView(old) || (!same(ov, nv) && !targetsEqual(ov, nv))) {
      leafSet(node, nv);
    }
  }

  void notifyKeyValue(Node node, Object ov, Object nv) {
    if (!same(ov, nv) && !targetsEqual(ov, nv)) {
      leafSet(node, nv);
    }
  }

  /**
   * A covered leaf records the truth and says nothing (S2). A staging it was born with or held from an older landing is
   * that older truth: the hold's commit lands this one (#4904).
   */
  private static void coveredSet(Node node, Object v) {
    node.value = v;
    if (node.pendingValue != NOT_PENDING) {
      node.pendingValue = v;
    }
  }

  /**
   * An adoption's leaf write. A derive's pass that is a lane's work writes the lane's derivation, as its draft
   * writes do: the committed value, and a truth a transaction holds beneath, untouched (#4631).
   */
  private void leafSet(Node node, Object v) {
    // A key a live guess covers: the carrier's judgement of this landing tells its readers; the leaf records (S2).
    StoreTarget t = (StoreTarget) node.host;
    if (optHooks != null && t.o && optHooks.covers(t, node.key, t.h != null && t.h.get(node.key) == node)) {
      coveredSet(node, v);
      return;
    }
    rt.core.setSignal(node, v);
    if (s().passLane != null && !userWrite && node.host instanceof StoreTarget && ((StoreTarget) node.host).fam != null) {
      holdWithDerive((StoreTarget) node.host, node, s().passLane);
    }
  }

  void notifyFoldTail(StoreTarget t, Object old, Object neu) {
    Map<Object, Node> has = t.h;
    // A chained backing being left: what it showed is not what `old` reads now, so everything is told.
    boolean live = isView(old);
    if (has != null) {
      for (Object key : new ArrayList<>(has.keySet())) {
        if (live || shape.has(old, key) != shape.has(neu, key)) {
          leafSet(has.get(key), shape.has(neu, key));
        }
      }
    }
    Node k = t.k;
    if (k != null && (k.subs != null || (k.config & CONFIG_OVERRIDE) != 0)) {
      boolean changed = live
        || (shape.isArray(neu) && shape.isArray(old) ? arrayStructureChanged(old, neu) : membershipChanged(old, neu));
      if (changed) {
        notifyContainer(k, neu);
      }
    }
  }

  void notifyFold(StoreTarget t, Object old, Object neu) {
    if (t.dk != null && !same(old, neu)) {
      bumpDeep(t);
    }
    Map<Object, Node> nodes = t.n;
    if (nodes != null) {
      for (Object key : new ArrayList<>(nodes.keySet())) {
        notifyKeyDiff(nodes.get(key), key, old, neu);
      }
    }
    notifyFoldTail(t, old, neu);
  }

  // ---- read paths

  /** What a setter's scope is keyed by: the family, or the plain store's root. */
  private Object scopeKey(StoreTarget target) {
    if (target.fam != null) {
      return target.fam;
    }
    StoreTarget t = target;
    while (t.u != null) {
      t = t.u;
    }
    return t;
  }

  boolean inDraft(StoreTarget target) {
    return writeScopes != null && writeScopes.contains(scopeKey(target));
  }

  /** A view served inside a draft joins the draft's scope: a store placed in another is written through it. */
  private Object draftServe(StoreTarget target, Object view) {
    if (writeScopes != null && inDraft(target)) {
      StoreTarget ct = shape.targetOf(view);
      if (ct != null && ct.v != null) {
        writeScopes.add(scopeKey(ct));
      }
    }
    return view;
  }

  /** The backing committed readers see: the one before this batch. */
  Object committed(StoreTarget t) {
    Node k = t.k;
    if (k != null) {
      return k.pendingValue != NOT_PENDING ? (k.value) : t.v;
    }
    return t.pb != null ? preBatch(t) : t.v;
  }

  /** The computation a staging is read for: the running one, a root's parent, never a forbidden scope. */
  private Node stagingReader() {
    Owner c = rt.core.context;
    if (c == null) {
      return null;
    }
    if (c.root) {
      c = c.parentComputed;
    }
    return c == null || (c.config & CONFIG_CHILDREN_FORBIDDEN) != 0 || !(c instanceof Node) ? null : (Node) c;
  }

  /** The backing a read is served from: the draft's own staging, a pass's staging, or the committed one. */
  private Object readSource(StoreTarget target, Object key, boolean hasKey, boolean shapeRead) {
    Scheduler q = s();
    if (optHooks != null && userWrite && target.o && !pendingNotify.contains(target) && inDraft(target)) {
      Object draft = ensurePB(target);
      pendingNotify.add(target);
      return draft;
    }
    Object pb = target.pb;
    if (pb == null) {
      return target.v;
    }
    if (inDraft(target) || writeOverride) {
      // A user's setter reading its draft is no pass: it notes the hold, and its writes join it at the setter's exit
      // (#5046, as D-33's guess written after reading another hold's guess does).
      if (userWrite != writeOverride) {
        Node leaf = hasKey && target.n != null ? target.n.get(key) : null;
        Node k = leaf != null ? leaf : target.k;
        if (k != null && (k.config & (CONFIG_HELD | CONFIG_OVERRIDE)) == CONFIG_HELD
          && (leaf != null || !hasKey || heldKeyChanged(target, key, true))) {
          if (userWrite) {
            draftReadTx = q.txOf(k);
          } else {
            q.joinPassTx(q.txOf(k), false);
          }
        }
      }
      return pb;
    }
    Node k = target.k;
    if (hasKey) {
      Node leaf = target.n != null ? target.n.get(key) : null;
      // Unless the container carries the same lane's value: then presence and keys read its frame (#4821).
      if (leaf != null && (leaf.config & CONFIG_OVERRIDE) != 0
        && !(k != null && k.x != null && leaf.x.transaction != null && k.x.transaction == leaf.x.transaction)) {
        return committed(target);
      }
    }
    boolean held = k != null && (k.config & CONFIG_HELD) != 0;
    if (held && hasKey && !heldKeyChanged(target, key, shapeRead)) {
      return pb;
    }
    Node c = stagingReader();
    if (c == null) {
      if (rt.owners.getObserver() != null) {
        return pb;
      }
      if (familyAhead(target)) {
        return pb;
      }
      if (rt.core.verdict == null || (!held && hasKey && !keyChanged(target, key, shapeRead))) {
        return held ? (k.value) : target.v;
      }
      return k == null ? committed(target) : (rt.core.read(k));
    }
    if (!held) {
      if ((c.flags & REACTIVE_STAGED_READ) != 0 && (c.config & (CONFIG_VERDICT | CONFIG_CHILDREN_FORBIDDEN)) == 0) {
        return pb;
      }
      if (hasKey && !keyChanged(target, key, shapeRead)) {
        return committed(target);
      }
      if (k == null) {
        if ((c.config & CONFIG_VERDICT) != 0 && rt.core.stagedScreen(c, null)) {
          return committed(target);
        }
        rt.core.stagedRead(c, null);
        return pb;
      }
    }
    Node kk = k;
    return (rt.core.untrack(() -> rt.core.read(kk)));
  }

  private Object readSource(StoreTarget target) {
    return readSource(target, null, false, false);
  }

  private boolean heldKeyChanged(StoreTarget target, Object key, boolean shapeRead) {
    return changedBetween(target, target.k.value, target.k.pendingValue, key) && !adoptChild(target, key);
  }

  private Map<Object, Boolean> rawsOf(Object frame) {
    Map<Object, Boolean> raws = frameRaws.get(frame);
    if (raws == null) {
      raws = shape.identityMap();
      for (Object key : shape.keys(frame)) {
        Object v = shape.get(frame, key);
        if (v != null && shape.isObject(v)) {
          raws.put(v, Boolean.TRUE);
        }
      }
      frameRaws.put(frame, raws);
    }
    return raws;
  }

  boolean sameRow(Object pv, Object nv, Function<Object, Object> keyFn) {
    return pv != null && shape.isObject(pv) && nv != null && shape.isObject(nv)
      && (keyFn == null || sameKey(keyFn.apply(pv), keyFn.apply(nv)));
  }

  /** A row first read during a held adoption is paired then, as the adoption would have paired it. */
  private boolean adoptChild(StoreTarget target, Object key) {
    Node k = target.k;
    Object old = (k.value);
    Object pending = k.pendingValue;
    Object ov = shape.get(old, key);
    Object nv = shape.get(pending, key);
    boolean keyed = shape.isArray(old);
    if (target.s || (keyed && target.fam == null) || !sameRow(ov, nv, keyed ? target.fam.key : null)
      || !shape.isWrappable(ov) || !shape.isWrappable(nv) || shape.isArray(ov) != shape.isArray(nv)
      || lookupTarget(ov, target.fam) != null || lookupTarget(nv, target.fam) != null
      || rawsOf(old).containsKey(nv) || rawsOf(pending).containsKey(ov)) {
      return false;
    }
    StoreTarget ct = shape.targetOf(wrap(ov, target, key));
    if (ct == null || !same(ct.v, ov)) {
      return false;
    }
    adoptPB(ct, nv, false);
    s().holdNode(getContainerNode(ct), s().txOf(k));
    return true;
  }

  private boolean familyAhead(StoreTarget target) {
    return target.fam != null && rt.core.context == null && !(target.k != null && (target.k.config & CONFIG_HELD) != 0);
  }

  private boolean keyChanged(StoreTarget target, Object key, boolean shapeRead) {
    return changedBetween(target, committed(target), target.pb, key);
  }

  private boolean changedBetween(StoreTarget target, Object v, Object pb, Object key) {
    if (target.ch || isView(pb) || !shape.sameKind(pb, v)) {
      return true;
    }
    boolean inNew = shape.has(pb, key);
    if (inNew != shape.has(v, key)) {
      return true;
    }
    if (!inNew) {
      return false;
    }
    Object nv = shape.get(pb, key);
    Object ov = shape.get(v, key);
    return !same(ov, nv) && !sameLogicalSlot(target, ov, nv);
  }

  private Object nodeValue(Node node, StoreTarget target) {
    Owner context = rt.core.context;
    if (node.pendingValue != NOT_PENDING && (node.config & CONFIG_HELD) == 0 && target.fam != null
      && (context == null || (target.fam.node != null && (target.fam.node.statusFlags & STATUS_UNINITIALIZED) != 0))) {
      if (context != null && rt.core.tracking) {
        rt.graph.link(node, (Node) context);
      }
      return node.pendingValue;
    }
    return rt.core.read(node);
  }

  private Object serveDataKey(StoreTarget target, Object key, Object backingValue, Object src, Node node) {
    boolean chained = target.ch && same(src, target.v);
    Object v = backingValue;
    if (!inDraft(target) && !writeOverride) {
      if (node == null && rt.owners.getObserver() != null) {
        node = getNode(target, key);
      }
      if (node != null) {
        Object nv = nodeValue(node, target);
        if (chained) {
          // The link follows the inner store: its value is what was just read through it.
          node.value = backingValue;
        } else {
          v = nv;
        }
      }
    }
    return serveKeyValue(target, key, v, chained, node);
  }

  /**
   * The value of key as the reader gets it (the tail of serveDataKey, for the optimistic hook's carrier read too):
   * shallow-served, a chained raw resolved to the inner store's, a wrappable wrapped (cached on the key's node).
   */
  Object serveKeyValue(StoreTarget target, Object key, Object v, boolean chained, Node node) {
    if (target.ch && !chained && v != null && shape.isObject(v)) {
      StoreTarget vt = shape.targetOf(v);
      if (vt == null || !same(vt.px, v)) {
        v = resolveChainedRaw(target, key, v);
      }
    }
    // After the chained resolve: a shallow view serves the inner store's proxy, so a guess's draft writes the view's
    // copy, never the source store (CS-R4, CS-R43, F-11, #5027).
    if (target.s) {
      return serveShallow(target, key, v);
    }
    if (node != null) {
      if (v != null && node.pxv != null && same(node.pxv, v) && !isUndefined(v)) {
        return draftServe(target, node.px);
      }
      if (!shape.isWrappable(v)) {
        return v;
      }
      Object p = wrap(v, target, key);
      node.px = p;
      node.pxv = v;
      return draftServe(target, p);
    }
    if (!shape.isWrappable(v)) {
      return v;
    }
    return draftServe(target, wrap(v, target, key));
  }

  /** A raw read from a chained target's own staging, as the inner store's view of it when it has one. */
  Object resolveChainedRaw(StoreTarget target, Object key, Object v) {
    StoreTarget innerT = shape.targetOf(target.v);
    if (innerT == null) {
      return v;
    }
    if (innerT.ch) {
      Object iv = resolveChainedRaw(innerT, key, v);
      return same(iv, v) ? v : wrap(iv, innerT, key);
    }
    StoreTarget ownedBy = lookupTarget(v, innerT.fam);
    if (ownedBy != null) {
      return ownedBy.px;
    }
    if ((same(shape.get(innerT.v, key), v) || (innerT.pb != null && same(shape.get(innerT.pb, key), v))) && shape.isWrappable(v)) {
      return wrap(v, innerT, key);
    }
    return v;
  }

  static boolean linkedTo(Node c, Node n) {
    for (Link s = n.subs; s != null; s = s.nextSub) {
      if (s.sub == c) {
        return true;
      }
    }
    return false;
  }

  /** A read through a derived store pulls its derive first: the firewall. */
  /** Does n read c, through any chain of computations? Only nodes above c can reach it (a signal has no height). */
  private static boolean feeds(Node n, Node c) {
    for (Link l = n.deps; l != null; l = l.nextDep) {
      Node d = l.dep;
      if (d == c || (d.height > c.height && feeds(d, c))) {
        return true;
      }
    }
    return false;
  }

  private void pullFamily(StoreTarget target) {
    Node fw = target.fam.node;
    if (fw == null || writeOverride || inDraft(target)) {
      return;
    }
    Scheduler q = s();
    // A reader the derive itself reads through (its row handed back into its own source, #4970, #4972) is the
    // derive's input, not its reader: it reads the leaves as the derive last wrote them. Pulling or linking the derive
    // from it is a cycle: each pass lifted it above the derive that sits above it, without bound.
    Owner ctx = rt.core.context;
    if (ctx instanceof Node && ((Node) ctx).subs != null && feeds(fw, (Node) ctx)) {
      return;
    }
    if ((fw.statusFlags & (STATUS_PENDING | STATUS_ERROR)) != 0 || (fw.config & CONFIG_STAGED_ERROR) != 0) {
      if (rt.core.verdict == null && (fw.statusFlags & STATUS_PENDING) != 0 && optHooks != null && optHooks.stands(target)) {
        return;
      }
      Owner c = rt.core.context;
      if (c instanceof Node && ((Node) c).type == EFFECT_RENDER && (fw.statusFlags & STATUS_PENDING) != 0
        && (fw.config & CONFIG_HELD) != 0 && q.flushTransaction != q.txOf(fw) && !linkedTo((Node) c, fw)) {
        return;
      }
      if (c instanceof Node && (fw.config & CONFIG_STAGED_ERROR) != 0) {
        rt.graph.link(fw, (Node) c);
      }
      // D-30: a derive that is a verdict reader only through what it reads, waiting on a flight it read as a lane's
      // work: its reader reads that flight as the memo's reader would (S-46).
      if (q.observeFlightHook != null && (fw.config & CONFIG_VERDICT) != 0 && (fw.flags & (EFFECT_RENDER << 21)) == 0
        && rt.core.tracking) {
        for (Link l = fw.deps; l != null; l = l.nextDep) {
          if ((l.dep.statusFlags & STATUS_PENDING) != 0) {
            rt.core.read(l.dep);
          }
        }
      }
      rt.core.read(fw);
    } else {
      // #4782: the pull a tracked read makes: the derive brought up to date now and the reader lifted above it (a
      // leaf has no fn, so a reader of the leaves carries no height from the derive).
      Owner r = rt.core.context;
      if (r != null && r.root) {
        r = r.parentComputed;
      }
      if (r instanceof Node) {
        rt.core.pullComputed(fw, (Node) r);
      }
      rt.core.untrack(() -> rt.core.read(fw));
      if (q.observeFlightHook != null && (fw.config & CONFIG_VERDICT) != 0 && (fw.flags & (EFFECT_RENDER << 21)) == 0
        && rt.core.tracking) {
        StoreFamily fam = target.fam;
        fam.w = 0;
        for (Link l = fw.deps; l != null; l = l.nextDep) {
          if ((l.dep.statusFlags & STATUS_PENDING) != 0) {
            fam.w = 1;
            rt.core.read(l.dep);
          }
        }
      }
    }
  }

  /** A derive's write is its lane's derivation, or held with the derive when the derive is held. */
  private void holdWithDerive(StoreTarget target, Node node, Transaction lane) {
    Scheduler q = s();
    Node fw = target.fam != null ? target.fam.node : null;
    if (q.laneStageHook != null && lane != null && node.pendingValue != NOT_PENDING && (node.config & CONFIG_OVERRIDE) == 0) {
      q.list(node, lane);
      node.config |= CONFIG_OVERRIDE;
      return;
    }
    if (fw != null && (fw.config & CONFIG_HELD) != 0 && node.pendingValue != NOT_PENDING
      && (node.config & (CONFIG_HELD | CONFIG_OVERRIDE)) == 0) {
      q.holdNode(node, q.txOf(fw));
      node.x.reask = fw.x.reask;
    }
  }

  private Object enumerationSource(StoreTarget target) {
    if (!inDraft(target) && !writeOverride && rt.owners.getObserver() != null) {
      Object base = rt.core.read(getContainerNode(target));
      if (optHooks != null && target.o) {
        Object frame = optHooks.frame(target);
        if (frame != NOT_PENDING) {
          return frame;
        }
      }
      return base;
    }
    Object src = readSource(target);
    return optRead(target) ? optHooks.view(target, src, false) : src;
  }

  private boolean optRead(StoreTarget target) {
    return optHooks != null && target.o && !inDraft(target) && !writeOverride;
  }

  // ---- the proxy's traps

  private void touch(StoreTarget target, Object key) {
    WrittenKeys wk = target.wk;
    if (pendingNotify.add(target)) {
      if (wk != null && wk != WK_ALL) {
        wk = new WrittenKeys();
        wk.u = target.wk;
        target.wk = wk;
      }
    }
    if (wk != WK_ALL) {
      if (target.wk == null) {
        target.wk = new WrittenKeys();
      }
      target.wk.add(key);
    }
  }

  private void witness(StoreTarget target, Object key) {
    if (rt.core.verdict != null && affectsHooks != null && rt.owners.getObserver() == null) {
      affectsHooks.witness(target, key);
    }
  }

  /** The get trap: the value at key, a view when it is an object the store wraps. */
  Object get(StoreTarget target, Object key) {
    witness(target, key);
    if (target.fam != null) {
      pullFamily(target);
    }
    // S2: a key a live guess changed reads through the target's carrier, tracked; its own leaf is silent meanwhile.
    // In the user's draft: a read of another action's live guess (#4788).
    if (optHooks != null && target.o && !writeOverride) {
      if (inDraft(target)) {
        optHooks.drafted(target, key, false);
      } else {
        Object v = optHooks.read(target, key);
        if (v != NOT_PENDING) {
          return v;
        }
      }
    }
    Node node0 = target.n != null ? target.n.get(key) : null;
    // A chained target's node is a subscription point and reads through below, a lane value on it included (#4762).
    if (writeScopes == null && !writeOverride && node0 != null && !target.ch) {
      Object nv = nodeValue(node0, target);
      if (nv == null || !shape.isObject(nv)) {
        return nv;
      }
      if (target.s) {
        return serveShallow(target, key, nv);
      }
      if (node0.pxv != null && same(node0.pxv, nv)) {
        return node0.px;
      }
      if (shape.isWrappable(nv)) {
        Object p = wrap(nv, target, key);
        node0.px = p;
        node0.pxv = nv;
        return p;
      }
      return nv;
    }
    Object src = readSource(target, key, true, false);
    Object v = shape.get(src, key);
    if (isUndefined(v) && !shape.has(src, key)) {
      if (target.ch && same(src, target.v)) {
        return serveDataKey(target, key, v, src, node0);
      }
      if (!inDraft(target)) {
        if (rt.owners.getObserver() != null) {
          getNode(target, key);
        }
        Node node = target.n != null ? target.n.get(key) : null;
        if (node != null) {
          Object nv = nodeValue(node, target);
          if (target.s) {
            return serveShallow(target, key, nv);
          }
          return shape.isWrappable(nv) ? draftServe(target, wrap(nv, target, key)) : nv;
        }
      }
      return v;
    }
    return serveDataKey(target, key, v, src, node0);
  }

  /** The has trap: presence of a key, tracked apart from its value. */
  boolean has(StoreTarget target, Object key) {
    witness(target, key);
    if (target.fam != null) {
      pullFamily(target);
    }
    // In the user's draft: presence a live guess changed (#4812).
    if (optHooks != null && target.o && !writeOverride && inDraft(target)) {
      optHooks.drafted(target, key, true);
    }
    // S2: presence of a key a live guess changed is the carrier frame's.
    if (optRead(target)) {
      Boolean guessed = optHooks.has(target, key);
      if (guessed != null) {
        return guessed;
      }
    }
    Object src = readSource(target, key, true, false);
    if (!inDraft(target) && !writeOverride) {
      if (rt.owners.getObserver() != null) {
        Node node = getHasNode(target, key);
        Object nv = rt.core.read(node);
        if (!target.ch || !same(src, target.v)) {
          return Signals.truthy(nv);
        }
        boolean present = shape.has(src, key);
        // The link follows the inner store (S4).
        node.value = present;
        return present;
      }
    }
    return shape.has(src, key);
  }

  /** The ownKeys trap: the keys, tracked as membership. */
  List<Object> ownKeys(StoreTarget target) {
    witness(target, null);
    if (target.fam != null) {
      pullFamily(target);
    }
    if (optHooks != null && target.o && !writeOverride && inDraft(target)) {
      optHooks.drafted(target, null, true);
    }
    return shape.keys(enumerationSource(target));
  }

  /**
   * The getOwnPropertyDescriptor trap: the raw value at key in a one-element array, or null when the key is not
   * there. A reader that already holds the container, as an enumeration does, reads through it and makes no
   * presence node.
   */
  Object[] descriptor(StoreTarget target, Object key) {
    Owner obs = rt.owners.getObserver();
    witness(target, key);
    if (target.fam != null) {
      pullFamily(target);
    }
    boolean plain = obs != null && !inDraft(target) && !writeOverride;
    boolean enumerating = plain && observerHoldsContainer(target, obs);
    // S2: a key a live guess changed is described from the carrier's frame, before the presence node answers.
    if (!enumerating && optRead(target)) {
      Object guessed = optHooks.descriptor(target, key);
      if (guessed != NO_GUESS) {
        return (Object[]) guessed;
      }
    }
    Object src;
    if (enumerating) {
      src = enumerationSource(target);
    } else if (plain) {
      Node node = getHasNode(target, key);
      boolean present = Signals.truthy(rt.core.read(node));
      src = readSource(target, key, true, true);
      if (!present && (!target.ch || !shape.has(src, key))) {
        return null;
      }
    } else {
      src = readSource(target, key, true, true);
    }
    return shape.has(src, key) ? new Object[] {shape.get(src, key)} : null;
  }

  /** The observer's latest dependency of this pass is the container: it is enumerating. */
  private boolean observerHoldsContainer(StoreTarget target, Owner obs) {
    Node k = target.k;
    if (k == null) {
      return false;
    }
    Link l = k.subsTail;
    return l != null && l.sub == obs
      && ((obs.flags & REACTIVE_RECOMPUTING_DEPS) == 0 || l.gen == ((Node) obs).depGen);
  }

  /** An array's length, read as its own key as in Solid. */
  int length(StoreTarget target) {
    Object n = get(target, StoreShape.LENGTH);
    return n instanceof Number ? ((Number) n).intValue() : shape.length(readSource(target));
  }

  /** Solid's store[$TRACK]: subscribes to membership and order. */
  void track(StoreTarget target) {
    if (target.fam != null) {
      pullFamily(target);
    }
    if (!inDraft(target) && rt.owners.getObserver() != null) {
      rt.core.read(getContainerNode(target));
      // Link the optimistic carrier as enumerationSource does: else a $TRACK-only reader never sees structural guesses
      // and is not re-run on revert (#5007).
      if (optHooks != null && target.o && !writeOverride) {
        optHooks.frame(target);
      }
      Object src = readSource(target);
      if (isView(src)) {
        track(shape.targetOf(src));
      }
    }
  }

  /** The set trap. Outside the setter's draft a write is ignored: a store is read-only there. */
  void set(StoreTarget target, Object key, Object value) {
    boolean draft = inDraft(target);
    if (!draft && !writeOverride) {
      return;
    }
    // A derived store's draft keeps a proxy of another store, and the key chains to it (#4845); its own drafts unwrap.
    StoreTarget vt = value != null && shape.isObject(value) ? shape.targetOf(value) : null;
    Object uv = target.s || (target.fam != null && (vt == null || vt.fam != target.fam)) ? value : unwrapValue(value);
    Object pb = ensurePB(target);
    if (pb == DROPPED) {
      return;
    }
    if (userWrite && target.k != null && (target.k.config & CONFIG_HELD) != 0) {
      deferredReleases.add(getNode(target, key));
    }
    if (shape.isArray(pb)) {
      touch(target, key);
      if (key == StoreShape.LENGTH) {
        target.wk = WK_ALL;
      } else {
        touch(target, StoreShape.LENGTH);
      }
    } else {
      touch(target, key);
    }
    rawSet(pb, key, uv);
    if (target.s && uv != null && shape.isObject(uv)) {
      markRawOne(uv, key);
    }
    if (!draft) {
      notifyWrites(target);
    }
  }

  /**
   * A list's count elements at at replaced by items, in a draft (ADR 0037): what writing each index from at on and the
   * length would do, Solid's way of moving a list's elements, done in one copy of the backing array. The same keys are
   * written, so what it notifies is what those writes would; with no node on an index, as when nothing reads the list
   * by index, it notifies only the length and the list's membership. Not Solid's: a graph's copy of a store applies a
   * list's changes with it, and a test holds it equal to the index writes.
   */
  void splice(StoreTarget target, int at, int count, Object[] items) {
    boolean draft = inDraft(target);
    if (!draft && !writeOverride) {
      return;
    }
    Object pb = ensurePB(target);
    if (pb == DROPPED) {
      return;
    }
    if (!shape.isArray(pb)) {
      throw new IllegalStateException("a splice of something that is not a list");
    }
    int n = shape.length(pb);
    if (at < 0 || count < 0 || at + count > n) {
      throw new IndexOutOfBoundsException("splice of " + count + " at " + at + " in " + n);
    }
    Object[] uvs = new Object[items.length];
    for (int i = 0; i < items.length; i++) {
      Object value = items[i];
      StoreTarget vt = value != null && shape.isObject(value) ? shape.targetOf(value) : null;
      uvs[i] = target.s || (target.fam != null && (vt == null || vt.fam != target.fam)) ? value : unwrapValue(value);
    }
    int newN = n - count + items.length;
    // The keys the index writes would write: every index from at to the longer of the two lengths, and the length.
    int last = count == items.length ? at + count : Math.max(n, newN);
    if (userWrite && target.k != null && (target.k.config & CONFIG_HELD) != 0) {
      for (int i = at; i < last; i++) {
        deferredReleases.add(getNode(target, i));
      }
      deferredReleases.add(getNode(target, StoreShape.LENGTH));
    }
    if (newN != n) {
      touch(target, StoreShape.LENGTH);
      target.wk = WK_ALL;
    } else {
      for (int i = at; i < last; i++) {
        touch(target, i);
      }
      touch(target, StoreShape.LENGTH);
    }
    if (snapshots != null) {
      snapshots.remove(pb);
    }
    shape.splice(pb, at, count, uvs);
    if (target.s) {
      for (int i = 0; i < uvs.length; i++) {
        if (uvs[i] != null && shape.isObject(uvs[i])) {
          markRawOne(uvs[i], at + i);
        }
      }
    }
    if (!draft) {
      notifyWrites(target);
    }
  }

  /** The deleteProperty trap. */
  void delete(StoreTarget target, Object key) {
    boolean draft = inDraft(target);
    if (!draft && !writeOverride) {
      return;
    }
    Object pb = ensurePB(target);
    if (pb == DROPPED) {
      return;
    }
    touch(target, key);
    if (shape.has(pb, key)) {
      rawDelete(pb, key);
    }
    if (!draft) {
      notifyWrites(target);
    }
  }

  // ---- setter and creation

  /** Solid's storeSetter: fn writes the draft, and its writes are notified when the outermost setter returns. */
  void storeSetter(Object view, Function<Object, Object> fn, boolean guard) {
    Owner context = rt.core.context;
    if (guard && context != null && (context.config & CONFIG_CHILDREN_FORBIDDEN) == 0 && rt.core.disposalDepth == 0) {
      throw new IllegalStateException(Core.REACTIVE_WRITE_IN_OWNED_SCOPE_SIGNAL_MESSAGE);
    }
    StoreTarget target = shape.targetOf(view);
    if (guard && target != null && target.o && target.fam.node != null) {
      Lanes.guardOptimisticBeforeLoad(target.fam.node);
    }
    Set<Object> prevScopes = writeScopes;
    writeScopes = Collections.newSetFromMap(new IdentityHashMap<>());
    writeScopes.add(scopeKey(target));
    boolean prevUser = userWrite;
    userWrite = guard;
    if (writing == 0 && !pendingNotify.isEmpty()) {
      pendingNotify.clear();
    }
    writing++;
    Object result;
    try {
      result = fn.apply(view);
      // A returned replacement on an optimistic family is a user's edit whose slot is the point of write (S-59):
      // written into the draft as the keyed diff, so it makes the writes the field edit would.
      if (optHooks != null && guard && target.o && !writeOverride && result != null && !same(result, view)
        && shape.isWrappable(result)) {
        optHooks.reconcile(view, unwrapValue(result), target.fam != null ? target.fam.key : null);
        result = null;
      }
    } finally {
      writing--;
      writeScopes = prevScopes;
      try {
        if (writing == 0 && !pendingNotify.isEmpty()) {
          if (draftReadTx != null) {
            s().joinFuture(draftReadTx);
          }
          List<StoreTarget> touched = new ArrayList<>(pendingNotify);
          pendingNotify.clear();
          for (StoreTarget t : touched) {
            notifyWrites(t);
          }
          if (directCommit) {
            for (StoreTarget t : touched) {
              if (t.pb != null) {
                foldTarget(t, t.v);
              }
            }
          }
        }
      } finally {
        userWrite = prevUser;
        if (writing == 0) {
          draftReadTx = null;
        }
      }
    }
    if (guard && result instanceof java.util.concurrent.CompletionStage) {
      throw new IllegalStateException(ASYNC_STORE_SETTER_MESSAGE);
    }
    // A returned replacement off the optimistic path is adopted as the incoming truth.
    if (result != null && !same(result, view) && shape.isWrappable(result)) {
      adoptPB(target, unwrapValue(result), true);
    }
    if (guard && heldDerivationHit) {
      heldDerivationHit = false;
      Node fw = target.fam.node;
      if ((fw.flags & REACTIVE_DIRTY) == 0) {
        fw.flags = (fw.flags & ~REACTIVE_CHECK) | REACTIVE_DIRTY;
        s().dirtyQueue.insertIntoHeap(fw);
        s().schedule();
      }
    }
  }

  /** Solid's createStore(initialValue): the view of a store over value. */
  Object createStore(Object value) {
    return createStore(value, false);
  }

  /** Solid's createStore(value, {shallow}). */
  Object createStore(Object value, boolean shallow) {
    shape();
    if (shallow) {
      // Never both deep-wrapped and raw (R41/R44): a value already tracked as a deep store cannot be ingested shallow.
      StoreTarget existing = lookupTarget(value, null);
      String what = shape.isArray(value) ? "list" : "map";
      if (existing != null && !existing.s) {
        throw new IllegalStateException("A shallow store was given a " + what + " another store already tracks field by"
          + " field, and one object cannot be both, since that store would stop seeing changes to it. Give the shallow"
          + " store a new " + what + " holding objects of its own, such as copies of the rows (ADR 0035).");
      }
      if (shape.targetOf(value) != null) {
        throw new IllegalStateException("A shallow store was given another store's " + what + " itself, as its get()"
          + " hands it out. Give the shallow store a new " + what + " holding objects of its own, such as copies of"
          + " the rows: the rows another store hands out before anything wrote them are its own objects too (ADR 0035).");
      }
    }
    Object proxy = wrap(value, null, null, null);
    if (shallow) {
      shape.targetOf(proxy).s = true;
      markRawIngest(value);
    }
    return proxy;
  }

  // ---- reconcile (store/reconcile.ts): the immutable-diff adoption channel

  /**
   * Port of store/reconcile.ts: adopts incoming as the backing at every level that has a view, with no copy
   * and no write to what was given, notifies only where nodes exist, and descends into a changed pair only
   * where something below is listened to. Rows of a keyed array match by key from the first misalignment,
   * so a row that survives keeps its view.
   */
  void reconcileState(Object value, Object state, Function<Object, Object> keyFn, boolean replace) {
    StoreTarget t = state != null && shape.isObject(state) ? shape.targetOf(state) : null;
    if (state == null) {
      throw new IllegalStateException("Cannot reconcile null or undefined state");
    }
    if (t == null || !same(t.px, state)) {
      throw new IllegalStateException("reconcile target is not a store proxy");
    }
    // A user's reconcile on an optimistic family is an optimistic edit: the keyed diff is written into the draft.
    if (optHooks != null && t.o && userWrite) {
      optHooks.reconcile(state, unwrapValue(value), keyFn);
      return;
    }
    // Replace-mode root handed another store's view: chain to it.
    if (replace && !same(value, state) && isView(value)) {
      Object prev = t.pb != null ? t.pb : t.v;
      if (!same(prev, value)) {
        adoptPB(t, value, true);
      }
      return;
    }
    Object incoming = unwrapValue(value);
    if (keyFn != null) {
      Object prev = t.pb != null ? t.pb : t.v;
      Object eq = keyFn.apply(prev);
      if (eq != null && !sameKey(keyFn.apply(incoming), eq)) {
        if (!replace) {
          throw new IllegalStateException("Cannot reconcile states with different identity");
        }
        // A different entity at the root: the old backing is disowned and the new one adopted whole.
        if (isOwned(prev)) {
          owned.remove(prev);
        } else {
          lookupMap(t.fam).remove(prev);
        }
        forgetMoved(prev, t.fam);
        adoptPB(t, incoming, true);
        return;
      }
    }
    applyAdopt(t, incoming, keyFn, replace);
  }

  private boolean leafSame(Object ov, Object nv) {
    return nv != null && shape.isObject(nv) ? targetsEqual(ov, nv) : same(ov, nv);
  }

  private void applyAdopt(StoreTarget t, Object incoming, Function<Object, Object> keyFn, boolean proj) {
    Object old = t.pb != null ? t.pb : t.v;
    if (same(incoming, old) && !isOwned(old)) {
      return;
    }
    // A returned landing pairs its new objects with the row targets first, as the derive's draft does (#4907).
    Object prevView = old;
    if (optHooks != null && t.o) {
      optHooks.pair(t, incoming, true);
      prevView = optHooks.view(t, old, false);
    }
    boolean nextArr = shape.isArray(incoming);
    boolean shallow = t.s;
    adoptPB(t, incoming, false);
    if (shallow) {
      markRawIngest(incoming);
    }
    boolean bumped = t.dk == null;
    if (shape.isArray(prevView) != nextArr || isView(old)) {
      notifyFold(t, old, incoming);
      return;
    }
    Map<Object, Node> nodes = t.n;
    int nodesHit = 0;
    if (nextArr) {
      int plen = shape.length(prevView);
      int nlen = shape.length(incoming);
      if (keyFn != null && !shallow) {
        int i = 0;
        for (int end = Math.min(plen, nlen); i < end; i++) {
          Object nv = shape.get(incoming, i);
          Object pvRaw = shape.get(prevView, i);
          if (!same(pvRaw, nv) && !sameRow(pvRaw, nv, keyFn)) {
            break;
          }
          if (nv != null && shape.isObject(nv) && (!same(pvRaw, nv) || isOwned(nv))) {
            descend(unwrapValue(pvRaw), nv, keyFn, proj, t, i);
          }
          if (!bumped && !leafSame(pvRaw, nv)) {
            bumpDeep(t);
            bumped = true;
          }
          Node node = nodes != null ? nodes.get(i) : null;
          if (node != null) {
            nodesHit++;
            notifyKeyValue(node, shape.get(old, i), nv);
          }
        }
        if (!bumped && i < nlen) {
          bumpDeep(t);
        }
        int structStart = i;
        // The previous rows' places by key, from the first misalignment on: a key's one place, or its places in order
        // when it has more than one, which Solid's map of arrays holds; one entry per key, as most keys are unique.
        Map<Object, Object> prevByKey = null;
        for (; i < nlen; i++) {
          Object nv = shape.get(incoming, i);
          if (nv != null && shape.isObject(nv)) {
            Object nk = keyFn.apply(nv);
            Object pv = null;
            if (nk != null) {
              if (prevByKey == null) {
                prevByKey = new java.util.HashMap<>(Math.max(16, (plen - structStart) * 4 / 3 + 1));
                for (int j = structStart; j < plen; j++) {
                  Object p = unwrapValue(shape.get(prevView, j));
                  if (p != null && shape.isObject(p)) {
                    Object pk = keyFn.apply(p);
                    if (pk != null) {
                      Object had = prevByKey.putIfAbsent(pk, j);
                      if (had instanceof Integer) {
                        java.util.ArrayDeque<Integer> places = new java.util.ArrayDeque<>(4);
                        places.add((Integer) had);
                        places.add(j);
                        prevByKey.put(pk, places);
                      } else if (had != null) {
                        @SuppressWarnings("unchecked")
                        java.util.ArrayDeque<Integer> places = (java.util.ArrayDeque<Integer>) had;
                        places.add(j);
                      }
                    }
                  }
                }
              }
              Object m = prevByKey.get(nk);
              if (m instanceof Integer) {
                pv = unwrapValue(shape.get(prevView, (Integer) m));
                prevByKey.remove(nk);
              } else if (m != null) {
                @SuppressWarnings("unchecked")
                java.util.ArrayDeque<Integer> places = (java.util.ArrayDeque<Integer>) m;
                pv = unwrapValue(shape.get(prevView, places.poll()));
                if (places.isEmpty()) {
                  prevByKey.remove(nk);
                }
              }
            } else {
              pv = unwrapValue(shape.get(prevView, i));
            }
            descend(pv, nv, keyFn, proj, t, i);
          }
          Node node = nodes != null ? nodes.get(i) : null;
          if (node != null) {
            nodesHit++;
            notifyKeyDiff(node, i, old, incoming);
          }
        }
      } else {
        int dlen = Math.min(plen, nlen);
        for (int i = 0; i < nlen; i++) {
          Object nvP = shape.get(incoming, i);
          Object pvP = shape.get(prevView, i);
          if (!shallow && i < dlen && nvP != null && shape.isObject(nvP)) {
            descend(unwrapValue(pvP), nvP, keyFn, proj, t, i);
          }
          if (!bumped && !leafSame(pvP, nvP)) {
            bumpDeep(t);
            bumped = true;
          }
          Node node = nodes != null ? nodes.get(i) : null;
          if (node != null) {
            nodesHit++;
            notifyKeyDiff(node, i, old, incoming);
          }
        }
      }
      if (nodes != null && nodesHit < t.nc) {
        for (Object key : new ArrayList<>(nodes.keySet())) {
          if (!(key instanceof Integer && (Integer) key >= 0 && (Integer) key < nlen)) {
            notifyKeyDiff(nodes.get(key), key, old, incoming);
          }
        }
      }
      notifyFoldTail(t, old, incoming);
      return;
    }
    for (Object k : shape.keys(incoming)) {
      Object nv = shape.get(incoming, k);
      Object ov = shape.get(old, k);
      if (optHooks != null && same(ov, nv) && !same(prevView, old)) {
        ov = shape.get(prevView, k);
      }
      boolean isObj = nv != null && shape.isObject(nv);
      Node node = nodes != null ? nodes.get(k) : null;
      if (same(ov, nv) && (!isObj || !isOwned(nv))) {
        if (node != null) {
          nodesHit++;
        }
        continue;
      }
      if (isObj && !shallow) {
        descend(unwrapValue(shape.get(prevView, k)), nv, keyFn, proj, t, k);
      }
      if (!bumped && !(isObj ? targetsEqual(ov, nv) : same(ov, nv))) {
        bumpDeep(t);
        bumped = true;
      }
      if (node != null) {
        nodesHit++;
        notifyKeyValue(node, ov, nv);
      }
    }
    if (nodes != null && nodesHit < t.nc) {
      for (Object key : new ArrayList<>(nodes.keySet())) {
        if (!shape.has(incoming, key)) {
          notifyKeyDiff(nodes.get(key), key, old, incoming);
        }
      }
    }
    notifyFoldTail(t, old, incoming);
  }

  private void descend(Object pv, Object nv, Function<Object, Object> keyFn, boolean proj, StoreTarget t, Object k) {
    if (pv == null || !shape.isObject(pv)) {
      return;
    }
    StoreFamily fam = t.fam;
    nv = unwrapValue(nv);
    StoreTarget ct = lookupTarget(pv, fam);
    // The very object, as a row that only moved is: one lookup answers both.
    StoreTarget nt = nv == pv ? ct : lookupTarget(nv, fam);
    if (ct != null && !sameKey(ct.pk, k)) {
      // A row that is still at its own slot of the committed frame is not this slot's.
      if (same(shape.get(t.v, ct.pk), ct.v)) {
        ct = null;
      } else if (ct.u == t) {
        ct.pk = k;
      }
    }
    if (nt != null && nt != ct) {
      if (same(nt.v, nv)) {
        if (nt.u == t) {
          nt.pk = k;
        }
        return;
      }
      lookupMap(fam).remove(nv);
      forgetMoved(nv, fam);
    }
    if (ct == null || !shape.isWrappable(nv) || isRawValue(nv) || shape.isArray(pv) != shape.isArray(nv)) {
      return;
    }
    if (!(k instanceof Integer) && keyFn != null) {
      Object pk = keyFn.apply(pv);
      Object nk = keyFn.apply(nv);
      if (pk != null && nk != null && !sameKey(pk, nk)) {
        return;
      }
    }
    if (!proj && keyFn != null && !ct.d) {
      return;
    }
    applyAdopt(ct, nv, keyFn, proj);
  }

  // ---- projection (store/projection.ts): a derived store

  /** A derive: given its draft, it writes it or returns the value, now, as a CompletionStage or as an AsyncIterable. */
  @FunctionalInterface
  public interface Derive {
    Object apply(Object draft) throws Exception;
  }

  /** Wraps the commit of a derive's answer, as an optimistic store does. */
  @FunctionalInterface
  interface WrapCommit {
    void wrap(Runnable write, Object value);
  }

  private Object wrapDraft(Object inner, java.util.function.BooleanSupplier isActive,
      java.util.function.Consumer<Runnable> aroundWrite, Runnable afterWrite, java.util.function.IntSupplier asking) {
    Scheduler q = s();
    return shape.draftView(inner, new StoreShape.DraftControl() {
      @Override public <T> T read(java.util.function.Supplier<T> op) {
        writeOverride = true;
        try {
          return op.get();
        } finally {
          writeOverride = false;
        }
      }

      @Override public void mutate(Runnable op) {
        if (!isActive.getAsBoolean()) {
          return;
        }
        writeOverride = true;
        int prevQ = q.question;
        if (asking != null) {
          q.question = asking.getAsInt();
        }
        try {
          if (aroundWrite != null) {
            aroundWrite.accept(op);
          } else {
            op.run();
          }
        } finally {
          writeOverride = false;
          q.question = prevQ;
        }
        if (afterWrite != null) {
          afterWrite.run();
        }
      }

      @Override public void alias(Object draft, Object view) {
        StoreTarget t = view != null && shape.isObject(view) ? shape.targetOf(view) : null;
        if (t != null) {
          setLookup(draft, t);
        }
      }
    });
  }

  /** The derive went pending: its leaves' readers wait on the derive itself. */
  void wakeFamily(StoreFamily fam) {
    Node fw = fam.node;
    Errors.NotReadyError error = new Errors.NotReadyError(fw);
    fam.woke = true;
    // A leaf the optimistic engine keeps off the wake.
    java.util.function.Predicate<Node> skip = optHooks != null ? optHooks.ask(fam) : null;
    fam.eachLiveNode(n -> {
      if (n.subs == null || (skip != null && skip.test(n))) {
        return;
      }
      rt.async.addPendingSource(n, fw);
      rt.async.propagateStatus(n, STATUS_PENDING, error);
    });
  }

  /** The derive failed: every live reader re-derives and meets the error at its pull. */
  void errorFamily(StoreFamily fam, Throwable error) {
    fam.eachLiveNode(n -> {
      for (Link l = n.subs; l != null; l = l.nextSub) {
        Node sub = l.sub;
        if (!((sub.statusFlags & STATUS_ERROR) != 0 && sub.x != null && sub.x.error == error)) {
          s().dirtyQueue.enqueueSub(sub);
        }
      }
    });
    s().schedule();
  }

  void settleFamily(StoreFamily fam) {
    if (!fam.woke) {
      return;
    }
    fam.woke = false;
    Node fw = fam.node;
    fam.eachLiveNode(n -> {
      if (n.subs != null) {
        rt.async.settlePendingSource(n, fw);
      }
    });
    s().insertSubs(fw);
  }

  private void familyStatus(StoreFamily fam, int status, Throwable error) {
    if ((status & STATUS_PENDING) != 0) {
      wakeFamily(fam);
    } else if (status == 0) {
      settleFamily(fam);
    } else if ((status & STATUS_ERROR) != 0) {
      errorFamily(fam, error);
    }
  }

  /** One pass of a derive, inside its computed: the draft's writes and the answer's reconcile. */
  void runProjectionComputed(Object wrappedStore, Derive fn, Function<Object, Object> key, WrapCommit wrapCommit,
      java.util.function.Consumer<Runnable> aroundDraftWrite) {
    Scheduler q = s();
    Node owner = (Node) rt.owners.getOwner();
    StoreTarget target = shape.targetOf(wrappedStore);
    StoreFamily fam = target.fam;
    int run = ++fam.run;
    if (q.observeFlightHook != null && (fam.woke || fam.w != 0)) {
      fam.w = 0;
      owner.config &= ~CONFIG_VERDICT;
      // Out of the hold's verdict lane too, where its seat put the pass; never out of a guess's lane (F-6).
      if (q.passLane != null && q.passLane.parent.verdict == q.passLane) {
        q.passLane = null;
      }
    }
    // Open loading window (seedLoadingValue): the observable store is commit #0 for the whole first flight, so
    // the derive works a detached shadow of the seed and draft writes cannot tear through to readers (#2988).
    // Every commit point reconciles the shadow through the normal commit path.
    Object shadow = owner.loading ? shape.detach(target.v, target.s) : null;
    java.util.function.IntSupplier asking = () ->
      q.question != 0 ? q.question : owner.x != null && owner.x.inFlight != null ? owner.x.q : 0;
    Object draft = wrapDraft(wrappedStore, () -> fam.run == run && !rt.owners.isDisposed(owner), aroundDraftWrite, () -> {
      if ((owner.statusFlags & STATUS_PENDING) == 0 && !owner.loading) {
        q.schedule();
      }
    }, asking);
    boolean first = run == 1;
    Runnable pass = () -> storeSetter(draft, st -> {
      Object result;
      try {
        result = fn.apply(shadow != null ? shadow : st);
      } catch (Exception e) {
        throw Errors.<RuntimeException>sneak(e);
      }
      java.util.function.BiConsumer<Object, Boolean> commit = (answer, wake) -> {
        // A shadow run commits a detached copy, never the shadow itself: adoption takes the value by identity, and
        // the live shadow would fuse the draft to the observable store.
        Object v = shadow != null && (answer == null || same(answer, shadow)) ? shape.detach(shadow, target.s) : answer;
        if (v != null && !same(v, st)) {
          Runnable write = () -> {
            int prevQ = q.question;
            q.question = asking.getAsInt();
            try {
              storeSetter(wrappedStore, s2 -> {
                reconcileState(v, s2, key, true);
                return null;
              }, false);
            } finally {
              q.question = prevQ;
            }
          };
          if (wrapCommit != null) {
            wrapCommit.wrap(write, v);
          } else {
            write.run();
          }
        }
        // A landing (not the sync pass's own commit): the readers held pending on the derive settle, unless core keeps
        // the derive pending: lane work this pass served the committed value of a flight still in the air (#4862). The
        // lane breaks out of the flight, the family's readers do not (F-4, #4927); they settle at its landing.
        if ((!first || (owner.statusFlags & STATUS_UNINITIALIZED) == 0)
            && !(q.laneServedHook != null && (owner.statusFlags & STATUS_PENDING) != 0
              && q.laneServedHook.served(owner, null, true))) {
          settleFamily(fam);
        }
        if (wake) {
          q.insertSubs(owner);
        }
      };
      Object sync;
      if (Async.isAsync(result)) {
        sync = rt.async.handleAsync(owner, result, v -> commit.accept(v, true), (error, pending) -> {
          if (first && (owner.statusFlags & STATUS_UNINITIALIZED) != 0) {
            return;
          }
          if (pending) {
            wakeFamily(fam);
          } else {
            errorFamily(fam, error);
          }
        });
      } else {
        // handleAsync's own answer to a plain value, which the port's recompute has inline.
        if (owner.x != null) {
          owner.x.inFlight = null;
          if (q.holdWorkHook != null) {
            owner.config &= ~CONFIG_ASYNC;
          }
        }
        owner.loading = false;
        sync = result;
      }
      // (The status is the one before this pass: recompute sets it after.)
      if (!owner.loading) {
        commit.accept(sync, (owner.statusFlags & (STATUS_PENDING | STATUS_ERROR)) != 0);
      }
      return null;
    }, false);
    try {
      if (first) {
        runDirect(pass);
      } else {
        pass.run();
      }
    } catch (Throwable e) {
      if (!first) {
        if (e instanceof Errors.NotReadyError) {
          wakeFamily(fam);
        } else {
          errorFamily(fam, e);
        }
      }
      throw Errors.<RuntimeException>sneak(e);
    }
    if ((owner.statusFlags & STATUS_PENDING) != 0 && owner.x != null && owner.x.inFlight != null && !owner.loading && !first) {
      wakeFamily(fam);
    }
  }

  /** A derived store's family and root: Solid's createProjectionInternal. fn is null for a plain optimistic store. */
  Object createProjection(Derive fn, Object seed, Function<Object, Object> key, boolean opt) {
    return createProjection(fn, seed, key, opt, false);
  }

  Object createProjection(Derive fn, Object seed, Function<Object, Object> key, boolean opt, boolean shallow) {
    return createProjection(fn, seed, key, opt, shallow, false);
  }

  /** With seedLoadingValue, the seed is commit #0 and shows while the first answer loads. */
  Object createProjection(Derive fn, Object seed, Function<Object, Object> key, boolean opt, boolean shallow,
      boolean seedLoadingValue) {
    shape();
    StoreFamily fam = new StoreFamily();
    fam.opt = opt;
    fam.key = key;
    fam.shallow = shallow;
    fam.st = (status, error) -> familyStatus(fam, status, error);
    Object store = wrap(seed, null, null, fam);
    if (shallow) {
      shape.targetOf(store).s = true;
      markRawIngest(seed);
    }
    if (fn != null) {
      Node node = rt.core.computed(prev -> {
        if (fam.node == null) {
          fam.node = (Node) rt.owners.getOwner();
        }
        runProjectionComputed(store, fn, key, null, null);
        return null;
      }, seedLoadingValue ? loadingWindow() : null);
      node.config &= ~CONFIG_AUTO_DISPOSE;
      fam.node = node;
      node.fam = fam;
    }
    return store;
  }

  /**
   * Solid's createOptimisticStore: a store whose setter's writes are guesses, shown at once and undone when
   * the action that made them ends. With a derive it is a projection too, and a landing confirms a guess.
   */
  Object createOptimisticStore(Derive fn, Object seed, Function<Object, Object> key) {
    return createOptimisticStore(fn, seed, key, false);
  }

  Object createOptimisticStore(Derive fn, Object seed, Function<Object, Object> key, boolean shallow) {
    return createOptimisticStore(fn, seed, key, shallow, false);
  }

  Object createOptimisticStore(Derive fn, Object seed, Function<Object, Object> key, boolean shallow,
      boolean seedLoadingValue) {
    shape();
    if (optHooks == null) {
      optHooks = new StoreOptimistic(rt, this);
    }
    return createProjection(fn, seed, key, true, shallow, seedLoadingValue);
  }

  /** projection.ts's `{ loadingValue: undefined }`: the derive's node opens in its loading window. */
  private static Core.NodeOptions loadingWindow() {
    Core.NodeOptions options = new Core.NodeOptions();
    options.hasLoadingValue = true;
    options.loadingValue = null;
    return options;
  }

  /** Solid's affects(store) and affects(store, key): the record, or one key of it, is about to change. */
  void affects(Object view, Object key, boolean keyed) {
    StoreTarget t = shape.targetOf(view);
    if (affectsHooks == null) {
      affectsHooks = new StoreAffects(rt, this);
    }
    rt.marks.affects(((StoreAffects) affectsHooks).storeMarks(t, key, keyed));
  }

  /** The derive of a derived store's view, Solid's store[$REFRESH]. */
  Node deriveOf(Object view) {
    StoreTarget t = shape.targetOf(view);
    return t != null && t.fam != null ? t.fam.node : null;
  }

  // ---- snapshot and deep

  /** Tracking snapshot: subscribes to every reachable record. */
  Object deep(Object value) {
    StoreTarget t0 = value != null && shape.isObject(value) ? shape.targetOf(value) : null;
    if (t0 == null || !same(t0.px, value)) {
      return value;
    }
    walkDeep(t0, shape.identityMap());
    return snapshotWalk(value, t0.fam);
  }

  private void walkDeep(StoreTarget t, Map<Object, Boolean> visited) {
    walkDeep(t, visited, true);
  }

  /**
   * subscribe false: handOut's walk, which reads nothing and only brings every record up to date and wraps it. It
   * makes no witness, which nothing would ever read, so nothing would let go of it, nor of the record it is for.
   */
  private void walkDeep(StoreTarget t, Map<Object, Boolean> visited, boolean subscribe) {
    if (t.fam != null) {
      pullFamily(t);
    }
    Object src = enumerationSource(t);
    if (visited.put(src, Boolean.TRUE) != null) {
      return;
    }
    if (!subscribe && src == t.walkedFrom && !t.ch) {
      // A hand-out's walk went through this very object before, and nothing below it was an object: its fields are
      // the same, as a write gives a record a new object, so there is nothing to wrap.
      return;
    }
    boolean leaf = true;
    if (subscribe) {
      rt.core.read(getDeepNode(t));
      // A chained backing changes without this store's nodes moving: witness the inner store too.
      for (StoreTarget it = t; it.ch;) {
        it = shape.targetOf(it.v);
        rt.core.read(getContainerNode(it));
        rt.core.read(getDeepNode(it));
      }
    }
    for (Object key : shape.keys(src)) {
      Object child = shape.get(src, key);
      if (child == null || !shape.isObject(child)) {
        continue;
      }
      leaf = false;
      if (t.ch && shape.targetOf(child) == null) {
        child = resolveChainedRaw(t, key, child);
      }
      StoreTarget ct = lookupTarget(child, t.fam);
      if (ct == null) {
        if (!shape.isWrappable(child)) {
          continue;
        }
        // What it wraps to: an object a write replaced wraps to what it became, which its own lookup does not find.
        Object w = wrap(child, t, key);
        ct = shape.isObject(w) ? shape.targetOf(w) : null;
        if (ct == null || !same(ct.px, w)) {
          ct = lookupTarget(child, t.fam);
        }
      }
      if (ct != null) {
        walkDeep(ct, visited, subscribe);
      }
    }
    if (!subscribe) {
      t.walkedFrom = leaf ? src : null;
    }
  }

  /** Non-tracking snapshot of a store's current value: the source object for what was not written. */
  Object snapshot(Object value) {
    StoreTarget t = value != null && shape.isObject(value) ? shape.targetOf(value) : null;
    return snapshotWalk(value, t != null ? t.fam : null);
  }

  private Object snapshotBacking(StoreTarget t) {
    Object backing = t.v;
    Object pb = t.pb;
    if (pb != null) {
      Node k = t.k;
      if (inDraft(t) || writeOverride || k == null || (k.config & CONFIG_HELD) == 0) {
        backing = pb;
      } else if (stagingReader() != null) {
        backing = (rt.core.untrack(() -> rt.core.read(k)));
      }
    }
    return optRead(t) ? optHooks.view(t, backing, false) : backing;
  }

  /**
   * One snapshot's walk: what each raw became, so an object reached twice is one object, and the raws whose
   * record is being built. A raw reached again while it is being built is a cycle, and a cycle is built anew:
   * a kept snapshot inside one would point at the record's last version.
   */
  private final class SnapshotRun {
    final Map<Object, Object> seen = shape.identityMap();
    final Map<Object, Boolean> building = shape.identityMap();
    final boolean keep;
    boolean cycle;
    /** A backing chained to another store's was crossed, or a record that must say where it came from could not. */
    boolean coarse;

    SnapshotRun(boolean keep) {
      this.keep = keep;
    }
  }

  /**
   * A store's value for a reader whose objects track their own fields (the bytecode enhancer's): built as deep
   * builds it, subscribing to nothing, with each object stamped with the record it was built from. NOT_FINE when
   * that cannot be said exactly, where a chained backing serves another store's records, and deep is read instead.
   */
  Object handOut(Object value) {
    StoreTarget t0 = value != null && shape.isObject(value) ? shape.targetOf(value) : null;
    if (t0 == null || !same(t0.px, value) || snapshots == null) {
      return NOT_FINE;
    }
    if (t0.handed != null && !t0.ch && t0.pb == null) {
      // A record with nothing below it, handed out from this very object before: the same object again, as the walk
      // and the snapshot would give it, without them.
      if (t0.fam != null) {
        pullFamily(t0);
      }
      if (t0.handedFrom == snapshotBacking(t0) && t0.handedFrom == enumerationSource(t0)) {
        return t0.handed;
      }
    }
    rt.core.untrack(() -> {
      walkDeep(t0, shape.identityMap(), false);
      return null;
    });
    SnapshotRun run = new SnapshotRun(true);
    Object result = rt.core.untrack(() -> snapshotWalk(value, run, t0.fam));
    if (run.cycle || run.coarse) {
      return NOT_FINE;
    }
    Object backing = snapshotBacking(t0);
    boolean leaf = t0.walkedFrom != null && t0.walkedFrom == backing;
    t0.handedFrom = leaf ? backing : null;
    t0.handed = leaf ? result : null;
    return result;
  }

  /** What handOut answers when a reader has to read deep. */
  public static final Object NOT_FINE = new Object();

  private Object snapshotWalk(Object value, StoreFamily fam) {
    if (snapshots == null || value == null || !shape.isObject(value)) {
      return snapshotWalk(value, new SnapshotRun(false), fam);
    }
    SnapshotRun run = new SnapshotRun(true);
    Object result = snapshotWalk(value, run, fam);
    return run.cycle ? snapshotWalk(value, new SnapshotRun(false), fam) : result;
  }

  private Object snapshotWalk(Object value, SnapshotRun run, StoreFamily fam) {
    if (value == null || !shape.isObject(value)) {
      return value;
    }
    Object src = value;
    StoreTarget found = null;
    int hops = 0;
    for (boolean entry = true;; entry = false) {
      StoreTarget viaView = shape.targetOf(src);
      boolean viaProxy = viaView != null && viaView.v != null;
      StoreTarget t = viaProxy ? viaView : null;
      // In fam, then in the plain stores; in each, an object a write replaced, held where the write did not reach,
      // its target gone, stands for what it became (moved). An adoption can give a target back an object another
      // replaced, so what moved is followed a bounded number of times.
      Moved m = null;
      if (t == null && fam != null) {
        t = lookupTarget(src, fam);
        m = t == null && hops < 64 && shape.isWrappable(src) ? movedNow(src, fam) : null;
      }
      if (t == null && m == null) {
        t = lookupTarget(src, null);
        m = t == null && hops < 64 && shape.isWrappable(src) ? movedNow(src, null) : null;
      }
      if (t == null) {
        if (m == null) {
          break;
        }
        hops++;
        src = m.now;
        continue;
      }
      if (entry && !viaProxy && fam != null && t.fam != fam) {
        StoreTarget outer = deref(lookupMap(fam).get(t.px));
        if (outer != null) {
          t = outer;
        }
      }
      if (t.fam != null) {
        fam = t.fam;
      }
      found = t;
      if (t.ch) {
        run.coarse = true;
      }
      Object backing = snapshotBacking(t);
      if (same(backing, src)) {
        break;
      }
      src = backing;
    }
    if (!shape.isWrappable(src)) {
      return src;
    }
    Object cached = run.seen.get(src);
    if (cached != null) {
      if (run.building.containsKey(src)) {
        run.cycle = true;
      }
      return cached;
    }
    run.building.put(src, Boolean.TRUE);
    try {
      Object result = snapshotRecord(src, run, fam, found);
      if (!shape.handedFor(result, found)) {
        run.coarse = true;
      }
      return result;
    } finally {
      run.building.remove(src);
    }
  }

  private Object snapshotRecord(Object src, SnapshotRun run, StoreFamily fam, StoreTarget found) {
    Map<Object, Object> seen = run.seen;
    Object[] kept = run.keep ? snapshots.get(src) : null;
    Object keptBuilt = kept != null ? held(kept[0]) : null;
    StoreTarget keptFor = kept != null ? (StoreTarget) held(kept[1]) : null;
    if (kept != null && (keptBuilt == null || (keptFor != null && keptFor != found))) {
      // Collected, or kept for another store's record over the same object: an object says which record it came from.
      kept = null;
    }
    if (kept != null && keptFor == null && found != null) {
      // Built before any store had a record for the object, as a snapshot taken before anything read it is: it is
      // nobody's, so it becomes this record's object (handedFor stamps it). A tracked object holds the view of the
      // record it was built for, so that record is never collected while the object lives; an object that is not
      // tracked says nothing about its record.
      kept[1] = new java.lang.ref.WeakReference<>(found);
    }
    if (kept != null) {
      // The record did not change since the last snapshot: it is that snapshot's object if nothing below it did.
      seen.put(src, keptBuilt);
      if (kept.length == 2) {
        // Nothing below it was an object, and its own object is the same: a write gives a record a new one.
        return keptBuilt;
      }
      int i = 2;
      boolean same = true;
      for (Object key : shape.keys(src)) {
        Object cv = shape.get(src, key);
        if (cv == null || !shape.isObject(cv)) {
          continue;
        }
        Object walked = snapshotWalk(cv, run, fam);
        if (i >= kept.length || !same(walked, held(kept[i++]))) {
          same = false;
          break;
        }
      }
      if (same && i == kept.length) {
        return keptBuilt;
      }
      snapshots.remove(src);
      seen.remove(src);
    }
    List<Object> children = run.keep ? new ArrayList<>() : null;
    Object built = buildRecord(src, run, fam, children);
    if (run.keep && built != src) {
      children.add(0, found);
      children.add(0, built);
      Object[] entry = new Object[children.size()];
      for (int i = 0; i < entry.length; i++) {
        entry[i] = new java.lang.ref.WeakReference<>(children.get(i));
      }
      snapshots.put(src, entry);
    }
    return built;
  }

  private static Object held(Object ref) {
    return ((java.lang.ref.WeakReference<?>) ref).get();
  }

  private Object buildRecord(Object src, SnapshotRun run, StoreFamily fam, List<Object> children) {
    Map<Object, Object> seen = run.seen;
    if (isOwned(src)) {
      Object copy = shape.clone(src);
      Object shell = shape.shell(copy);
      seen.put(src, shell);
      for (Object key : shape.keys(src)) {
        Object cv = shape.get(src, key);
        if (cv != null && shape.isObject(cv)) {
          Object walked = snapshotWalk(cv, run, fam);
          if (children != null) {
            children.add(walked);
          }
          if (!same(walked, cv)) {
            shape.set(copy, key, walked);
          }
        }
      }
      // An immutable kind of object is built once its copy is filled.
      Object sealed = shape.seal(copy, shell);
      seen.put(src, sealed);
      return sealed;
    }
    seen.put(src, src);
    Object copy = null;
    Object shell = null;
    for (Object key : shape.keys(src)) {
      Object cv = shape.get(src, key);
      if (cv == null || !shape.isObject(cv)) {
        continue;
      }
      Object walked = snapshotWalk(cv, run, fam);
      if (children != null) {
        children.add(walked);
      }
      if (!same(walked, cv)) {
        if (copy == null) {
          copy = shape.clone(src);
          shell = shape.shell(copy);
          seen.put(src, shell);
        }
        shape.set(copy, key, walked);
      }
    }
    if (copy == null) {
      if (!shape.copiesWhenHanded(src)) {
        return src;
      }
      // An object stamped with its record is the store's, never the one it was given.
      copy = shape.clone(src);
      shell = shape.shell(copy);
    }
    Object sealed = shape.seal(copy, shell);
    seen.put(src, sealed);
    return sealed;
  }
}
