package j2act.internal.store;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * What changed in a store between two of its published snapshots (ADR 0037): worked out once, where the store lives,
 * and applied by every graph that has its copy at the first of the two, as writes to that copy, so only what read the
 * written parts runs there. A list's change is splices, a field's, a map key's or a set element's is its new value,
 * and an element that is the same element (the same object, or one with the same id where its class has one) is
 * descended into. Immutable once made, as the snapshots are; public for the engine, not API.
 */
public final class Changes {

  /** One change at one place, in the order they apply. */
  abstract static class Op {
  }

  /** key now holds value, or no longer exists (a map's key, a set's element) when gone. */
  static final class Put extends Op {
    final Object key;
    final Object value;
    final boolean gone;

    Put(Object key, Object value, boolean gone) {
      this.key = key;
      this.value = value;
      this.gone = gone;
    }
  }

  /** A list: count elements at at go, and items come there, as List.subList(at, at + count) replaced by items. */
  static final class Splice extends Op {
    final int at;
    final int count;
    final Object[] items;

    Splice(int at, int count, Object[] items) {
      this.at = at;
      this.count = count;
      this.items = items;
    }
  }

  /** What changed inside what key holds, which is the same object there, by identity or by id. */
  static final class Into extends Op {
    final Object key;
    final Changes changes;
    /** The snapshots' objects at key before and after, when worked out from them; null from the wire. */
    final Object was;
    final Object now;

    Into(Object key, Changes changes) {
      this(key, changes, null, null);
    }

    Into(Object key, Changes changes, Object was, Object now) {
      this.key = key;
      this.changes = changes;
      this.was = was;
      this.now = now;
    }
  }

  final List<Op> ops;

  private Changes(List<Op> ops) {
    this.ops = ops;
  }

  /** How many places changed, counting what is below an element: for a revision's measure, and tests. */
  public int size() {
    int n = 0;
    for (Op op : ops) {
      n += op instanceof Into ? ((Into) op).changes.size() : 1;
    }
    return n;
  }

  /** Nothing to change. */
  public boolean isEmpty() {
    return ops.isEmpty();
  }

  // ---- working them out, where the store lives

  /** Gives up: the two cannot be told apart by changes, and a copy reconciles with the snapshot instead. */
  private static final class Whole extends RuntimeException {
    Whole() {
      super(null, null, false, false);
    }
  }

  private static final Whole WHOLE = new Whole();

  /**
   * Gives up on the whole value: an object reached again below itself, a cycle, which a snapshot builds anew each time
   * and changes cannot point back up. Unlike a Whole, no place below takes it, for a value written whole at one place
   * of a cycle would no longer be the object the cycle closes on.
   */
  private static final class Cycle extends RuntimeException {
    Cycle() {
      super(null, null, false, false);
    }
  }

  private static final Cycle CYCLE = new Cycle();

  /** One working out: what pairs a list's elements, and the objects of after being descended into. */
  private static final class Walk {
    final Function<Object, Object> key;
    final Map<Object, Boolean> inside = new IdentityHashMap<>();
    /** Objects the store holds as one value (withStoreOpaque): never looked into, replaced whole. */
    final java.util.function.Predicate<Object> opaque;

    /** The roots of before and after; the objects each reaches, and those it reaches more than once, found when first asked. */
    private final Object before;
    private final Object after;
    private Map<Object, Boolean> inBefore;
    private Map<Object, Boolean> twice;
    private Map<Object, Boolean> twiceAfter;
    private Map<Object, Boolean> inAfter;

    Walk(Object before, Object after, Function<Object, Object> key, java.util.function.Predicate<Object> opaque) {
      this.before = before;
      this.after = after;
      this.key = key;
      this.opaque = opaque;
    }

    /**
     * Whether before reaches o by more than one way, as one list under two keys. A copy holds it the same way, as one
     * object, so a change written into it shows at every way there: o is not changed but replaced where it changed.
     */
    boolean reachedTwice(Object o) {
      if (twice == null) {
        twice = new IdentityHashMap<>();
        inBefore = reach(before, twice);
      }
      return twice.containsKey(o);
    }

    /**
     * Whether now goes to a place as an object of its own rather than as what was there changed: an object before held
     * elsewhere, as a list put under a second key, or one after reaches by more than one way. The copy takes it as the
     * object it has for it, or the one copy it makes of it for every place (Run), so the places hold one object there
     * too, as they do in the store; changing what was there into it would make another.
     */
    boolean joins(Object now) {
      reachedTwice(now);
      if (inBefore.containsKey(now)) {
        return true;
      }
      return afterReach().containsKey(now) && twiceAfter.containsKey(now);
    }

