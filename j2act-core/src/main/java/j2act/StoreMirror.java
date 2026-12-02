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

  static StoreMirror of(Tab tab, StoreCell source, Published.State first, Runnable released) {
    ReactiveHost from = source.tab.host;
    Feed feed = new Feed(tab.host, () -> from.job(() -> Tracking.in(source.tab, null, () -> {
      if (source.deriveNode() != null) {
        from.rt.refresh(source.deriveNode());
      }
      return null;
    })));
    // A copy of the snapshot, as each reconcile takes (Copying.derive): a store's raw objects are its own.
    Object seed = first != null && first.value != null ? tab.host.stores().detach(first.value, false)
      : tab.host.stores().emptyLike(source.view);
    if (first != null) {
      feed.accept(first);
    }
    Copying copying = new Copying(tab, source.address, feed);
    StoreMirror mirror = new StoreMirror(tab, source, feed, seed, released, copying);
    mirror.copying = copying;
    return mirror;
  }

  private StoreMirror(Tab tab, StoreCell source, Feed feed, Object seed, Runnable released, Copying copying) {
    super(tab, "mirror:" + source.address, copying::derive, seed, source.optimistic());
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
    /** How often the derive applied changes, and how often it reconciled: for tests. */
    int applied;
    int reconciled;

    Copying(Tab tab, String address, Feed feed) {
      this.tab = tab;
      this.address = address;
      this.feed = feed;
    }

    Object derive(Object draft) throws Exception {
      Object value = feed.read();
      if (value instanceof java.util.concurrent.CompletionStage) {
        return value;
      }
      j2act.internal.store.JavaShape shape = tab.host.stores();
      if (revisions == null) {
        revisions = shape.identityMap();
      }
      long now = feed.revision();
      Object backing = tab.rt.storeCommittedBacking(draft);
      Long base = backing == null ? null : revisions.get(backing);
      if (base != null) {
        java.util.List<j2act.internal.store.Changes> steps = feed.changesSince(base);
        if (steps != null) {
          j2act.internal.store.Changes.Run run = new j2act.internal.store.Changes.Run(shape);
          for (j2act.internal.store.Changes step : steps) {
            step.applyTo(shape, draft, run);
          }
          run.close();
          Object staged = tab.rt.storeStagedBacking(draft);
          revisions.put(staged != null ? staged : backing, now);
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
        value = shape.detach(value, false);
        revisions.put(value, now);
      }
      reconciled++;
      return value;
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
    if (holds == 0 && !disposed) {
      released.run();
    }
  }
}
