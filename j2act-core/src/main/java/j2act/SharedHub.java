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
  /** For a store whose holder is another server: what talks to it there (ADR 0037); null for one held here. */
  volatile Stub stub;
  /** Components that looked it up and are still on a page, and code holding it outside one. Guarded by this. */
  int holders;
  /** Counts holds and lets-go, so a grace timer started before the latest one ends nothing. Guarded by this. */
  long changes;
  /** Saving and ending; a lookup meanwhile revives it. Guarded by this. */
  boolean retired;
  /** Gone: the next lookup for the key makes another. Guarded by this. */
  boolean ended;
  /**
   * Moving to another server as this one stops (ADR 0037), from the job that froze it until it moved or could not: a
   * batch from another server is told to go where it went, and a write here fails (Cell.refuseWhileMoving), since
   * what it had has gone.
   */
  volatile boolean moving;
  /** It moved to another server as this one stopped (ADR 0037): it ends here saving nothing. */
  volatile boolean handedOff;
  /**
   * The tabs on this server that looked the store up, while they live: the store they hold, as their components
   * hold it from setup(), is this object, so if it ends here while the store lives on, they mount again (ADR 0037).
   */
  final java.util.Set<Tab> tabs = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * All that moves with a store from a server that stops to the one that takes it (ADR 0037), in one message: the
   * server that stops writes it whole and the one that takes it reads it whole, so nothing is handed over piece by
   * piece. A field added here travels with it; HandedTest fails for one the message does not carry.
   */
  static final class Handed {
    /** The store's class, or BROWSER for a browser's hub. */
    final String type;
    /** The store's key as JSON, null for the application's; or the browser's id. */
    final String key;
    /** The class the key is read back as; null for the application's and a browser's. */
    final String keyType;
    /** A browser's: where its Retained State is kept, who it is bound to, and its auth as JSON; else null. */
    final String storage;
    final String principal;
    final String auth;
    /** The store's generation: the same instance to the servers that read it, so their stubs go on with it. */
    final String generation;
    /** The last revision it published there: here it goes on from the next. */
    final long revision;
    /** Its plain values as JSON, by address. */
    final java.util.Map<String, String> values;
    /** Its Retained State, by name. */
    final java.util.Map<String, String> retained;
    /**
     * The batches it applied there, by id, each with the error of the write that threw or null: one that comes again
     * is answered here as it was there, and not applied again.
     */
    final java.util.Map<String, String> applied;

    static final String BROWSER = "browser";

    Handed(String type, String key, String keyType, String storage, String principal, String auth, String generation,
        long revision, java.util.Map<String, String> values, java.util.Map<String, String> retained,
        java.util.Map<String, String> applied) {
      this.type = type;
      this.key = key;
      this.keyType = keyType;
      this.storage = storage;
      this.principal = principal;
      this.auth = auth;
      this.generation = generation;
      this.revision = revision;
      this.values = values;
      this.retained = retained;
      this.applied = applied;
    }

    boolean browser() {
      return BROWSER.equals(type);
    }

    /** The take message, as JSON values: the lease's epoch and expiry go beside it once a server is chosen. */
    java.util.Map<String, Object> wire() {
      return Peers.message("take", "type", type, "key", key, "keyType", keyType, "storage", storage, "principal",
        principal, "auth", auth, "gen", generation, "revision", revision, "values", values, "retained", retained,
        "applied", applied);
    }

    /** What wire() wrote, read back. */
    @SuppressWarnings("unchecked")
    static Handed read(java.util.Map<String, Object> m) {
      return new Handed((String) m.get("type"), (String) m.get("key"), (String) m.get("keyType"),
        (String) m.get("storage"), (String) m.get("principal"), (String) m.get("auth"), (String) m.get("gen"),
        ((Number) m.get("revision")).longValue(), strings(m.get("values")),
        new java.util.concurrent.ConcurrentHashMap<>(strings(m.get("retained"))), strings(m.get("applied")));
    }

    /** A JSON object of strings or nulls, in its order. */
    @SuppressWarnings("unchecked")
    private static java.util.Map<String, String> strings(Object json) {
      java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
      ((java.util.Map<String, Object>) json).forEach((k, v) -> out.put(k, (String) v));
      return out;
    }
  }

  /** Completes once the latest retirement's snapshot reached storage. Guarded by this. */
  CompletableFuture<Void> saved = CompletableFuture.completedFuture(null);

  /** For a browser's hub in a cluster (ADR 0037): the browser, whose stores it holds; null for a shared store. */
  final Browser browser;

  SharedHub(J2Act engine, Class<? extends Store> type, Object key, String generation, Tab hub) {
    this.engine = engine;
    this.type = type;
    this.key = key;
    this.generation = generation;
    this.hub = hub;
    this.browser = null;
  }

  /** A browser's hub as a store of the cluster: one lease for all its stores, by its id. */
  SharedHub(J2Act engine, Browser browser, String generation) {
    this.engine = engine;
    this.type = null;
    this.key = browser.id;
    this.generation = generation;
    this.hub = browser.hub;
    this.browser = browser;
  }

  /**
   * The id its Retained State is saved under: its class and its key's, and the key as JSON, as the cluster names it
   * (J2Act.sharedId), or, for a key the app's JSON cannot write, as it prints. With the key's class, keys that write or
   * print alike, as 1L and "1", are kept apart, as they are on the server.
   */
  String storageId() {
    if (browser != null) {
      return browser.storageId;
    }
    if (key == Store.APPLICATION) {
      return Retained.id("shared:" + type.getName() + ":");
    }
    String written;
    try {
      written = engine.json.write(key);
    } catch (RuntimeException e) {
      written = String.valueOf(key);
    }
    return Retained.id("shared:" + type.getName() + ":k:" + key.getClass().getName() + ":" + written);
  }

  /** For logs and errors: the class and the key's type, never the key itself, which may say who it is for. */
  String describe() {
    if (browser != null) {
      return "the stores of a browser";
    }
    return type.getName() + (key == Store.APPLICATION ? "" : " for a " + key.getClass().getSimpleName() + " key");
  }

  /** The store a value's address is in: the shared store, or a browser's store of the class the address names. */
  Store storeAt(String address) {
    if (browser == null) {
      return store;
    }
    String prefix = address.startsWith(Retained.STORE_PREFIX) ? address.substring(Retained.STORE_PREFIX.length())
      : address;
    int hash = prefix.indexOf('#');
    return storeOfClass(hash < 0 ? prefix : prefix.substring(0, hash));
  }

  /**
   * The store of a class: for a browser's hub, made here on first use, as the server holding it makes what a stub on
   * another server was asked for. Off the hub's lane, it waits for it.
   */
  Store storeOfClass(String className) {
    if (browser == null) {
      return store;
    }
    Store found = hub.storeOfClass(className);
    if (found != null) {
      return found;
    }
    Class<?> type;
    try {
      type = Class.forName(className, false, engine.resourceLoader);
    } catch (ClassNotFoundException e) {
      throw new IllegalArgumentException(className + " is not on this server: every server runs the same build", e);
    }
    if (!Store.class.isAssignableFrom(type) || !Scope.storeClass(type).isAnnotationPresent(BrowserScoped.class)) {
      throw new IllegalArgumentException(className + " is not a @BrowserScoped store");
    }
    return engine.browserStoreOnHub(hub, type.asSubclass(Store.class));
  }

  /** The value at address, its store made first if a browser's hub has not made it yet. */
  Cell cellAt(String address) {
    Cell cell = hub.cells.get(address);
    if (cell == null && browser != null && address.startsWith(Retained.STORE_PREFIX)) {
      storeAt(address);
      cell = hub.cells.get(address);
    }
    return cell;
  }
}