    /**
     * Whether was is still in after, at another place: changing the copy's object for it into what is here now would
     * change it there too, so what is here goes as an object of its own.
     */
    boolean stays(Object was) {
      return afterReach().containsKey(was);
    }

    private Map<Object, Boolean> afterReach() {
      if (inAfter == null) {
        twiceAfter = new IdentityHashMap<>();
        inAfter = reach(after, twiceAfter);
      }
      return inAfter;
    }

    /** What root reaches, with what it reaches more than once put into twice. */
    private Map<Object, Boolean> reach(Object root, Map<Object, Boolean> twice) {
      Map<Object, Boolean> seen = new IdentityHashMap<>();
      java.util.ArrayDeque<Object> todo = new java.util.ArrayDeque<>();
      push(todo, root);
      while (!todo.isEmpty()) {
        Object x = todo.pop();
        if (seen.put(x, Boolean.TRUE) != null) {
          twice.put(x, Boolean.TRUE);
          continue;
        }
        children(x, todo);
      }
      return seen;
    }

    private void children(Object o, java.util.ArrayDeque<Object> todo) {
      if (o instanceof Map) {
        for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
          push(todo, e.getKey());
          push(todo, e.getValue());
        }
      } else if (o instanceof java.util.Collection) {
        for (Object e : (java.util.Collection<?>) o) {
          push(todo, e);
        }
      } else {
        Kinds.Layout l = layout(o);
        if (l != null) {
          for (int i = 0; i < l.fields.length; i++) {
            push(todo, field(l, o, i));
          }
        }
      }
    }

    /** What is not looked into: a plain value, or an object the store holds as one value. */
    boolean leaf(Object o) {
      return value(o) || !(o instanceof Copy) && opaque.test(o);
    }

    /**
     * value goes whole: a copy gets it as it is, so it must not reach an object of after the walk is inside, which the
     * copy has its own of. A cycle through it would close on after's object, not the copy's.
     */
    Object whole(Object value) {
      if (leaf(value)) {
        return value;
      }
      Map<Object, Boolean> seen = new IdentityHashMap<>();
      java.util.ArrayDeque<Object> todo = new java.util.ArrayDeque<>();
      todo.push(value);
      while (!todo.isEmpty()) {
        Object o = todo.pop();
        if (leaf(o) || seen.put(o, Boolean.TRUE) != null) {
          continue;
        }
        if (inside.containsKey(o)) {
          throw CYCLE;
        }
        children(o, todo);
      }
      return value;
    }

