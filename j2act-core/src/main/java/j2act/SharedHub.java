package j2act;

import java.util.concurrent.CompletableFuture;

/**
 * One @SharedScoped store's place on this server (ADR 0037): its key, and the hub, a tab with no page and a graph of
 * its own, that holds its values. It lives while something holds it, a component that looked it up or a graph that
 * reads it, plus the grace window a tab has.
 */
final class SharedHub {

  final J2Act engine;
  final Class<? extends Store> type;
  /** What it is for, such as a room's id; Store.APPLICATION for the one of the whole application. */
  final Object key;
  /** New with each start, so what was meant for an instance that ended never reaches the next one with the key. */
  final String generation;
  final Tab hub;
  /** The store itself. */
  volatile Store store;
  /** Components that looked it up and are still on a page, and code holding it outside one. Guarded by this. */
  int holders;
  /** Counts holds and lets-go, so a grace timer started before the latest one ends nothing. Guarded by this. */
  long changes;
  /** Saving and ending; a lookup meanwhile revives it. Guarded by this. */
  boolean retired;
  /** Gone: the next lookup for the key makes another. Guarded by this. */
  boolean ended;
  /**
   * The tabs on this server that looked the store up, while they live: the store they hold, as their components
   * hold it from setup(), is this object, so if it ends while they still use it, they mount again (ADR 0037).
   */
  final java.util.Set<Tab> tabs = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /** Completes once the latest retirement's snapshot reached storage. Guarded by this. */
  CompletableFuture<Void> saved = CompletableFuture.completedFuture(null);

  SharedHub(J2Act engine, Class<? extends Store> type, Object key, String generation, Tab hub) {
    this.engine = engine;
    this.type = type;
    this.key = key;
    this.generation = generation;
    this.hub = hub;
  }

  /**
   * The id its Retained State is saved under: its class and its key, written so that keys that are equal, which find
   * the same live store, are written alike: a map's entries and a set's members in an order of their own, whatever
   * order they came in, a list's in its order, a record's or a bean's fields by name, and a plain value with its class,
   * so that 1L and "1" are kept apart, as they are on the server.
   */
  String storageId() {
    return storageId(engine, type, key);
  }

  /** The id a key of a store class saves its Retained State under, as storageId() writes it. */
  static String storageId(J2Act engine, Class<?> type, Object key) {
    if (key == Store.APPLICATION) {
      return Retained.id("shared:" + type.getName() + ":");
    }
    String written;
    try {
      written = canonical(engine, key, new java.util.IdentityHashMap<>());
    } catch (RuntimeException e) {
      // A key that reaches itself: as the app's JSON writes it, or as it prints.
      try {
        written = key.getClass().getName() + ":" + engine.json.write(key);
      } catch (RuntimeException again) {
        written = key.getClass().getName() + ":" + key;
      }
    }
    return Retained.id("shared:" + type.getName() + ":k:" + written);
  }

  private static String canonical(J2Act engine, Object o, java.util.Map<Object, Boolean> inside) {
    if (o == null) {
      return "null";
    }
    j2act.internal.store.Kinds.Kind kind = j2act.internal.store.Kinds.of(o);
    if (kind == j2act.internal.store.Kinds.Kind.VALUE) {
      return o.getClass().getName() + ":" + plain(engine, o);
    }
    if (inside.put(o, Boolean.TRUE) != null) {
      throw new IllegalStateException("a key that reaches itself");
    }
    try {
      if (o instanceof java.util.List) {
        StringBuilder out = new StringBuilder("[");
        for (Object e : (java.util.List<?>) o) {
          out.append(canonical(engine, e, inside)).append(',');
        }
        return out.append(']').toString();
      }
      if (o instanceof java.util.Set) {
        java.util.List<String> members = new java.util.ArrayList<>();
        for (Object e : (java.util.Set<?>) o) {
          members.add(canonical(engine, e, inside));
        }
        java.util.Collections.sort(members);
        return "set" + members;
      }
      if (o instanceof java.util.Map) {
        java.util.List<String> entries = new java.util.ArrayList<>();
        for (java.util.Map.Entry<?, ?> e : ((java.util.Map<?, ?>) o).entrySet()) {
          entries.add(canonical(engine, e.getKey(), inside) + "=" + canonical(engine, e.getValue(), inside));
        }
        java.util.Collections.sort(entries);
        return "map" + entries;
      }
      java.util.Map<String, Object> fields = j2act.internal.store.Kinds.fieldsOf(o);
      if (fields != null) {
        StringBuilder out = new StringBuilder(o.getClass().getName()).append('(');
        for (java.util.Map.Entry<String, Object> f : fields.entrySet()) {
          out.append(f.getKey()).append('=').append(canonical(engine, f.getValue(), inside)).append(',');
        }
        return out.append(')').toString();
      }
      return o.getClass().getName() + ":" + plain(engine, o);
    } finally {
      inside.remove(o);
    }
  }

  /** A value as the app's JSON writes it, or as it prints. */
  private static String plain(J2Act engine, Object o) {
    // Keys equal to each other are equal here, and keys that are not are not: JSON writes -0.0 as it writes 0.0, which
    // Double's and Float's equals tell apart, so their own text is written for the negative zero.
    if ((o instanceof Double || o instanceof Float) && ((Number) o).doubleValue() == 0
      && 1 / ((Number) o).doubleValue() < 0) {
      return "-0.0";
    }
    try {
      return engine.json.write(o);
    } catch (RuntimeException e) {
      return String.valueOf(o);
    }
  }

  /** For logs and errors: the class and the key's type, never the key itself, which may say who it is for. */
  String describe() {
    return type.getName() + (key == Store.APPLICATION ? "" : " for a " + key.getClass().getSimpleName() + " key");
  }
}
