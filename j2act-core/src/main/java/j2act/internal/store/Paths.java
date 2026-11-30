package j2act.internal.store;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Where a part of a store's snapshot is, said so that it still names that part in a later snapshot (ADR 0037): a
 * field or a map key as it is, and a list's element by its id field, or by its index when its class has none. What a
 * page read of another graph's store is checked by this against what that store has now. Public for the engine, not
 * for applications.
 */
public final class Paths {

  /** What a path finds where its part is gone. */
  public static final Object MISSING = new Object();

  /**
   * The key last in a read's keys that reads the whole object there, as its size does or a read of a class that does
   * not track its fields: not null, which a map may hold as a key.
   */
  public static final Object WHOLE = new Object() {
    @Override public String toString() {
      return "(whole)";
    }
  };

  private Paths() {
  }

  /** A list's element by its id. */
  private static final class Row {
    final Object id;

    Row(Object id) {
      this.id = sameKind(id);
    }

    @Override public boolean equals(Object other) {
      return other instanceof Row && Objects.equals(((Row) other).id, id);
    }

    @Override public int hashCode() {
      return Objects.hashCode(id);
    }
  }

  /** A list's element by its position, for a class with no id field. */
  private static final class Index {
    final int at;

    Index(int at) {
      this.at = at;
    }

    @Override public boolean equals(Object other) {
      return other instanceof Index && ((Index) other).at == at;
    }

    @Override public int hashCode() {
      return at;
    }
  }

  /**
   * The steps that lead from root to what keys reach in it, keys being what a store copy's targets call their parts:
   * field names, map keys and list indexes, null among them for a map's null key. WHOLE last reads the whole object
   * there. The result is the steps and,
   * last, what they reach, which is MISSING where nothing is.
   */
  public static Object[] steps(Object root, Object[] keys) {
    Object[] out = new Object[keys.length + 1];
    Object at = root;
    int n = 0;
    for (Object key : keys) {
      if (key == WHOLE) {
        continue;
      }
      if (key instanceof Row) {
        out[n++] = key;
        at = row(at, ((Row) key).id);
      } else if (key instanceof Index) {
        out[n++] = key;
        List<?> list = at instanceof List ? (List<?>) at : null;
        int i = ((Index) key).at;
        at = list != null && i >= 0 && i < list.size() ? list.get(i) : MISSING;
      } else if (at instanceof List && key instanceof Number) {
        List<?> list = (List<?>) at;
        int i = ((Number) key).intValue();
        Object element = i >= 0 && i < list.size() ? list.get(i) : MISSING;
        Object id = element == MISSING ? null : idOf(element);
        out[n++] = id != null ? new Row(id) : new Index(i);
        at = element;
      } else {
        out[n++] = key;
        at = step(at, key);
      }
      if (at == MISSING) {
        break;
      }
    }
    Object[] steps = java.util.Arrays.copyOf(out, n + 1);
    steps[n] = at;
    return steps;
  }

  /** What steps, as steps(...) gave them without their last entry, reach in root now; MISSING where nothing is. */
  public static Object at(Object root, Object[] steps, int count) {
    Object at = root;
    for (int i = 0; i < count && at != MISSING; i++) {
      Object step = steps[i];
      if (step instanceof Row) {
        at = row(at, ((Row) step).id);
      } else if (step instanceof Index) {
        List<?> list = at instanceof List ? (List<?>) at : null;
        int index = ((Index) step).at;
        at = list != null && index >= 0 && index < list.size() ? list.get(index) : MISSING;
      } else {
        at = step(at, step);
      }
    }
    return at;
  }

  /** The same part: an object by identity, as a snapshot keeps an unchanged one, and a scalar by its value. */
  public static boolean same(Object a, Object b) {
    if (a == b) {
      return true;
    }
    // A value that came over the wire compares as the holder's of the same kind (sameKind).
    return a != null && a != MISSING && b != MISSING && scalar(a) && (a.equals(b) || sameKind(a).equals(sameKind(b)));
  }

  private static boolean scalar(Object value) {
    return Kinds.of(value) == Kinds.Kind.VALUE;
  }

  private static Object row(Object at, Object id) {
    if (!(at instanceof List)) {
      return MISSING;
    }
    for (Object element : (List<?>) at) {
      if (element != null && Objects.equals(sameKind(idOf(element)), id)) {
        return element;
      }
    }
    return MISSING;
  }

