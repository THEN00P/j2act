package j2act;

import j2act.internal.regions.Regions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * each(items, key, row) (ADR 0036): a list's rows, kept by their item's key. In a running view it is a region of its
 * own whose node reads the list alone, as Solid's mapArray reads it: its size, which for a store's list is its
 * membership and order, and its items untracked. A run makes a row only for an item it has no row for: a new key, or
 * another object under a key. A row kept is the very region it was, which shows what it reads already, so a change of
 * the list runs nothing for the rows that stay; what reads an item's fields is its row, which runs again on its own.
 *
 * <p>The region's scope is a list (Scope.rows): what is around it holds only its markers, and its rows are the scopes
 * in its order, so a patch of the list is the operations that make the page's order this one, and nothing around it,
 * nor any row that stayed, is rendered, compared or sent again.
 */
final class KeyedRows {

  /** One row: its key, the item it was made for, and its region. */
  private static final class Row {
    final Object key;
    final Object item;
    final RegionTag tag;
    long run;
    /** No longer the row of its key. */
    boolean gone;

    Row(Object key, Object item, RegionTag tag) {
      this.key = key;
      this.item = item;
      this.tag = tag;
    }
  }

  private static final Object[] NONE = new Object[0];

  /** Runs that followed a list's log, and runs that read the list: for tests. */
  static final java.util.concurrent.atomic.AtomicLong followed = new java.util.concurrent.atomic.AtomicLong();
  static final java.util.concurrent.atomic.AtomicLong read = new java.util.concurrent.atomic.AtomicLong();

  Collection<?> items;
  Function<Object, Object> key;
  Function<Object, DomContent> row;
  /** The row function the rows were made with: another one, from a new run of the view, may hold other values. */
  private Function<Object, DomContent> madeWith;
  private final HashMap<Object, Row> byKey;
  /**
   * The same rows by their item, the very object: an item seen before is found without asking its key again, which
   * for a store's object is a read of the store.
   */
  private final java.util.IdentityHashMap<Object, Row> byItem;
  private long runs;
  /** The last run's rows and their regions, in its order, and what it gave. */
  private j2act.internal.store.Vec<Row> order = new j2act.internal.store.Vec<>();
  private j2act.internal.store.Vec<DomContent> tags = new j2act.internal.store.Vec<>();
  private Fragment last;
  /**
   * The backing of a store's list the last run read it at, when nothing was staged over it: a run that finds the list's
   * log going from there to the backing it has now follows the log (ListLog) instead of reading the list.
   */
  private Object lastBacking;
  /**
   * For the renderer: what took the rows of diffBase to those of last, as the log's ops, when the last run followed the
   * log from the fragment before it; null when it read the list.
   */
  private List<int[]> lastDiff;
  private Fragment diffBase;

  /** What took rendered's rows to content's, when content is the last run's and followed from rendered; else null. */
  List<int[]> diff(Fragment content, Object rendered) {
    return content == last && rendered == diffBase && rendered != null ? lastDiff : null;
  }

  KeyedRows() {
    byKey = new HashMap<>();
    byItem = new java.util.IdentityHashMap<>();
  }

  /** For a region made anew where this one was, by a new run of the view: its rows, which its own runs change. */
  KeyedRows(KeyedRows before) {
    byKey = new HashMap<>(before.byKey);
    byItem = new java.util.IdentityHashMap<>(before.byItem);
    madeWith = before.madeWith;
    runs = before.runs;
    order = before.order.fork();
    tags = before.tags.fork();
    last = before.last;
    lastBacking = before.lastBacking;
  }

  /** each(items, key, row): a region of rows in a running view, the rows keyed by their item anywhere else. */
  static DomContent of(Collection<?> items, Function<Object, Object> key, Function<Object, DomContent> row) {
    Scope creator = Tracking.scope();
    Tab tab = Tab.current();
    List<CutTag> into = RegionTag.listFor(creator);
    if (tab == null || into == null) {
      return plain(items, key, row);
    }
    return RegionTag.keyed(tab, creator, into, items, key, row);
  }

  /** The rows as each(...) builds them, each keyed by its item, as withKey(...) would: its state follows the key. */
  private static Fragment plain(Collection<?> items, Function<Object, Object> key, Function<Object, DomContent> row) {
    List<DomContent> out = new ArrayList<>();
    if (items != null) {
      for (Object item : items) {
        DomContent made = row.apply(item);
        if (made instanceof Tag && ((Tag<?>) made).key == null) {
          ((Tag<?>) made).withKey(key.apply(item));
        } else if (made instanceof ComponentTag && ((ComponentTag) made).key == null) {
          ((ComponentTag) made).withKey(key.apply(item));
        }
        out.add(made);
      }
    }
    return new Fragment(out);
  }

