package j2act;

import j2act.internal.signals.Node;
import j2act.internal.signals.Runtime;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What other graphs read of one host's values (ADR 0037). Each value some other graph reads has an entry: who reads
 * it, the state it was last sent in, and an effect that keeps it computed. After every job of the host, the values
 * whose state changed go out together as one revision, numbered, to each graph that reads one of them.
 * Lane-only, the host's.
 */
final class Published {

  /** One value's state as another graph sees it: what a store method finished, never what it is still doing. */
  static final class State {
    final boolean hasValue;
    final Object value;
    final boolean pending;
    final Throwable error;
    /** withStaleOnError: the last load failed, and the value is the old one. */
    final boolean failed;
    final long revision;
    /** The graph whose batch of writes made this state, or null for any other change. */
    final ReactiveHost author;
    /** The state before this one, a few back, for a page that wrote this one itself (ADR 0037). */
    final State before;
    /**
     * For a store's value: what changed from its state of revision changesFrom to this one's, which a copy at that
     * revision applies instead of the snapshot (ADR 0037); null when only the snapshot will do.
     */
    final j2act.internal.store.Changes changes;
    final long changesFrom;

    State(boolean hasValue, Object value, boolean pending, Throwable error, boolean failed, long revision) {
      this(hasValue, value, pending, error, failed, revision, null, null, null, -1);
    }

    private State(boolean hasValue, Object value, boolean pending, Throwable error, boolean failed, long revision,
        ReactiveHost author, State before, j2act.internal.store.Changes changes, long changesFrom) {
      this.hasValue = hasValue;
      this.value = value;
      this.pending = pending;
      this.error = error;
      this.failed = failed;
      this.revision = revision;
      this.author = author;
      this.before = before;
      this.changes = changes;
      this.changesFrom = changesFrom;
    }

    /** This state, made by author's batch after previous, which it keeps a few states deep. */
    State after(State previous, ReactiveHost author) {
      return new State(hasValue, value, pending, error, failed, revision, author, trimmed(previous, 8), changes,
        changesFrom);
    }

    /** This state, with what changed since the state of revision from. */
    State withChanges(j2act.internal.store.Changes changed, long from) {
      return new State(hasValue, value, pending, error, failed, revision, author, before, changed, from);
    }

    /** This state with its value, and what changed, as they came back from the wire (Wire). */
    State across(Object value, j2act.internal.store.Changes changed) {
      return new State(hasValue, value, pending, error, failed, revision, author, before, changed, changesFrom);
    }

    /** This state as a failure: no value, and why. */
    State failing(Throwable why) {
      return new State(false, null, false, why, false, revision, author, before, null, -1);
    }

    private static State trimmed(State state, int depth) {
      if (state == null || depth == 0) {
        return null;
      }
      // What a page checks a click against: the values, not how they came about.
      return new State(state.hasValue, state.value, state.pending, state.error, state.failed, state.revision,
        state.author, trimmed(state.before, depth - 1), null, -1);
    }

    /** The same state, as a reader would see it: the same object, by identity, as the engine compares. */
    boolean sameAs(State other) {
      return other != null && hasValue == other.hasValue && value == other.value && pending == other.pending
        && error == other.error && failed == other.failed;
    }

    State at(long next) {
      return new State(hasValue, value, pending, error, failed, next);
    }
  }

  /** A changed value, for one reader. */
  static final class Update {
    final Cell cell;
    final State state;

    Update(Cell cell, State state) {
      this.cell = cell;
      this.state = state;
    }
  }

  /** What reads a host's values: another graph's mirrors here, or another server (ADR 0037). */
  interface Reader {
    /** A revision of from's: every value it changed that this reader reads. Any thread. */
    void deliver(ReactiveHost from, long revision, List<Update> updates);

    /**
     * Nobody looks at this reader's page now (ADR 0037): revisions skip it until it resumes, and then it gets the state
     * each value is in. Any thread.
     */
    default boolean paused() {
      return false;
    }
  }

