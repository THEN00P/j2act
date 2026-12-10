package j2act.internal.store;

import j2act.internal.signals.Runtime;
import j2act.internal.signals.StoreShape;
import j2act.internal.signals.StoreTarget;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The store's seam over Java objects (ADR 0035). A list is Solid's array, with Integer indices; a map and a
 * bean are its plain objects, keyed by the map's keys and by field names. What a store hands out for a list
 * or a map is a view that is a List or a Map itself, and for a bean a real instance of its class: a copy
 * built for the reader, or inside update(...) a draft whose changes are found when the lambda returns.
 */
public final class JavaShape implements StoreShape {
  final Runtime rt;
  /** The open draft, while update(...) runs. */
  Draft draft;
  /** Where a read or a write of a store runs. A runtime has one lane, and whoever owns it says how to get there. */
  private Gate gate = new Gate() {
    @Override public <T> T call(StoreTarget target, Supplier<T> op) {
      return op.get();
    }
  };

  /** Runs what touches a store where the store's runtime runs. */
  public interface Gate {
    <T> T call(StoreTarget target, Supplier<T> op);
  }

  public void gate(Gate gate) {
    this.gate = gate;
  }

  <T> T at(StoreTarget target, Supplier<T> op) {
    return gate.call(target, op);
  }

  public JavaShape(Runtime rt) {
    this.rt = rt;
  }

  // ---- the seam

  @Override public boolean isWrappable(Object value) {
    if (value instanceof StoreView || value instanceof Copy) {
      return true;
    }
    Kinds.Kind kind = Kinds.of(value);
    return (kind == Kinds.Kind.LIST || kind == Kinds.Kind.MAP || kind == Kinds.Kind.SET || kind == Kinds.Kind.BEAN
      || kind == Kinds.Kind.RECORD)
      && !opaque.test(value)
      && Unloaded.isLoaded(value);
  }

  /** What a host knows a store must not look into, beyond what a class says of itself. */
  private java.util.function.Predicate<Object> opaque = value -> false;

  /** Whether a store holds value as one value, as a test added here says. */
  public boolean opaque(Object value) {
    return value != null && opaque.test(value);
  }

  /** Adds a test for objects a store treats as one value: never copied, never read into. */
  public void opaque(java.util.function.Predicate<Object> test) {
    java.util.function.Predicate<Object> before = opaque;
    opaque = value -> before.test(value) || test.test(value);
  }

  @Override public boolean isObject(Object value) {
    return value != null && (value instanceof Copy || Kinds.of(value) != Kinds.Kind.VALUE);
  }

  /** A bean's or a record's layout, for the object itself or for the store's copy of one; null for anything else. */
  private static Kinds.Layout layout(Object raw) {
    if (raw instanceof Copy) {
      return ((Copy) raw).layout;
    }
    return raw == null || raw instanceof List || raw instanceof Map || raw instanceof Set ? null
      : Kinds.layout(raw.getClass());
  }

  private static Object fieldValue(Kinds.Layout l, Object raw, Object key) {
    Integer i = key instanceof String ? l.index.get(key) : null;
    if (i == null) {
      return null;
    }
    return raw instanceof Copy ? ((Copy) raw).values[i] : Kinds.read(l.fields[i], raw);
  }

  /** The class a raw stands for: the store's copy of an object stands for its class. */
  private static Class<?> classOf(Object raw) {
    return raw instanceof Copy ? ((Copy) raw).layout.type : raw.getClass();
  }

  /** A bean's instance exists before its fields are filled, so a bean below it that points back finds it. */
  @Override public Object shell(Object copy) {
    Object shell = copy instanceof Copy ? ((Copy) copy).layout.shell() : null;
    return shell != null ? shell : copy;
  }

  @Override public Object seal(Object copy, Object shell) {
    if (!(copy instanceof Copy)) {
      return copy;
    }
    Kinds.Layout l = ((Copy) copy).layout;
    Object[] values = ((Copy) copy).values.clone();
    return shell != copy ? l.fill(shell, values) : l.build(values);
  }

  /** A reader compares rows by identity, so a record that did not change is the object it was. */
  @Override public boolean keepsSnapshots() {
    return true;
  }