  /** The rows the last run made; only these can be unplaced when it runs again. */
  private List<RegionTag> fresh = new ArrayList<>();

  /**
   * A run begins: the rows the last one made that no scope took go, and the list of what the region made starts over.
   * Every other row in it was placed when its run rendered, so it is not looked at.
   */
  void dropUnplaced(Tab tab, List<CutTag> made) {
    for (RegionTag tag : fresh) {
      if (!tag.placed) {
        tag.release();
      }
    }
    fresh = new ArrayList<>(2);
    made.clear();
  }

  /** Whether the rows were made with this row function, so that a row of the same item is the same row. */
  boolean sameRow() {
    return row == madeWith;
  }

  /**
   * The region's run: its rows in the list's order. made is where the regions this run makes or keeps are listed, as
   * a region's supplier lists them, so a row no scope took is dropped when the region runs again.
   */
  Fragment run(Tab tab, List<CutTag> made) {
    Collection<?> list = items;
    long run = ++runs;
    boolean same = sameRow();
    Object at = null;
    if (list instanceof j2act.internal.store.ListView) {
      j2act.internal.store.ListView<?> view = (j2act.internal.store.ListView<?>) list;
      // Its membership first: that brings a copy up to date, whose derive writes what changed, and then what it has.
      view.track();
      at = tab.rt.storeTargetBacking(view.target());
      if (same && at != null && lastBacking != null && last != null) {
        // A copy's list whose changes since the last run are in its log: follow them.
        j2act.internal.store.ListLog log = tab.host.stores().listLogIfAny(view.target());
        // The same backing: what ran it again is not the log, as an element read whole that changed.
        List<j2act.internal.store.ListLog.Entry> chain = at == lastBacking || log == null ? null
          : log.between(lastBacking, at);
        if (chain != null && !chain.isEmpty()) {
          Fragment result = follow(tab, view, chain, made, run);
          if (result != null) {
            lastBacking = at;
            followed.incrementAndGet();
            return result;
          }
        }
      }
    }
    read.incrementAndGet();
    // Read as mapArray reads it: a store list's membership and order ($TRACK), and none of its elements.
    Object[] given;
    if (list instanceof j2act.internal.store.ListView) {
      given = ((j2act.internal.store.ListView<?>) list).rows();
    } else if (list instanceof j2act.internal.store.SetView) {
      ((j2act.internal.store.SetView<?>) list).track();
      given = tab.rt.untrack(list::toArray);
    } else {
      // Any other collection, as a store map's values() or entrySet(), says what it depends on by its own reads: read
      // untracked, a member that came would never run the list. A plain collection's reads subscribe to nothing.
      given = list == null ? NONE : list.toArray();
    }
    List<DomContent> rows = new ArrayList<>(given.length);
    ArrayList<Row> rowsOrder = new ArrayList<>(given.length);
    for (Object item : given) {
      Row had = item == null ? null : byItem.get(item);
      if (had != null && !had.gone && had.run != run && same && !tab.rt.isDisposed(had.tag.node)) {
        // The same item: the row it was, which shows what it reads already.
        made.add(had.tag);
        had.run = run;
        rows.add(had.tag);
        rowsOrder.add(had);
        continue;
      }
      // An item not seen: its key, which subscribes this list to nothing of it.
      Object k = tab.rt.untrack(() -> key.apply(item));
      had = k == null ? null : byKey.get(k);
      RegionTag tag;
      Row taken = null;
      if (had != null && had.run != run && had.item == item && same && !tab.rt.isDisposed(had.tag.node)) {
        tag = had.tag;
        made.add(tag);
        had.run = run;
        taken = had;
      } else {
        tag = make(item);
        tag.listKey = k;
        if (k != null && (had == null || had.run != run)) {
          if (had != null) {
            had.gone = true;
            if (byItem.get(had.item) == had) {
              byItem.remove(had.item);
            }
          }
          Row now = new Row(k, item, tag);
          now.run = run;
          byKey.put(k, now);
          if (item != null) {
            byItem.put(item, now);
          }
          taken = now;
        }
      }
      rows.add(tag);
      // A row of a key the list has twice, or of no key, is the region alone: never found again by its key.
      rowsOrder.add(taken != null ? taken : new Row(null, item, tag));
    }
    for (Iterator<Map.Entry<Object, Row>> it = byKey.entrySet().iterator(); it.hasNext(); ) {
      Row r = it.next().getValue();
      if (r.run != run) {
        it.remove();
        r.gone = true;
        if (r.item != null && byItem.get(r.item) == r) {
          byItem.remove(r.item);
        }
      }
    }
    madeWith = row;
    order = new j2act.internal.store.Vec<>(rowsOrder);
    tags = new j2act.internal.store.Vec<>(rows);
    last = Fragment.owning(rows);
    lastBacking = at;
    lastDiff = null;
    diffBase = null;
    return last;
  }