  private static final class Entry {
    final Cell cell;
    /**
     * Each reader's mirrors of the value: one subscribes and one unsubscribes, so a mirror made again before the old
     * one's unsubscribe arrived keeps getting revisions.
     */
    final Map<Reader, Integer> readers = new LinkedHashMap<>();
    State last;
    /**
     * A store's last few states that carried what changed, oldest first: a reader shown again after it was hidden gets
     * them all, and applies what it missed instead of comparing its copy with the whole snapshot (ADR 0037).
     */
    java.util.ArrayDeque<State> log;
    Node tap;
    Entry(Cell cell) {
      this.cell = cell;
    }
  }

  private final ReactiveHost host;
  private final Map<Cell, Entry> entries = new IdentityHashMap<>();
  /** The number of the last revision this host published. */
  long revision;

  Published(ReactiveHost host) {
    this.host = host;
  }

  /**
   * Lane-only. reader reads cell from now on: it gets the state the value is in now, and every revision after that
   * changes it, so nothing that happens in between is lost.
   */
  State subscribe(Cell cell, Reader reader) {
    Entry entry = entries.get(cell);
    if (entry == null) {
      entry = new Entry(cell);
      entries.put(cell, entry);
      entry.tap = tap(cell);
      // A number of its own: a reader that read it before, and stopped, has an older state of it with the last one.
      entry.last = stateOf(cell).at(++revision);
      host.lastStates.put(cell, entry.last);
    }
    entry.readers.merge(reader, 1, Integer::sum);
    return entry.last;
  }

  /**
   * Lane-only. reader resumed: it gets the state each value it reads is in now, as this host's latest revision; what
   * it has already changes nothing there.
   */
  List<Update> resumed(Reader reader) {
    List<Update> updates = new ArrayList<>();
    for (Entry entry : entries.values()) {
      if (entry.readers.containsKey(reader)) {
        if (!entry.cell.disposed) {
          // What it may have missed, oldest first, then where the value is now: a reader takes what it has not.
          if (entry.log != null) {
            for (State logged : entry.log) {
              if (logged != entry.last) {
                updates.add(new Update(entry.cell, logged));
              }
            }
          }
          updates.add(new Update(entry.cell, entry.last));
        }
      }
    }
    return updates;
  }

  /** How many of a store's states the log keeps: as many as a hidden page catches up with by changes. */
  private static final int LOG = 16;

  /** Lane-only. The entry's new state goes into its log; one that carries no changes starts it over. */
  private static void remember(Entry entry) {
    State last = entry.last;
    if (last.changes == null) {
      entry.log = null;
      return;
    }
    if (entry.log == null) {
      entry.log = new java.util.ArrayDeque<>(4);
    }
    entry.log.addLast(last);
    if (entry.log.size() > LOG) {
      entry.log.removeFirst();
    }
  }

  /** Lane-only. reader no longer reads cell. */
  void unsubscribe(Cell cell, Reader reader) {
    Entry entry = entries.get(cell);
    if (entry == null) {
      return;
    }
    entry.readers.computeIfPresent(reader, (r, count) -> count > 1 ? count - 1 : null);
    if (entry.readers.isEmpty()) {
      entries.remove(cell);
      host.lastStates.remove(cell);
      if (entry.tap != null) {
        host.rt.disposeNode(entry.tap);
      }
      unreadIfNone();
    }
  }

  private void unreadIfNone() {
    if (entries.isEmpty() && host.unread != null) {
      host.unread.run();
    }
  }

  /** Lane-only. How many values other graphs read here, for tests. */
  int size() {
    return entries.size();
  }

  /** Lane-only. A reader's graph ended. */
  void forget(Reader reader) {
    for (Entry entry : new ArrayList<>(entries.values())) {
      if (entry.readers.remove(reader) == null) {
        continue;
      }
      if (!entry.readers.isEmpty()) {
        continue;
      }
      entries.remove(entry.cell);
      host.lastStates.remove(entry.cell);
      if (entry.tap != null) {
        host.rt.disposeNode(entry.tap);
      }
    }
    unreadIfNone();
  }

