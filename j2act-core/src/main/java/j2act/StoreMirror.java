package j2act;

/**
 * A store of another graph, as this one reads it (ADR 0037): a store of this graph whose answer is what the other graph
 * last published, merged into what it had, so a reader here runs again only for what changed. It lives while a
 * computation here holds it, counted by the cleanups of the computations that read it.
 */
final class StoreMirror extends StoreCell implements Mirrors.Mirror {

  final StoreCell source;
  private final Feed feed;
  private final Runnable released;
  /** The computations here whose last run read it. Lane-only. */
  private int holds;
  /** Lane-only. Actions running that read or guess through it (Mirrors.heldBy). */
  int calls;

  static StoreMirror of(Tab tab, StoreCell source, Published.State first, Runnable released) {
    ReactiveHost from = source.tab.host;
    Feed feed = new Feed(tab.host, () -> from.job(() -> Tracking.in(source.tab, null, () -> {
      if (source.deriveNode() != null) {
        from.rt.refresh(source.deriveNode());
      }
      return null;
    })));
    // A copy of the snapshot, as each reconcile takes (Copying.derive): a store's raw objects are its own.
    Copying copying = new Copying(tab, source.address, feed, source.shallow());
    Object seed = first != null && first.value != null ? copying.copy(first.value)
      : tab.host.stores().emptyLike(source.view);
    if (first != null) {
      feed.accept(first);
    }
    StoreMirror mirror = new StoreMirror(tab, source, feed, seed, released, copying);
    mirror.copying = copying;
    return mirror;
  }

  private StoreMirror(Tab tab, StoreCell source, Feed feed, Object seed, Runnable released, Copying copying) {
    super(tab, "mirror:" + source.address, copying::derive, seed, source.optimistic(), source.shallow());
    this.source = source;
    this.feed = feed;
    this.released = released;
  }

  /** How it copies the source, made before it, as its derive runs first while it is made. */
  Copying copying;

  /** Tests: each copy that applies changes is compared with the snapshot they stand for. */
  static volatile boolean check;

  /**
   * The copy's derive (ADR 0037): the snapshot to reconcile with, or, from a revision the copy has, only the changes
   * since, written into the draft so that only what read the written parts runs. Lane-only.
   */
  static final class Copying {
    private final Tab tab;
    private final String address;
    private final Feed feed;
    /**
     * Which revision of the source a backing of the copy's root has, by that object: the snapshot a reconcile adopted,
     * or the backing the changes were written into. A derive that starts from one it knows writes only what changed
     * since; any other reconciles with the snapshot.
     */
    private java.util.Map<Object, Long> revisions;
    /**
     * Each object of a snapshot the copy took to the copy's own object for it, as long as the snapshot's lives: what is
     * one object in the store is one in the copy, whether it came whole, in changes or in a reconcile.
     */
    private java.util.Map<Object, Object> copies;
    /** How often the derive applied changes, and how often it reconciled: for tests. */
    int applied;
    int reconciled;

    /** Of a shallow store: what its slots hold goes as it is, by reference, as the store serves it. */
    private final boolean shallow;

    Copying(Tab tab, String address, Feed feed, boolean shallow) {
      this.tab = tab;
      this.address = address;
      this.feed = feed;
      this.shallow = shallow;
    }

    Object derive(Object draft) throws Exception {
      Object value = feed.read();
      if (value instanceof java.util.concurrent.CompletionStage) {
        // The first answer, once it comes, is taken as a reconcile takes one: a copy, at the revision it is.
        @SuppressWarnings("unchecked")
        java.util.concurrent.CompletionStage<Object> answer = (java.util.concurrent.CompletionStage<Object>) value;
        return answer.thenApply(v -> v == null ? null : adopt(v, feed.revision()));
      }
      j2act.internal.store.JavaShape shape = tab.host.stores();
      long now = feed.revision();
      Object backing = tab.rt.storeCommittedBacking(draft);
      Long base = backing == null ? null : revisions().get(backing);
      if (base != null) {
        java.util.List<j2act.internal.store.Changes> steps = feed.changesSince(base);
        if (steps != null) {
          j2act.internal.store.Changes.Run run = new j2act.internal.store.Changes.Run(shape, copies(), shallow);
          for (j2act.internal.store.Changes step : steps) {
            step.applyTo(shape, draft, run);
          }
          run.close();
          Object staged = tab.rt.storeStagedBacking(draft);
          revisions().put(staged != null ? staged : backing, now);
          applied++;
          if (check && value != null) {
            Object has = tab.rt.untrack(() -> shape.snapshot(draft));
            if (!j2act.internal.store.Changes.same(has, value)) {
              throw new IllegalStateException("a copy of " + address
                + " is not the snapshot its changes stand for");
            }
          }
          return null;
        }
      }
      if (value != null) {
        // Reconciled with a copy of the snapshot that shares nothing with it: a reconcile puts the objects it is given
        // where they go, and the snapshot's may be ones the copy holds elsewhere still, which would tie the two places
        // (Changes.applyTo). The copy is the root's backing from now on.
        value = adopt(value, now);
      }
      reconciled++;
      return value;
    }

    /** The copy's own copy of a snapshot, which its root's backing becomes: at revision. Lane-only. */
    private Object adopt(Object snapshot, long revision) {
      Object value = copy(snapshot);
      revisions().put(value, revision);
      return value;
    }

    /** The copy's own object for a snapshot's, the one it made before for that very object if it did. Lane-only. */
    Object copy(Object snapshot) {
      return tab.host.stores().detach(snapshot, shallow, copies());
    }

    private java.util.Map<Object, Object> copies() {
      if (copies == null) {
        copies = tab.host.stores().identityMap();
      }
      return copies;
    }

    private java.util.Map<Object, Long> revisions() {
      if (revisions == null) {
        revisions = tab.host.stores().identityMap();
      }
      return revisions;
    }
  }

  @Override public Cell source() {
    return source;
  }

  @Override public void accept(Published.State next) {
    feed.accept(next);
  }

  @Override public Feed feed() {
    return feed;
  }

  /** Lane-only. A read here: what reads it holds it until its next run or its end. */
  void held() {
    tab.host.mirrors.asked(feed);
    if (tab.rt.getObserver() == null) {
      return;
    }
    holds++;
    tab.rt.onCleanup(() -> {
      if (--holds == 0) {
        tab.host.later(this::releaseIfUnheld);
      }
    });
  }

  /** Lane-only, at the end of a job: nothing read it again since its last holder let go. */
  void releaseIfUnheld() {
    if (holds == 0 && calls == 0 && !disposed) {
      released.run();
    }
  }
}