    private void push(java.util.ArrayDeque<Object> todo, Object o) {
      if (!leaf(o)) {
        todo.push(o);
      }
    }
  }

  /**
   * The changes that make before into after, or null when only the whole will do: another kind of object at the root,
   * or a cycle in after.
   * key pairs a list's elements that are not the same object, as the copy's reconcile pairs them; null pairs nothing.
   */
  public static Changes between(Object before, Object after, Function<Object, Object> key) {
    return between(before, after, key, o -> false);
  }

  /**
   * The same, for a store that holds the objects opaque says as one value (withStoreOpaque): one of them that is
   * another object goes whole, as the store's copy never has anything below it.
   */
  public static Changes between(Object before, Object after, Function<Object, Object> key,
      java.util.function.Predicate<Object> opaque) {
    if (before == after) {
      return new Changes(new ArrayList<>(0));
    }
    try {
      List<Op> ops = new ArrayList<>();
      Walk w = new Walk(before, after, key, opaque);
      w.inside.put(after, Boolean.TRUE);
      diff(before, after, w, ops);
      return new Changes(ops);
    } catch (Whole | Cycle e) {
      return null;
    }
  }

  private static boolean value(Object o) {
    return o == null || !(o instanceof Copy) && Kinds.of(o) == Kinds.Kind.VALUE;
  }

  private static void diff(Object before, Object after, Walk w, List<Op> ops) {
    if (w.leaf(before) || w.leaf(after)) {
      throw WHOLE;
    }
    if (before instanceof List && after instanceof List) {
      diffList((List<?>) before, (List<?>) after, w, ops);
    } else if (before instanceof Map && after instanceof Map) {
      sameKind(before, after);
      try {
        diffMap((Map<?, ?>) before, (Map<?, ?>) after, w, ops);
      } catch (ClassCastException | NullPointerException e) {
        // A key one of them cannot hold, as a sorted map asked of a null key.
        throw WHOLE;
      }
    } else if (before instanceof Set && after instanceof Set) {
      sameKind(before, after);
      try {
        diffSet((Set<?>) before, (Set<?>) after, w, ops);
      } catch (ClassCastException | NullPointerException e) {
        throw WHOLE;
      }
    } else if (sameClass(before, after)) {
      diffFields(before, after, w, ops);
    } else {
      throw WHOLE;
    }
  }

  /**
   * A map or set that is another kind of map or set, or sorted another way, goes whole: a copy changed by puts keeps
   * the kind and the order it has, and asking one of them of the other's keys can fail.
   */
  private static void sameKind(Object before, Object after) {
    if (before.getClass() != after.getClass()) {
      throw WHOLE;
    }
    java.util.Comparator<?> was = before instanceof java.util.SortedMap ? ((java.util.SortedMap<?, ?>) before).comparator()
      : before instanceof java.util.SortedSet ? ((java.util.SortedSet<?>) before).comparator() : null;
    java.util.Comparator<?> now = after instanceof java.util.SortedMap ? ((java.util.SortedMap<?, ?>) after).comparator()
      : after instanceof java.util.SortedSet ? ((java.util.SortedSet<?>) after).comparator() : null;
    if (!Objects.equals(was, now)) {
      throw WHOLE;
    }
  }

  private static boolean sameClass(Object a, Object b) {
    Kinds.Layout la = layout(a);
    Kinds.Layout lb = layout(b);
    return la != null && la == lb;
  }

  private static Kinds.Layout layout(Object raw) {
    if (raw instanceof Copy) {
      return ((Copy) raw).layout;
    }
    if (raw == null || raw instanceof List || raw instanceof Map || raw instanceof Set) {
      return null;
    }
    Kinds.Kind kind = Kinds.of(raw);
    return kind == Kinds.Kind.BEAN || kind == Kinds.Kind.RECORD ? Kinds.layout(raw.getClass()) : null;
  }

  private static Object field(Kinds.Layout l, Object raw, int i) {
    return raw instanceof Copy ? ((Copy) raw).values[i] : Kinds.read(l.fields[i], raw);
  }

  /** What is at a place now: written as it is, or descended into when it is still the same kind of object there. */
  private static void place(Object at, Object was, Object now, Walk w, List<Op> ops) {
    if (was == now || value(was) && value(now) && Objects.equals(was, now) && (was == null) == (now == null)
        && (was == null || was.getClass() == now.getClass())) {
      return;
    }
    if (!w.leaf(was) && !w.leaf(now) && kindOf(was) == kindOf(now) && (layout(was) == layout(now))
        && !w.reachedTwice(was) && !w.joins(now) && !w.stays(was)) {
      if (w.inside.put(now, Boolean.TRUE) != null) {
        throw CYCLE;
      }
      List<Op> below = new ArrayList<>();
      try {
        diff(was, now, w, below);
        // Also with nothing below changed: the copy's object for was stands for now from here on (Run.changedInto).
        ops.add(new Into(at, new Changes(below), was, now));
        return;
      } catch (Whole e) {
        // Written whole, below.
      } finally {
        w.inside.remove(now);
      }
    }
    ops.add(new Put(at, w.whole(now), false));
  }

  private static int kindOf(Object o) {
    return o instanceof List ? 1 : o instanceof Map ? 2 : o instanceof Set ? 3 : 4;
  }

  private static void diffFields(Object before, Object after, Walk w, List<Op> ops) {
    Kinds.Layout l = layout(before);
    for (int i = 0; i < l.fields.length; i++) {
      place(l.names[i], field(l, before, i), field(l, after, i), w, ops);
    }
  }

  private static void diffMap(Map<?, ?> before, Map<?, ?> after, Walk w, List<Op> ops) {
    keptAsTheyWere(before.keySet(), after.keySet());
    for (Map.Entry<?, ?> e : before.entrySet()) {
      if (!after.containsKey(e.getKey())) {
        ops.add(new Put(e.getKey(), null, true));
      }
    }
    for (Map.Entry<?, ?> e : after.entrySet()) {
      if (!before.containsKey(e.getKey())) {
        ops.add(new Put(w.whole(e.getKey()), w.whole(e.getValue()), false));
      } else {
        place(e.getKey(), before.get(e.getKey()), e.getValue(), w, ops);
      }
    }
    // A map keeps its keys in its order, which a copy keeps too: an order the puts cannot give is the whole map's.
    if (!sameOrder(before, after) || ordered(after) && !keptInOrder(before.keySet(), after.keySet())) {
      throw WHOLE;
    }
  }

  /**
   * A map or set with an order of its own, the order its keys came in or a sorted one, which a copy that removes what
   * went and adds what came at the end has only when the new keys come last: a copy over the wire holds what JSON
   * gave it, an insertion-ordered map or set, whatever the store holds.
   */
  private static boolean ordered(Object c) {
    return c instanceof java.util.LinkedHashMap || c instanceof java.util.LinkedHashSet
      || c instanceof java.util.SortedMap || c instanceof java.util.SortedSet;
  }

  /**
   * Whether a copy that removes what went and adds what came, at the end, as a put does, has after's order: what
   * stayed in before's order, then what came in after's. A key that came before one that stayed, or a reordering,
   * says no: the whole value goes then.
   */
  private static boolean keptInOrder(java.util.Collection<?> before, java.util.Collection<?> after) {
    java.util.Iterator<?> want = after.iterator();
    for (Object k : before) {
      if (after.contains(k) && (!want.hasNext() || !Objects.equals(want.next(), k))) {
        return false;
      }
    }
    for (Object k : after) {
      if (!before.contains(k) && (!want.hasNext() || !Objects.equals(want.next(), k))) {
        return false;
      }
    }
    return !want.hasNext();
  }

  private static boolean sameOrder(Map<?, ?> before, Map<?, ?> after) {
    java.util.Iterator<?> a = before.keySet().iterator();
    for (Object k : after.keySet()) {
      if (!before.containsKey(k)) {
        continue;
      }
      Object next = null;
      while (a.hasNext()) {
        next = a.next();
        if (after.containsKey(next)) {
          break;
        }
        next = null;
      }
      if (!Objects.equals(next, k)) {
        return false;
      }
    }
    return true;
  }

  private static void diffSet(Set<?> before, Set<?> after, Walk w, List<Op> ops) {
    keptAsTheyWere(before, after);
    for (Object e : before) {
      if (!after.contains(e)) {
        ops.add(new Put(e, null, true));
      }
    }
    for (Object e : after) {
      if (!before.contains(e)) {
        ops.add(new Put(w.whole(e), Boolean.TRUE, false));
      }
    }
    // An ordered set's order, the order its members came in or a sorted one, that the puts cannot give is the whole set's.
    if (ordered(after) && !keptInOrder(before, after)) {
      throw WHOLE;
    }
  }

  /**
   * Throws when a member of after, a set's or a map's key, equals one before holds but is another object, as one whose
   * equals compares an id: membership says nothing of its other fields, and a copy keeps the one it had.
   */
  private static void keptAsTheyWere(Set<?> before, Set<?> after) {
    Map<Object, Object> had = null;
    for (Object e : before) {
      if (!value(e)) {
        if (had == null) {
          had = new java.util.HashMap<>();
        }
        had.put(e, e);
      }
    }
    if (had == null) {
      return;
    }
    for (Object e : after) {
      if (!value(e)) {
        Object was = had.get(e);
        if (was != null && was != e) {
          throw WHOLE;
        }
      }
    }
  }


  /**
   * A list: the elements that stayed, by identity or by id, in the order they stayed, and splices for what went and
   * came around them. An element that moved out of that order goes and comes again.
   */
  private static void diffList(List<?> before, List<?> after, Walk w, List<Op> ops) {
    Function<Object, Object> key = w.key;
    int n = before.size();
    int m = after.size();
    int start = 0;
    while (start < n && start < m && before.get(start) == after.get(start)) {
      start++;
    }
    int endB = n;
    int endA = m;
    while (endB > start && endA > start && before.get(endB - 1) == after.get(endA - 1)) {
      endB--;
      endA--;
    }
    if (start == endB && start == endA) {
      return;
    }
    // The window between: which of after's elements are one of before's, and which.
    int wb = endB - start;
    int wa = endA - start;
    Map<Object, Integer> byObject = new IdentityHashMap<>(wb * 2);
    Map<Object, Integer> byId = null;
    for (int i = start; i < endB; i++) {
      Object e = before.get(i);
      if (e != null && !value(e)) {
        byObject.putIfAbsent(e, i);
      }
    }
    int[] from = new int[wa];
    for (int j = 0; j < wa; j++) {
      Object e = after.get(start + j);
      Integer i = e == null || value(e) ? null : byObject.remove(e);
      if (i == null && key != null && e != null && !value(e)) {
        Object id = idOf(key, e);
        if (id != null) {
          if (byId == null) {
            byId = new java.util.HashMap<>();
            for (int k = start; k < endB; k++) {
              Object b = before.get(k);
              Object bid = b == null || value(b) ? null : idOf(key, b);
              if (bid != null) {
                byId.putIfAbsent(bid, k);
              }
            }
          }
          i = byId.remove(id);
        }
      }
      from[j] = i == null ? -1 : i;
    }
    // Each before index is taken once: by its object first, by its id otherwise.
    boolean[] taken = new boolean[wb];
    for (int j = 0; j < wa; j++) {
      if (from[j] >= 0) {
        if (taken[from[j] - start]) {
          from[j] = -1;
        } else {
          taken[from[j] - start] = true;
        }
      }
    }
    // What stays where it is: a longest run of them, rising in before's order.
    boolean[] stays = rising(from, wa);
    // Built as before's window becomes after's: walk after's window, with a cursor in before's.
    int at = start;
    int cursor = start;
    List<Object> inserting = new ArrayList<>();
    for (int j = 0; j < wa; j++) {
      if (from[j] >= 0 && stays[j]) {
        int to = from[j];
        // before's elements up to it that do not stay here go.
        int gone = to - cursor;
        if (gone > 0 || !inserting.isEmpty()) {
          ops.add(new Splice(at, gone, inserting.toArray()));
          at += inserting.size();
          inserting.clear();
        }
        Object was = before.get(to);
        Object now = after.get(start + j);
        if (was != now) {
          // The same element by its id, as another object: written into its slot whole, which tells what reads the
          // slot or the list's order, as a keyed list does, and makes its row from the element as it is now.
          ops.add(new Put(at, w.whole(now), false));
        }
        at++;
        cursor = to + 1;
      } else {
        inserting.add(w.whole(after.get(start + j)));
      }
    }
    int gone = endB - cursor;
    if (gone > 0 || !inserting.isEmpty()) {
      ops.add(new Splice(at, gone, inserting.toArray()));
    }
  }

  private static Object idOf(Function<Object, Object> key, Object row) {
    try {
      return key.apply(row);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Which of from's positions (-1 for none) are a longest increasing run, in from's order. */
  private static boolean[] rising(int[] from, int n) {
    int[] tails = new int[n];
    int[] prev = new int[n];
    int length = 0;
    for (int i = 0; i < n; i++) {
      if (from[i] < 0) {
        continue;
      }
      int lo = 0;
      int hi = length;
      while (lo < hi) {
        int mid = (lo + hi) >>> 1;
        if (from[tails[mid]] < from[i]) {
          lo = mid + 1;
        } else {
          hi = mid;
        }
      }
      prev[i] = lo > 0 ? tails[lo - 1] : -1;
      tails[lo] = i;
      if (lo == length) {
        length++;
      }
    }
    boolean[] stays = new boolean[n];
    for (int i = length > 0 ? tails[length - 1] : -1; i >= 0; i = prev[i]) {
      stays[i] = true;
    }
    return stays;
  }

  /** Whether a and b hold the same, all the way down: for checking a copy against a snapshot in tests. */
  public static boolean same(Object a, Object b) {
    if (a == b) {
      return true;
    }
    if (value(a) || value(b)) {
      return Objects.equals(a, b);
    }
    if (a instanceof List && b instanceof List) {
      List<?> la = (List<?>) a;
      List<?> lb = (List<?>) b;
      if (la.size() != lb.size()) {
        return false;
      }
      for (int i = 0; i < la.size(); i++) {
        if (!same(la.get(i), lb.get(i))) {
          return false;
        }
      }
      return true;
    }
    if (a instanceof Map && b instanceof Map) {
      Map<?, ?> ma = (Map<?, ?>) a;
      Map<?, ?> mb = (Map<?, ?>) b;
      if (ma.size() != mb.size()) {
        return false;
      }
      for (Map.Entry<?, ?> e : ma.entrySet()) {
        if (!mb.containsKey(e.getKey()) || !same(e.getValue(), mb.get(e.getKey()))) {
          return false;
        }
      }
      return true;
    }
    if (a instanceof Set && b instanceof Set) {
      return a.equals(b);
    }
    Kinds.Layout l = layout(a);
    if (l == null || l != layout(b)) {
      return false;
    }
    for (int i = 0; i < l.fields.length; i++) {
      if (!same(field(l, a, i), field(l, b, i))) {
        return false;
      }
    }
    return true;
  }

  // ---- across servers (ADR 0037): as JSON, and applied to the snapshot a server has

  /**
   * These changes as plain JSON values, each key and each value written by write: [p, key, value] for a put, [d, key]
   * for a key that went, [s, at, count, [values]] for a splice and [i, key, [ops]] for what changed below a key.
   */
  public List<Object> wire(Function<Object, String> write) {
    List<Object> out = new ArrayList<>(ops.size());
    for (Op op : ops) {
      if (op instanceof Put) {
        Put p = (Put) op;
        out.add(p.gone ? java.util.Arrays.asList("d", write.apply(p.key))
          : java.util.Arrays.asList("p", write.apply(p.key), write.apply(p.value)));
      } else if (op instanceof Splice) {
        Splice sp = (Splice) op;
        List<Object> items = new ArrayList<>(sp.items.length);
        for (Object item : sp.items) {
          items.add(write.apply(item));
        }
        out.add(java.util.Arrays.asList("s", sp.at, sp.count, items));
      } else {
        Into into = (Into) op;
        out.add(java.util.Arrays.asList("i", write.apply(into.key), into.changes.wire(write)));
      }
    }
    return out;
  }

  /**
   * Changes read back from wire(...), each key and value read as the type its place has in type, the store's value's
   * declared type: a list's element, a map's key and value, a set's element, a field's.
   */
  @SuppressWarnings("unchecked")
  public static Changes unwire(List<Object> wire, java.lang.reflect.Type type,
      java.util.function.BiFunction<String, java.lang.reflect.Type, Object> read) {
    List<Op> ops = new ArrayList<>(wire.size());
    for (Object o : wire) {
      List<Object> op = (List<Object>) o;
      String kind = (String) op.get(0);
      if (kind.equals("s")) {
        List<Object> items = (List<Object>) op.get(3);
        Object[] values = new Object[items.size()];
        java.lang.reflect.Type element = elementType(type);
        for (int i = 0; i < values.length; i++) {
          values[i] = read.apply((String) items.get(i), element);
        }
        ops.add(new Splice(((Number) op.get(1)).intValue(), ((Number) op.get(2)).intValue(), values));
        continue;
      }
      Object key = read.apply((String) op.get(1), keyType(type));
      if (kind.equals("p")) {
        ops.add(new Put(key, read.apply((String) op.get(2), valueType(type, key)), false));
      } else if (kind.equals("d")) {
        ops.add(new Put(key, null, true));
      } else {
        ops.add(new Into(key, unwire((List<Object>) op.get(2), valueType(type, key), read)));
      }
    }
    return new Changes(ops);
  }

  private static Class<?> raw(java.lang.reflect.Type type) {
    if (type instanceof Class) {
      return (Class<?>) type;
    }
    if (type instanceof java.lang.reflect.ParameterizedType) {
      return raw(((java.lang.reflect.ParameterizedType) type).getRawType());
    }
    return Object.class;
  }

  private static java.lang.reflect.Type argument(java.lang.reflect.Type type, int i) {
    return type instanceof java.lang.reflect.ParameterizedType
      ? ((java.lang.reflect.ParameterizedType) type).getActualTypeArguments()[i] : Object.class;
  }

  private static java.lang.reflect.Type elementType(java.lang.reflect.Type type) {
    return java.util.Collection.class.isAssignableFrom(raw(type)) ? argument(type, 0) : Object.class;
  }

  /** What a key of a place of this type is: a list's index, a map's key, a set's element, or a field's name. */
  private static java.lang.reflect.Type keyType(java.lang.reflect.Type type) {
    Class<?> c = raw(type);
    if (List.class.isAssignableFrom(c)) {
      return Integer.class;
    }
    if (Map.class.isAssignableFrom(c)) {
      return argument(type, 0);
    }
    if (Set.class.isAssignableFrom(c)) {
      return argument(type, 0);
    }
    return String.class;
  }

  /** What a key holds in a place of this type: a list's element, a map's value, a set's true, or a field's type. */
  private static java.lang.reflect.Type valueType(java.lang.reflect.Type type, Object key) {
    Class<?> c = raw(type);
    if (List.class.isAssignableFrom(c)) {
      return argument(type, 0);
    }
    if (Map.class.isAssignableFrom(c)) {
      return argument(type, 1);
    }
    if (Set.class.isAssignableFrom(c)) {
      return Boolean.class;
    }
    Kinds.Layout l = c == Object.class ? null : Kinds.layout(c);
    Integer i = l == null || !(key instanceof String) ? null : l.index.get(key);
    return i == null ? Object.class : l.fields[i].getGenericType();
  }

  /**
   * The snapshot these changes make of before, as the store they came from has it: what they touch is copied, every
   * other part is before's own object, as a store's snapshot keeps an unchanged part. before is never changed.
   */
  @SuppressWarnings("unchecked")
  public Object onto(Object before) {
    if (before instanceof List) {
      List<Object> list = new ArrayList<>((List<Object>) before);
      for (Op op : ops) {
        if (op instanceof Splice) {
          Splice sp = (Splice) op;
          list.subList(sp.at, sp.at + sp.count).clear();
          list.addAll(sp.at, java.util.Arrays.asList(sp.items));
        } else if (op instanceof Put) {
          Put p = (Put) op;
          list.set((Integer) p.key, p.value);
        } else {
          Into into = (Into) op;
          int at = (Integer) into.key;
          list.set(at, into.changes.onto(list.get(at)));
        }
      }
      return list;
    }
    if (before instanceof Map) {
      Map<Object, Object> map = before instanceof java.util.SortedMap
        ? new java.util.TreeMap<>(((java.util.SortedMap<Object, Object>) before).comparator())
        : new java.util.LinkedHashMap<>();
      map.putAll((Map<Object, Object>) before);
      for (Op op : ops) {
        if (op instanceof Put) {
          Put p = (Put) op;
          if (p.gone) {
            map.remove(p.key);
          } else {
            map.put(p.key, p.value);
          }
        } else if (op instanceof Into) {
          Into into = (Into) op;
          map.put(into.key, into.changes.onto(map.get(into.key)));
        }
      }
      return map;
    }
    if (before instanceof Set) {
      Set<Object> set = before instanceof java.util.SortedSet
        ? new java.util.TreeSet<>(((java.util.SortedSet<Object>) before).comparator())
        : new java.util.LinkedHashSet<>();
      set.addAll((Set<Object>) before);
      for (Op op : ops) {
        Put p = (Put) op;
        if (p.gone) {
          set.remove(p.key);
        } else {
          set.add(p.key);
        }
      }
      return set;
    }
    Kinds.Layout l = layout(before);
    if (l == null) {
      throw new IllegalStateException("changes of something that holds nothing: " + before);
    }
    Object[] values = new Object[l.fields.length];
    for (int i = 0; i < values.length; i++) {
      values[i] = field(l, before, i);
    }
    for (Op op : ops) {
      Integer i = l.index.get(op instanceof Put ? ((Put) op).key : ((Into) op).key);
      if (i == null) {
        continue;
      }
      values[i] = op instanceof Put ? ((Put) op).value : ((Into) op).changes.onto(values[i]);
    }
    return l.build(values);
  }

  // ---- applying them, to a graph's copy

  /**
   * One derive's writes of a copy, for the lists it changes: each list's splices and changed places, from the backing
   * it had to the one they staged, recorded with the list when the run closes (ListLog), so a keyed list over it moves
   * its rows by them instead of reading its elements.
   */
  public static final class Run {
    private final JavaShape shape;
    private final Map<j2act.internal.signals.StoreTarget, ListLog.Entry> lists = new IdentityHashMap<>();
    /** Each snapshot object to the copy's object for it (JavaShape.detach). */
    private final Map<Object, Object> copies;

    public Run(JavaShape shape) {
      this(shape, new IdentityHashMap<>());
    }

    /** With the copies a copy made of the snapshots before, kept from run to run: see applyTo. */
    public Run(JavaShape shape, Map<Object, Object> copies) {
      this(shape, copies, false);
    }

    /** With shallow, for a shallow store's copy: what goes into a slot goes as it is, by reference, as the store has it. */
    public Run(JavaShape shape, Map<Object, Object> copies, boolean shallow) {
      this.shape = shape;
      this.copies = copies;
      this.shallow = shallow;
    }

    private final boolean shallow;

    /** The copy's own object for a snapshot's: the one it made before for that very object, else a new copy. */
    Object copy(Object value) {
      return shallow ? value : shape.detach(value, false, copies);
    }

    /**
     * What the copy's object for was was changed into stands for now: put at another place later, now is that object,
     * which the copy's store reads as it is now (ADR 0035, one object at two places).
     */
    void changedInto(Object was, Object now) {
      Object had = was != null && now != null ? copies.get(was) : null;
      if (had != null && !copies.containsKey(now)) {
        copies.put(now, had);
      }
    }

    /** A list about to be written: its entry, or null when another write is staged on it, which says nothing. */
    ListLog.Entry list(j2act.internal.signals.StoreTarget target) {
      if (lists.containsKey(target)) {
        return lists.get(target);
      }
      Object from = shape.rt.storeTargetCommitted(target);
      ListLog.Entry entry = from == null || !(from instanceof List) ? null : new ListLog.Entry(from);
      lists.put(target, entry);
      if (entry != null) {
        // Written itself, so what reads its membership runs again and reads this entry, also for a change below it.
        shape.rt.storeSplice(target, 0, 0, new Object[0]);
      }
      return entry;
    }

    /** The writes are done: each list's entry goes to its log, to the backing they staged. */
    public void close() {
      for (Map.Entry<j2act.internal.signals.StoreTarget, ListLog.Entry> e : lists.entrySet()) {
        ListLog.Entry entry = e.getValue();
        Object to = shape.rt.storeTargetStaged(e.getKey());
        if (entry != null && to != null) {
          entry.to = to;
          shape.listLog(e.getKey()).add(entry);
        }
      }
    }
  }

  /**
   * Writes these changes into the draft view of a copy, as its derive does: each place written once. What goes in
   * whole, a value put or an element spliced in, goes in as a copy that shares nothing with the snapshot, so the copy
   * holds an object at two places only where the store does: a copy changed by places would otherwise change both.
   * And where the store does, the copy does too: a snapshot keeps the object of what nobody wrote, so one object is
   * one copy, in one run and, with the copies the run is given, in every run since the copy began (StoreMirror),
   * as a copy that took the whole snapshot at once has it.
   */
  public void applyTo(JavaShape shape, Object draft, Run run) {
    j2act.internal.signals.StoreTarget root = shape.targetOf(draft);
    apply(shape, root, run);
    boolean atRoot = false;
    for (Op op : ops) {
      atRoot |= !(op instanceof Into);
    }
    if (!atRoot && !ops.isEmpty()) {
      // Written at the root too, with what it holds, so the root's backing after this is this run's own: a copy tells
      // which revision it has by that object (StoreMirror).
      if (shape.rt.storeStagedBacking(draft) == null) {
        if (draft instanceof ListView) {
          run.list(root);
        } else {
          List<Object> keys = shape.rt.untrack(() -> shape.rt.storeKeys(root));
          if (!keys.isEmpty()) {
            Object key = keys.get(0);
            shape.rt.storeSet(root, key, shape.rt.untrack(() -> shape.rt.storeGet(root, key)));
          }
        }
      }
    }
  }

  private void apply(JavaShape shape, j2act.internal.signals.StoreTarget target, Run run) {
    for (Op op : ops) {
      if (op instanceof Splice) {
        Splice s = (Splice) op;
        ListLog.Entry entry = run.list(target);
        if (entry != null) {
          entry.splice(s.at, s.count, s.items.length);
        }
        Object[] items = new Object[s.items.length];
        for (int i = 0; i < items.length; i++) {
          items[i] = run != null ? run.copy(s.items[i]) : shape.detach(s.items[i], false);
        }
        shape.rt.storeSplice(target, s.at, s.count, items);
      } else if (op instanceof Put) {
        Put p = (Put) op;
        if (p.key instanceof Integer && run != null) {
          ListLog.Entry entry = run.list(target);
          if (entry != null) {
            entry.changed((Integer) p.key);
          }
        }
        if (p.gone) {
          shape.rt.storeDelete(target, p.key);
        } else {
          // A copy of its own: the snapshot's object may be one the copy holds elsewhere still, as a list moved from
          // one key to another, and a store's one object is one node, which a change below one place would change at
          // both (fresh). A map's key or a set's member goes as it is, matched by equals.
          shape.rt.storeSet(target, p.key, run != null ? run.copy(p.value) : shape.detach(p.value, false));
        }
      } else {
        Into into = (Into) op;
        Object child = shape.rt.storeGet(target, into.key);
        j2act.internal.signals.StoreTarget below = child instanceof StoreView ? ((StoreView) child).target() : null;
        if (below == null) {
          throw new IllegalStateException("a change below " + into.key + " found no object there");
        }
        if (into.key instanceof Integer) {
          ListLog.Entry entry = run.list(target);
          if (entry != null) {
            entry.changed((Integer) into.key);
          }
        }
        into.changes.apply(shape, below, run);
        if (run != null) {
          run.changedInto(into.was, into.now);
        }
      }
    }
  }
}
