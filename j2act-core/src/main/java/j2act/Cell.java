package j2act;

import j2act.internal.signals.Node;

/**
 * Storage behind a primitive, owned by one scope slot and addressed as "slot address#creation index"
 * (ADR 0019). A cell that is not a value of the engine's, such as a transfer's status, says when it
 * changed through a signal of its own.
 */
abstract class Cell {

  final Tab tab;

  final String address;

  /**
   * Whether update(fn) here runs fn once more first, on a copy no one sees (ADR 0037): on a shared or browser store,
   * with the wire check on. Between servers a write may run again, on newer values, so fn must do nothing but compute
   * the new value; running it twice shows one that saves or sends something, on one server, today.
   */
  final boolean runsTwice() {
    return tab.engine.storeChecks() && tab.isHub();
  }
  volatile boolean disposed;
  /** The scope whose slot created this cell, or null for tab-level cells. */
  Scope owner;
  private Node version;
  private long versions;

  Cell(Tab tab, String address) {
    this.tab = tab;
    this.address = address;
  }

  /** Current value without tracking. */
  abstract Object peek();

  /** A read of this cell, tracked on the lane. Nothing follows a read off it. */
  final void onRead() {
    if (tab.lane.isCurrent() && !disposed) {
      if (version == null) {
        version = tab.rt.signalNode(0L, true);
      }
      tab.rt.read(version);
    }
  }

  /** Lane-only. Whoever read this cell runs again. */
  final void notifyObservers() {
    if (version != null) {
      tab.rt.write(version, ++versions);
    }
  }

  /** Lane-only. Its tab went live, or the navigation adopted its preloaded subtree: what waited for that starts. */
  void startParked() {
  }

  /** Lane-only. Subclasses release what they hold, then call super. */
  void dispose() {
    disposed = true;
  }
}