  /** Lane-only, at the end of a job: what changed goes out as one revision. */
  void afterJob() {
    if (entries.isEmpty()) {
      return;
    }
    Map<Reader, List<Update>> out = null;
    long next = revision + 1;
    for (Entry entry : entries.values()) {
      if (entry.cell.disposed) {
        continue;
      }
      State now = stateOf(entry.cell);
      if (now.sameAs(entry.last)) {
        continue;
      }
      State numbered = now.at(next);
      if (entry.cell instanceof StoreCell) {
        // A shallow store's slots each hold one value, served by reference: replaced whole, never looked into, as its
        // copy holds them (StoreCell.shallow).
        State was = entry.last;
        State is = numbered;
        numbered = withChanges(entry.last, numbered, ((StoreCell) entry.cell).shallow()
          ? o -> was == null || o != was.value && o != is.value || host.stores().opaque(o)
          : host.stores()::opaque);
      }
      entry.last = numbered.after(entry.last, host.writing);
      host.lastStates.put(entry.cell, entry.last);
      remember(entry);
      if (out == null) {
        out = new LinkedHashMap<>();
      }
      for (Reader reader : entry.readers.keySet()) {
        if (!reader.paused()) {
          out.computeIfAbsent(reader, r -> new ArrayList<>()).add(new Update(entry.cell, entry.last));
        }
      }
    }
    if (out == null) {
      return;
    }
    revision = next;
    for (Map.Entry<Reader, List<Update>> e : out.entrySet()) {
      e.getKey().deliver(host, next, e.getValue());
    }
  }

  /**
   * Revisions carry snapshots only, as before they carried what changed: to measure what that saves
   * ({@code -Dj2act.revisions=snapshots}).
   */
  private static final boolean SNAPSHOTS_ONLY = "snapshots".equals(System.getProperty("j2act.revisions"));

  /**
   * A store's state with what changed since the last one, worked out once here for every reader (ADR 0037): only between
   * two values, neither pending nor failed, and only when changes can tell them apart.
   */
  private static State withChanges(State last, State now, java.util.function.Predicate<Object> opaque) {
    if (SNAPSHOTS_ONLY || last == null || !last.hasValue || !now.hasValue || last.pending || now.pending || last.error != null
        || now.error != null || last.value == null || now.value == null) {
      return now;
    }
    j2act.internal.store.Changes changes = j2act.internal.store.Changes.between(last.value, now.value,
      j2act.internal.store.JavaShape.ROW_KEY, opaque);
    return changes == null ? now : now.withChanges(changes, last.revision);
  }

  /**
   * An effect that reads the value, so that the engine keeps it computed while nothing here reads it: an effect does
   * not hold a change the way a page does (ADR 0033), so the host's values commit as they did before.
   */
  private Node tap(Cell of) {
    Runtime rt = host.rt;
    Node read;
    if (of instanceof StoreCell) {
      // A store's values are all there; only a derived one has a node to keep computed.
      read = ((StoreCell) of).deriveNode();
      if (read == null) {
        return null;
      }
    } else {
      read = ((ValueCell) of).node;
    }
    Node node = read;
    Node[] made = new Node[1];
    rt.runWithOwner(null, () -> {
      rt.effectNode(prev -> {
        rt.read(node);
        return null;
      }, (value, prev) -> null, (error, cleanup) -> { }, true, effect -> {
        if (made[0] == null) {
          made[0] = effect;
        }
      });
      return null;
    });
    // A memo nothing read yet computes now, so the first state is its value and not "not computed".
    try {
      rt.untrack(() -> rt.read(node));
    } catch (RuntimeException | Error e) {
      // Pending or failed: the flags say which.
    }
    return made[0];
  }

  /**
   * The state of a value as the host has committed it, read from the engine's flags. A store's value is its snapshot,
   * the same object for each part of it that did not change since the last one.
   */
  private State stateOf(Cell of) {
    Runtime rt = host.rt;
    if (of instanceof StoreCell) {
      StoreCell store = (StoreCell) of;
      Node derive = store.deriveNode();
      boolean pending = derive != null && rt.pending(derive);
      Throwable error = derive != null && !pending && rt.failed(derive) ? rt.errorOf(derive) : null;
      boolean hasValue = derive == null || rt.hasValue(derive) && !rt.uninitialized(derive);
      return new State(hasValue, store.snapshotHere(), pending, error, false, 0);
    }
    ValueCell cell = (ValueCell) of;
    Node node = cell.node;
    boolean pending = rt.pending(node);
    Throwable error = !pending && rt.failed(node) ? rt.errorOf(node) : null;
    boolean hasValue = rt.hasValue(node) && !rt.uninitialized(node);
    return new State(hasValue, hasValue ? rt.committed(node) : null, pending, error, cell.committedFailed(), 0);
  }
}