  /**
   * A run that follows what the list's log says happened since the last one (ADR 0036, 0037): its rows are moved by
   * the splices, and only the places that came or changed are read and made rows of; every other row is the one it
   * was, not looked at. Null when the log does not fit the rows, as a key that a row which stays has too: the run then
   * reads the list.
   */
  private Fragment follow(Tab tab, j2act.internal.store.ListView<?> view, List<j2act.internal.store.ListLog.Entry> chain,
      List<CutTag> made, long run) {
    // Forks, at once: what follows writes only where the log says.
    j2act.internal.store.Vec<Row> rowsNow = order.fork();
    j2act.internal.store.Vec<DomContent> tagsNow = tags.fork();
    List<int[]> diff = new ArrayList<>();
    java.util.Set<Row> going = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    for (j2act.internal.store.ListLog.Entry entry : chain) {
      for (int[] op : entry.ops()) {
        diff.add(op);
        int at = op[0];
        if (op[1] < 0) {
          going.add(rowsNow.get(at));
          rowsNow.set(at, null);
          tagsNow.set(at, null);
        } else {
          List<Row> gone = rowsNow.subList(at, at + op[1]);
          going.addAll(gone);
          gone.clear();
          tagsNow.subList(at, at + op[1]).clear();
          if (op[2] > 0) {
            rowsNow.addAll(at, java.util.Collections.nCopies(op[2], (Row) null));
            tagsNow.addAll(at, java.util.Collections.nCopies(op[2], (DomContent) null));
          }
        }
      }
    }
    going.remove(null);
    int size = tab.rt.untrack(() -> view.size());
    if (size != rowsNow.size()) {
      return null;
    }
    for (int p : j2act.internal.store.ListLog.placed(diff)) {
      Object item = view.untracked(p);
      Row had = item == null ? null : byItem.get(item);
      if (had != null && !had.gone && going.contains(had) && !tab.rt.isDisposed(had.tag.node)) {
        // The same item, which moved: the row it was.
        going.remove(had);
        had.run = run;
        rowsNow.set(p, had);
        tagsNow.set(p, had.tag);
        continue;
      }
      Object k = tab.rt.untrack(() -> key.apply(item));
      had = k == null ? null : byKey.get(k);
      if (had != null && !had.gone && !going.contains(had)) {
        // A key a row that stays has too.
        return null;
      }
      RegionTag tag = make(item);
      tag.listKey = k;
      Row now = new Row(k, item, tag);
      now.run = run;
      if (k != null) {
        if (had != null) {
          going.add(had);
        }
        byKey.put(k, now);
        if (item != null) {
          byItem.put(item, now);
        }
      }
      rowsNow.set(p, now);
      tagsNow.set(p, tag);
    }
    for (Row r : going) {
      r.gone = true;
      if (r.key != null && byKey.get(r.key) == r) {
        byKey.remove(r.key);
      }
      if (r.item != null && byItem.get(r.item) == r) {
        byItem.remove(r.item);
      }
    }
    order = rowsNow;
    tags = tagsNow;
    diffBase = last;
    lastDiff = diff;
    // All regions: listed without looking at each, and given to the renderer as a fork no one writes.
    if (made instanceof j2act.internal.store.Vec) {
      @SuppressWarnings({"unchecked", "rawtypes"}) j2act.internal.store.Vec<Object> into = (j2act.internal.store.Vec) made;
      into.become(tagsNow);
    } else {
      @SuppressWarnings({"unchecked", "rawtypes"}) List<Object> into = (List) made;
      into.addAll(tagsNow);
    }
    last = Fragment.owning(tagsNow.fork());
    return last;
  }

  /**
   * A row for an item: the enhancer's bridge makes its row a region itself, kept by what it was given when the view ran
   * again; a row of a plain build is made one here, with the row function among what it was given.
   */
  private RegionTag make(Object item) {
    RegionTag tag = makeRow(item);
    fresh.add(tag);
    return tag;
  }

  private RegionTag makeRow(Object item) {
    Function<Object, DomContent> fn = row;
    // The row keeps what its content cuts out inline (RegionTag.INLINE).
    RegionTag.KEYED_ROW.set(Boolean.TRUE);
    try {
      if (fn instanceof Regions.Bridged) {
        DomContent made = fn.apply(item);
        if (made instanceof RegionTag) {
          return (RegionTag) made;
        }
        RegionTag.KEYED_ROW.set(Boolean.TRUE);
      }
      return (RegionTag) RegionTag.of(() -> fn.apply(item), true, new Object[] {fn, item});
    } finally {
      RegionTag.KEYED_ROW.remove();
    }
  }
}
