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
   * The id its Retained State is saved under: its class and its key's, and the key as JSON, or, for a key the app's
   * JSON cannot write, as it prints. With the key's class, keys that write or
   * print alike, as 1L and "1", are kept apart, as they are on the server.
   */
  String storageId() {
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
    return type.getName() + (key == Store.APPLICATION ? "" : " for a " + key.getClass().getSimpleName() + " key");
  }
}