  /**
   * A tracked object is stamped with its record, so it is never the object the store was given. And the store's own
   * copy of an object is always built into one: its record may be gone, as a record nobody reads is let go while
   * its copy stays in its parent, so the copy is the only sign of whose it is.
   */
  /**
   * Whether a class tracks its reads itself: it implements Tracked, not only through a superclass. A subclass of a
   * tracked class has fields whose reads the enhancer did not rewrite (ADR 0036), so it is read whole.
   */
  static boolean tracks(Class<?> type) {
    return type != null && TRACKS.get(type);
  }

  private static final ClassValue<Boolean> TRACKS = new ClassValue<Boolean>() {
    @Override protected Boolean computeValue(Class<?> type) {
      return java.util.Arrays.asList(type.getInterfaces()).contains(Tracked.class);
    }
  };

  @Override public boolean copiesWhenHanded(Object raw) {
    return raw instanceof Copy || tracks(classOf(raw));
  }

  @Override public boolean handedFor(Object built, StoreTarget target) {
    if (built == null || !tracks(built.getClass())) {
      return true;
    }
    Object view = target != null ? target.view() : null;
    ((Tracked) built).j2act$record(view instanceof BeanView ? view : null);
    return view instanceof BeanView;
  }

  /**
   * Real objects that share nothing with raw, for a derive to work while its seed shows: a list, a map and a set as
   * plain ones, a bean or a record built anew, and what they hold the same way unless shallow.
   */
  @Override public Object detach(Object raw, boolean shallow) {
    return detach(raw, shallow, new java.util.IdentityHashMap<>());
  }