  private static Object step(Object at, Object key) {
    if (at == null || at == MISSING) {
      return MISSING;
    }
    if (at instanceof Map) {
      Map<?, ?> map = (Map<?, ?>) at;
      if (map.containsKey(key)) {
        return map.get(key);
      }
      // A key that came over the wire as JSON has it, a Long for an Integer key: the key of its kind.
      Object kind = sameKind(key);
      for (Map.Entry<?, ?> e : map.entrySet()) {
        if (kind != null && kind.equals(sameKind(e.getKey()))) {
          return e.getValue();
        }
      }
      return MISSING;
    }
    if (at instanceof Set) {
      // A member is there, true, or not, MISSING, as a map's key is.
      Set<?> set = (Set<?>) at;
      if (set.contains(key)) {
        return true;
      }
      Object kind = sameKind(key);
      for (Object member : set) {
        if (kind != null && kind.equals(sameKind(member))) {
          return true;
        }
      }
      return MISSING;
    }
    if (at instanceof List) {
      return MISSING;
    }
    Kinds.Layout l = Kinds.layout(at.getClass());
    Integer i = l == null || !(key instanceof String) ? null : l.index.get(key);
    return i == null ? MISSING : Kinds.read(l.fields[i], at);
  }

  /**
   * An id as it compares, whichever side of the wire it was read on: JSON gives a whole number back as a Long and
   * a UUID, a character or an enum as a string, so an id the holder has as an Integer or a UUID names the same row as
   * the one a path brought over (ADR 0037).
   */
  static Object sameKind(Object id) {
    if (id instanceof Byte || id instanceof Short || id instanceof Integer || id instanceof Long) {
      return ((Number) id).longValue();
    }
    if (id instanceof java.math.BigInteger && ((java.math.BigInteger) id).bitLength() < 64) {
      return ((java.math.BigInteger) id).longValue();
    }
    if (id instanceof Float || id instanceof Double) {
      return ((Number) id).doubleValue();
    }
    if (id instanceof Enum) {
      return ((Enum<?>) id).name();
    }
    if (id instanceof Character || id instanceof java.util.UUID) {
      return id.toString();
    }
    return id;
  }

  private static Object idOf(Object element) {
    if (element instanceof Copy) {
      Copy copy = (Copy) element;
      Integer id = copy.layout.index.get("id");
      return id == null ? null : copy.values[id];
    }
    if (element == null || element instanceof List || element instanceof Map || element instanceof Set
        || Kinds.of(element) == Kinds.Kind.VALUE) {
      return null;
    }
    Kinds.Layout l = Kinds.layout(element.getClass());
    Integer id = l == null ? null : l.index.get("id");
    return id == null ? null : Kinds.read(l.fields[id], element);
  }

  /**
   * A list's element as a key of a path, said by the element itself (ADR 0037): by its id where its class has one, so
   * that the path names it wherever it moves, and by its place otherwise. What a page read in a row is recorded so.
   */
  public static Object element(Object raw, int place) {
    Object id = idOf(raw);
    return id != null ? new Row(id) : new Index(place);
  }

  /** Whether an element has an id: a path names it by that. */
  public static boolean hasId(Object raw) {
    return idOf(raw) != null;
  }

  /** A key of a path as it travels to another server: a list's element as a map of its id or its place. */
  public static Object wire(Object key) {
    if (key instanceof Row) {
      return java.util.Collections.singletonMap("$row", ((Row) key).id);
    }
    if (key instanceof Index) {
      return java.util.Collections.singletonMap("$at", ((Index) key).at);
    }
    if (key == WHOLE) {
      return java.util.Collections.singletonMap("$whole", true);
    }
    // A map's key or a set's member as JSON can write it, and as the holder compares it (sameKind).
    return sameKind(key);
  }

  /** A key of a path as it came from another server. */
  public static Object unwire(Object key) {
    if (key instanceof Map) {
      Map<?, ?> m = (Map<?, ?>) key;
      if (m.containsKey("$row")) {
        return new Row(m.get("$row"));
      }
      if (m.containsKey("$at")) {
        return new Index(((Number) m.get("$at")).intValue());
      }
      if (m.containsKey("$whole")) {
        return WHOLE;
      }
    }
    return key;
  }
}