  /**
   * With what done maps each object detached before to, which it reuses and adds to: an object met again, in this
   * value or one detached earlier with the same map, is the one copy, so what is one object in raw stays one.
   */
  @SuppressWarnings("unchecked")
  public Object detach(Object raw, boolean shallow, Map<Object, Object> done) {
    if (raw instanceof StoreView) {
      raw = rt.snapshot(raw);
    }
    if (raw == null || !isWrappable(raw)) {
      return raw;
    }
    Object known = done.get(raw);
    if (known != null) {
      return known;
    }
    if (raw instanceof List) {
      List<Object> copy = new ArrayList<>();
      done.put(raw, copy);
      for (Object e : (List<?>) raw) {
        copy.add(shallow ? e : detach(e, false, done));
      }
      return copy;
    }
    if (raw instanceof Map) {
      Map<Object, Object> copy = raw instanceof SortedMap ? new TreeMap<>(((SortedMap<Object, ?>) raw).comparator())
        : new LinkedHashMap<>();
      done.put(raw, copy);
      for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
        copy.put(e.getKey(), shallow ? e.getValue() : detach(e.getValue(), false, done));
      }
      return copy;
    }
    if (raw instanceof Set) {
      Set<Object> copy = copySet((Set<?>) raw);
      done.put(raw, copy);
      return copy;
    }
    Kinds.Layout l = layout(raw);
    Object[] values = raw instanceof Copy ? ((Copy) raw).values.clone() : l.values(raw);
    Object shell = l.shell();
    if (shell != null) {
      done.put(raw, shell);
    }
    if (!shallow) {
      for (int i = 0; i < values.length; i++) {
        values[i] = detach(values[i], false, done);
      }
    }
    return shell != null ? l.fill(shell, values) : l.build(values);
  }

  @Override public boolean isArray(Object raw) {
    return raw instanceof List;
  }

  @Override public boolean same(Object a, Object b) {
    return a == b || (a != null && Kinds.of(a) == Kinds.Kind.VALUE && a.equals(b));
  }

  @Override public boolean sameKind(Object a, Object b) {
    return classOf(a) == classOf(b) || (a instanceof List && b instanceof List) || (a instanceof Map && b instanceof Map)
      || (a instanceof Set && b instanceof Set);
  }

  @Override public Object undefined() {
    return null;
  }

  @Override public boolean has(Object raw, Object key) {
    if (raw instanceof List) {
      return key == LENGTH || (key instanceof Integer && (Integer) key >= 0 && (Integer) key < ((List<?>) raw).size());
    }
    if (raw instanceof Map) {
      return ((Map<?, ?>) raw).containsKey(key);
    }
    if (raw instanceof Set) {
      return ((Set<?>) raw).contains(key);
    }
    Kinds.Layout l = layout(raw);
    return l != null && key instanceof String && l.index.containsKey(key);
  }

  @Override public Object get(Object raw, Object key) {
    if (raw instanceof List) {
      List<?> list = (List<?>) raw;
      if (key == LENGTH) {
        return list.size();
      }
      return key instanceof Integer && (Integer) key >= 0 && (Integer) key < list.size() ? list.get((Integer) key) : null;
    }
    if (raw instanceof Map) {
      return ((Map<?, ?>) raw).get(key);
    }
    if (raw instanceof Set) {
      // A set is an object whose keys are its elements, each holding true.
      return ((Set<?>) raw).contains(key) ? Boolean.TRUE : null;
    }
    Kinds.Layout l = layout(raw);
    return l == null ? null : fieldValue(l, raw, key);
  }

  @Override public List<Object> keys(Object raw) {
    if (raw instanceof List) {
      int n = ((List<?>) raw).size();
      List<Object> keys = new ArrayList<>(n);
      for (int i = 0; i < n; i++) {
        keys.add(i);
      }
      return keys;
    }
    if (raw instanceof Map) {
      return new ArrayList<>(((Map<?, ?>) raw).keySet());
    }
    if (raw instanceof Set) {
      return new ArrayList<>((Set<?>) raw);
    }
    return new ArrayList<>(java.util.Arrays.asList((Object[]) layout(raw).names));
  }

  @Override public int length(Object array) {
    return ((List<?>) array).size();
  }

  /**
   * A copy of a list: of a Vec, or of an ArrayList of some length, a Vec, which the next copy shares until it writes
   * (a field declared as a list class gets one of those back, Kinds.fit); otherwise of its own class when that is a
   * public one with a constructor taking nothing, such as a LinkedList, so a field declared as that class can take it
   * back; an ArrayList otherwise.
   */
  @SuppressWarnings("unchecked")
  private static List<Object> copyList(List<?> source) {
    if (source instanceof Vec) {
      // A copy of a store's own list: at once, sharing all until either writes.
      return ((Vec<Object>) source).fork();
    }
    if (source.getClass() == ArrayList.class && source.size() >= 16) {
      // A list of some length the store copies from now on at once, written where it changes (Vec).
      return new Vec<>((List<Object>) source);
    }
    if (!(source instanceof StoreView) && java.lang.reflect.Modifier.isPublic(source.getClass().getModifiers())) {
      try {
        List<Object> copy = (List<Object>) source.getClass().getConstructor().newInstance();
        copy.addAll(source);
        return copy;
      } catch (ReflectiveOperationException | RuntimeException e) {
        // no constructor to use, or a list that refuses adds
      }
    }
    return new ArrayList<>(source);
  }

  @SuppressWarnings("unchecked")
  private static Map<Object, Object> copyMap(Map<?, ?> source) {
    if (!(source instanceof StoreView) && java.lang.reflect.Modifier.isPublic(source.getClass().getModifiers())) {
      try {
        Map<Object, Object> copy = (Map<Object, Object>) source.getClass().getConstructor().newInstance();
        copy.putAll(source);
        return copy;
      } catch (ReflectiveOperationException | RuntimeException e) {
        // no constructor to use, or a map that refuses puts
      }
    }
    return new LinkedHashMap<>(source);
  }

  @SuppressWarnings("unchecked")
  private static Set<Object> copySet(Set<?> source) {
    if (source instanceof java.util.SortedSet) {
      return new java.util.TreeSet<>((java.util.SortedSet<Object>) source);
    }
    if (!(source instanceof StoreView) && java.lang.reflect.Modifier.isPublic(source.getClass().getModifiers())) {
      try {
        Set<Object> copy = (Set<Object>) source.getClass().getConstructor().newInstance();
        copy.addAll(source);
        return copy;
      } catch (ReflectiveOperationException | RuntimeException e) {
        // no constructor to use, or a set that refuses adds
      }
    }
    return new java.util.LinkedHashSet<>(source);
  }

  @Override public Object clone(Object raw) {
    if (raw instanceof List) {
      return copyList((List<?>) raw);
    }
    if (raw instanceof Set) {
      return copySet((Set<?>) raw);
    }
    if (raw instanceof SortedMap) {
      return new TreeMap<>((SortedMap<?, ?>) raw);
    }
    if (raw instanceof Map) {
      return copyMap((Map<?, ?>) raw);
    }
    Kinds.Layout l = layout(raw);
    return new Copy(l, raw instanceof Copy ? ((Copy) raw).values.clone() : l.values(raw));
  }

  @Override @SuppressWarnings("unchecked") public void set(Object owned, Object key, Object value) {
    if (owned instanceof List) {
      List<Object> list = (List<Object>) owned;
      if (key == LENGTH) {
        int n = ((Number) value).intValue();
        if (n < list.size()) {
          list.subList(n, list.size()).clear();
        }
        while (list.size() < n) {
          list.add(null);
        }
        return;
      }
      int i = (Integer) key;
      while (list.size() < i) {
        list.add(null);
      }
      if (i == list.size()) {
        list.add(value);
      } else {
        list.set(i, value);
      }
    } else if (owned instanceof Map) {
      ((Map<Object, Object>) owned).put(key, value);
    } else if (owned instanceof Set) {
      if (value == null || Boolean.FALSE.equals(value)) {
        ((Set<Object>) owned).remove(key);
      } else {
        ((Set<Object>) owned).add(key);
      }
    } else {
      Copy copy = (Copy) owned;
      Integer i = key instanceof String ? copy.layout.index.get(key) : null;
      if (i == null) {
        throw new IllegalArgumentException(copy.layout.type.getName() + " has no field " + key);
      }
      copy.values[i] = value;
    }
  }

  /** A list's splice in one step: what the index writes and the length write would leave. */
  @Override @SuppressWarnings("unchecked") public void splice(Object owned, int at, int count, Object[] items) {
    List<Object> list = (List<Object>) owned;
    if (count > 0) {
      list.subList(at, at + count).clear();
    }
    if (items.length > 0) {
      list.addAll(at, java.util.Arrays.asList(items));
    }
  }

  @Override @SuppressWarnings("unchecked") public void delete(Object owned, Object key) {
    if (owned instanceof List) {
      List<Object> list = (List<Object>) owned;
      if (key instanceof Integer && (Integer) key < list.size()) {
        list.set((Integer) key, null);
      }
    } else if (owned instanceof Map) {
      ((Map<Object, Object>) owned).remove(key);
    } else if (owned instanceof Set) {
      ((Set<Object>) owned).remove(key);
    } else {
      set(owned, key, null);
    }
  }

  @Override public <V> Map<Object, V> identityMap() {
    return new WeakIdentityMap<>();
  }

  @Override public Object view(StoreTarget target) {
    Object raw = target.backing();
    if (raw instanceof List) {
      return new ListView<>(this, target);
    }
    if (raw instanceof Map) {
      return new MapView<>(this, target);
    }
    if (raw instanceof Set) {
      return new SetView<>(this, target);
    }
    return new BeanView(this, target, classOf(raw));
  }

  @Override public StoreTarget targetOf(Object value) {
    return value instanceof StoreView ? ((StoreView) value).target() : null;
  }

  @Override public Object draftView(Object view, DraftControl control) {
    // A Java derive answers its value and writes no draft, so the view stands for it.
    return view;
  }

  // ---- what application code sees

  /** Dev mode's memory of the beans readers were given; null otherwise. */
  private Handed handed;

  /** Turns on the check for a bean changed outside update(...), which dev mode reports through report. */
  public void checkMutations(java.util.function.Consumer<String> report) {
    handed = new Handed(report, value -> opaque.test(value));
  }

  /** A store's view as application code gets it: a bean view becomes a real instance of its class. */
  Object present(Object value) {
    if (value instanceof BeanView) {
      BeanView bean = (BeanView) value;
      if (draft != null && rt.storeWriting(bean.target)) {
        return draft.copyOf(bean);
      }
      Object given = tracks(bean.type) ? rt.handOut(bean) : j2act.internal.signals.Stores.NOT_FINE;
      if (given == j2act.internal.signals.Stores.NOT_FINE) {
        given = rt.deep(bean);
      }
      if (handed != null) {
        handed.check();
        handed.handOut(given);
      }
      return given;
    }
    return value;
  }

  /**
   * A tracked object read its field name (ADR 0036): the reader subscribes to it as trackField does, and this is what
   * the field holds now, as a reader would be handed it: a bean as present() hands one out, a list, map or set as a
   * snapshot. own, the object's own value, inside update(...) and when that does not fit the field's type.
   */
  Object readField(BeanView owner, String name, Object own, Class<?> type) {
    if (draft != null) {
      return own;
    }
    return at(owner.target, () -> {
      Object value = rt.storeGet(owner.target, name);
      below(value);
      Object now;
      if (value instanceof BeanView) {
        now = present(value);
      } else if (value instanceof StoreView) {
        now = rt.handOut(value);
        if (now == j2act.internal.signals.Stores.NOT_FINE) {
          now = rt.deep(value);
        }
      } else {
        now = value;
      }
      return now == null || boxed(type).isInstance(now) ? now : own;
    });
  }

  private static Class<?> boxed(Class<?> type) {
    if (!type.isPrimitive()) {
      return type;
    }
    return type == int.class ? Integer.class : type == long.class ? Long.class : type == boolean.class ? Boolean.class
      : type == double.class ? Double.class : type == float.class ? Float.class : type == short.class ? Short.class
      : type == byte.class ? Byte.class : Character.class;
  }

  /** A tracked object read its field name: the reader subscribes to it, and below it to what cannot track itself. */
  void trackField(BeanView owner, String name) {
    if (draft != null) {
      return;
    }
    at(owner.target, () -> {
      Object value = rt.storeGet(owner.target, name);
      below(value);
      return null;
    });
  }

  private void below(Object value) {
    if (value instanceof ListView) {
      StoreTarget t = ((ListView<?>) value).target();
      int n = rt.storeLength(t);
      for (int i = 0; i < n; i++) {
        below(rt.storeGet(t, i));
      }
    } else if (value instanceof MapView) {
      StoreTarget t = ((MapView<?, ?>) value).target();
      for (Object key : rt.storeKeys(t)) {
        below(rt.storeGet(t, key));
      }
    } else if (value instanceof SetView) {
      rt.storeKeys(((SetView<?>) value).target());
    } else if (value instanceof BeanView && !tracks(((BeanView) value).type)) {
      rt.deep(value);
    }
  }

  /** What application code gave back, as the store takes it: a draft's copy stands for the row it was copied from. */
  Object unpresent(Object value) {
    BeanView view = draft != null && value != null ? draft.viewOf(value) : null;
    return view != null ? view : value;
  }

  void requireWriting(StoreTarget target) {
    if (!rt.storeWriting(target)) {
      throw new UnsupportedOperationException("a store is written inside update(...), which hands out what to change");
    }
  }

  /** A store over value: its view, which for a list or a map is a List or a Map and for a bean a handle. */
  public Object create(Object value) {
    return create(value, false);
  }

  /**
   * With shallow, Solid's createStore(value, {shallow: true}): its keys, size and slots are reactive, and what they
   * hold is served as it is, by reference, never copied or looked into, so it is replaced and never changed.
   */
  public Object create(Object value, boolean shallow) {
    rt.storeShape(this);
    return rt.createStore(value, shallow);
  }

  /**
   * A derived store over a list (Solid's createProjection): derive answers the whole list, now or as a
   * CompletionStage, and each answer is merged into the last by key, so a row that came back keeps its view
   * and only what changed in it is told. A null key pairs rows by position.
   */
  public Object createProjection(j2act.internal.signals.Stores.Derive derive, java.util.function.Function<Object, Object> key) {
    return createProjection(derive, key, null);
  }

  /**
   * With loading rows, Solid's seedLoadingValue: the store starts as those rows, which readers see while the first
   * answer loads, with nothing stopping at loading(...); the answer is merged into them.
   */
  public Object createProjection(j2act.internal.signals.Stores.Derive derive, java.util.function.Function<Object, Object> key,
      List<?> loading) {
    rt.storeShape(this);
    // The engine asks a list for its key too, as Solid asks an array for its id.
    java.util.function.Function<Object, Object> rowKey = key == null ? null
      : row -> rowKey(key, row);
    return rt.createProjection(derive, loading != null ? new ArrayList<>(loading) : new ArrayList<>(), rowKey, false,
      loading != null);
  }

  /**
   * An optimistic store (Solid's createOptimisticStore): a write from an action shows at once and is undone
   * when the action ends. With a derive it is a projection over a list too, whose answer confirms or corrects
   * what was guessed; without one it is a store over value.
   */
  public Object createOptimistic(j2act.internal.signals.Stores.Derive derive, Object value,
      java.util.function.Function<Object, Object> key) {
    return createOptimistic(derive, value, key, null);
  }

  /** With loading rows, as createProjection has them. */
  public Object createOptimistic(j2act.internal.signals.Stores.Derive derive, Object value,
      java.util.function.Function<Object, Object> key, List<?> loading) {
    rt.storeShape(this);
    java.util.function.Function<Object, Object> rowKey = key == null ? null
      : row -> rowKey(key, row);
    Object seed = derive == null ? value : loading != null ? new ArrayList<>(loading) : new ArrayList<>();
    return rt.createOptimisticStore(derive, seed, rowKey, false, derive != null && loading != null);
  }

  /**
   * A copy of another graph's store, as this graph reads it (ADR 0037): an optimistic store whose derive answers what
   * the other graph last published, each answer merged into the last, so a reader here is told only of what changed.
   * Rows pair by their id field when their class has one, as Solid's reconcile pairs by id, and by position
   * otherwise, and what changed in a paired row is told property by property. Optimistic, so an action here can show
   * its guess at once.
   */
  public Object createMirror(j2act.internal.signals.Stores.Derive derive, Object seed, boolean optimistic) {
    return createMirror(derive, seed, optimistic, false);
  }

  /** With shallow, of a shallow store: what it holds is served by reference, as the store it copies serves it. */
  public Object createMirror(j2act.internal.signals.Stores.Derive derive, Object seed, boolean optimistic,
      boolean shallow) {
    rt.storeShape(this);
    return optimistic ? rt.createOptimisticStore(derive, seed, JavaShape::mirrorKey, shallow, false)
      : rt.createProjection(derive, seed, JavaShape::mirrorKey, shallow, false);
  }

  /**
   * An empty value of a record's type as the store holds it, a copy of its components with none set yet, for a store
   * that has no value of it yet, as another server's copy before the holder's first answer (ADR 0037); null for any
   * other type. A record exists only once built, so an instance of it cannot stand in.
   */
  public static Object emptyRecord(Class<?> type) {
    if (Kinds.of(type) != Kinds.Kind.RECORD) {
      return null;
    }
    Kinds.Layout l = Kinds.layout(type);
    return l == null ? null : new Copy(l, new Object[l.fields.length]);
  }

  /**
   * An empty value of the kind a store's view holds, for a copy of it whose first answer has not come: a list, a map
   * or a set, or the store's own copy of an object of the bean's class with nothing in it.
   */
  public Object emptyLike(Object view) {
    if (view instanceof ListView) {
      return new ArrayList<>();
    }
    if (view instanceof MapView) {
      return new LinkedHashMap<>();
    }
    if (view instanceof SetView) {
      return new java.util.LinkedHashSet<>();
    }
    Kinds.Layout l = view instanceof BeanView ? Kinds.layout(((BeanView) view).type) : null;
    return l == null ? new ArrayList<>() : new Copy(l, new Object[l.fields.length]);
  }

  /** What applied changes did to each list of a copy (ListLog), by its target; lane-only. */
  private Map<Object, ListLog> listLogs;

  public ListLog listLog(j2act.internal.signals.StoreTarget target) {
    if (listLogs == null) {
      listLogs = new WeakIdentityMap<>();
    }
    ListLog log = listLogs.get(target);
    if (log == null) {
      log = new ListLog();
      listLogs.put(target, log);
    }
    return log;
  }

  /** The log of a list's applied changes, if it has one. */
  public ListLog listLogIfAny(j2act.internal.signals.StoreTarget target) {
    return listLogs == null ? null : listLogs.get(target);
  }

  /** What pairs a list's rows that are not the same object in a copy of a store: their id field. */
  public static final java.util.function.Function<Object, Object> ROW_KEY = JavaShape::mirrorKey;

  private static Object mirrorKey(Object row) {
    if (row == null || row instanceof List || row instanceof Map || row instanceof Set || row instanceof StoreView
        || row instanceof Copy || Kinds.of(row) == Kinds.Kind.VALUE) {
      return null;
    }
    Kinds.Layout l = layout(row);
    Integer id = l == null ? null : l.index.get("id");
    return id == null ? null : Kinds.read(l.fields[id], row);
  }

  /**
   * A row's key. The engine asks it of every object it pairs, as Solid asks `row.id`, and an object below a row,
   * such as its address, is not a row: a key typed for the row's class has no key for it.
   */
  private static Object rowKey(java.util.function.Function<Object, Object> key, Object row) {
    if (row == null || row instanceof List || row instanceof Map || row instanceof Set || row instanceof StoreView
        || row instanceof Copy) {
      return null;
    }
    try {
      return key.apply(row);
    } catch (ClassCastException e) {
      return null;
    }
  }

  /** Marks the store as about to change, so isPending is true for it until the action around this ends. */
  public void affects(Object view) {
    rt.storeAffects(view);
  }

  /** The node behind a derived store, for refresh. */
  public j2act.internal.signals.Node derive(Object view) {
    return rt.storeDerive(view);
  }

  /** The current value for the reader, tracked: a real instance for a bean, the view for a list or a map. */
  public Object value(Object view) {
    return at(targetOf(view), () -> present(view));
  }

  /**
   * The value as one moment of it, for code off the store's lane: a list, map or set as what it holds then, not a
   * view, whose every call would reach the lane on its own, with writes in between (ADR 0037).
   */
  public Object valueWhole(Object view) {
    return at(targetOf(view), () -> whole(view));
  }

  /** One property, by the fields that lead to it, as valueWhole has it. */
  public Object readPathWhole(Object view, String[] path) {
    return at(targetOf(view), () -> {
      StoreTarget owner = follow(view, path, path.length - 1);
      return whole(rt.storeGet(owner, path[path.length - 1]));
    });
  }

  /**
   * A list, map or set copied in one go as its view serves each element (a shallow store's rows by reference), and
   * closed to writes as the view is outside update(...); what it holds of the same kind is copied so too, once: a
   * collection held in two places, or in itself, is one copy, as it is one in the store.
   */
  private Object whole(Object value) {
    return whole(value, new java.util.IdentityHashMap<>());
  }

  private Object whole(Object value, Map<Object, Object> copied) {
    Object given = present(value);
    if (!(given instanceof ListView || given instanceof SetView || given instanceof MapView)) {
      return given;
    }
    Object done = copied.get(given);
    if (done != null) {
      return done;
    }
    if (given instanceof ListView) {
      List<Object> copy = new java.util.ArrayList<>(((ListView<?>) given).size());
      Object out = java.util.Collections.unmodifiableList(copy);
      copied.put(given, out);
      for (Object e : (ListView<?>) given) {
        copy.add(whole(e, copied));
      }
      return out;
    }
    if (given instanceof SetView) {
      java.util.Set<Object> copy = new java.util.LinkedHashSet<>();
      Object out = java.util.Collections.unmodifiableSet(copy);
      copied.put(given, out);
      for (Object e : (SetView<?>) given) {
        copy.add(whole(e, copied));
      }
      return out;
    }
    Map<Object, Object> copy = new java.util.LinkedHashMap<>();
    Object out = java.util.Collections.unmodifiableMap(copy);
    copied.put(given, out);
    for (Map.Entry<?, ?> e : ((MapView<?, ?>) given).entrySet()) {
      copy.put(e.getKey(), whole(e.getValue(), copied));
    }
    return out;
  }

  private StoreTarget follow(Object view, String[] path, int upTo) {
    StoreTarget t = targetOf(view);
    for (int i = 0; i < upTo; i++) {
      Object next = rt.storeGet(t, path[i]);
      if (!(next instanceof StoreView)) {
        throw new IllegalStateException("at(...): " + String.join(".", java.util.Arrays.copyOf(path, i + 1))
          + (next == null ? " is null" : " is a " + next.getClass().getName() + ", which a store does not look into"));
      }
      t = ((StoreView) next).target();
    }
    return t;
  }

  /** One property, by the fields that lead to it: tracked, and only that property. */
  public Object readPath(Object view, String[] path) {
    return at(targetOf(view), () -> {
      StoreTarget owner = follow(view, path, path.length - 1);
      Object value = rt.storeGet(owner, path[path.length - 1]);
      return present(value);
    });
  }

  /** Writes one property, with no draft. */
  public void writePath(Object view, String[] path, Object value) {
    rt.setStore(view, px -> {
      rt.storeSet(follow(px, path, path.length - 1), path[path.length - 1], unpresent(value));
      return null;
    });
  }

  /** The whole value as real objects, tracked: whoever reads it runs again on any change in it. */
  public Object deep(Object view) {
    return at(targetOf(view), () -> {
      return rt.deep(view);
    });
  }

  /** Puts back a value a snapshot kept. */
  public void restore(Object view, Object value) {
    rt.replaceStore(view, value);
  }

  /** The committed value with nothing tracked: real objects all the way down, for saving. */
  public Object snapshot(Object view) {
    return rt.snapshot(view);
  }

  /** Runs change on a draft of the view's value and applies what it changed as one write. */
  public <T> void update(Object view, Consumer<T> change) {
    if (handed != null) {
      handed.check();
    }
    try {
      rt.setStore(view, px -> {
        onDraft(px, change);
        return null;
      });
    } catch (RuntimeException e) {
      throw unloaded(e);
    }
  }

  /**
   * A draft reaching state its entity's query did not load fails as the JPA provider has it, which says what but
   * not why here: a store holds such state as it was given and never loads it. Said with the provider's own error
   * as the cause.
   */
  private static RuntimeException unloaded(RuntimeException e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t.getClass().getSimpleName().contains("LazyInitialization")) {
        return new IllegalStateException("update(...) reached state the entity's query did not load, and a store never"
          + " loads it, since it holds what it was given: fetch it in the query (join fetch or an entity graph), or"
          + " load it before the entity goes into the store (ADR 0035). " + t.getMessage(), e);
      }
    }
    return e;
  }

  /** Inside a write to px: hands change the draft of its value and writes what it changed. */
  @SuppressWarnings("unchecked")
  private <T> void onDraft(Object px, Consumer<T> change) {
    Draft outer = draft;
    if (outer == null) {
      draft = new Draft(this);
    }
    try {
      change.accept((T) present(px));
      draft.flush();
    } finally {
      if (outer == null) {
        draft = null;
      }
    }
  }

  /**
   * A writable derived store (Solid's createStore(fn, seed)): starts as seed, and derive writes a draft of it, now
   * and each time what it read changes. Writes from update(...) or set(...) stand until derive runs again.
   */
  public Object createDerived(Consumer<Object> derive, Object seed) {
    return createDerived(derive, seed, false);
  }

  /**
   * With seedLoadingValue, Solid's option: readers see seed while the derive's first run waits for what it reads,
   * with nothing stopping at loading(...); the derive works a copy of it meanwhile.
   */
  public Object createDerived(Consumer<Object> derive, Object seed, boolean seedLoadingValue) {
    rt.storeShape(this);
    return rt.createProjection(px -> {
      onDraft(px, derive);
      return null;
    }, seed, null, false, seedLoadingValue);
  }

  /** Replaces the store's value. */
  public void set(Object view, Object value) {
    rt.setStore(view, px -> value);
  }
}
