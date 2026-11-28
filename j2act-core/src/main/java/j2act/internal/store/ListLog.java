package j2act.internal.store;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * What the changes a copy applied did to one of its lists (ADR 0036, 0037): for each derive that wrote it, the backing
 * it had, the backing it staged, and in order the splices and the places whose element changed. A keyed list that last
 * read the list at one of those backings moves its rows by what came after, instead of reading every element. Kept for
 * a few derives; lane-only, the copy's. Public for the engine, not API.
 */
public final class ListLog {

  /** One derive's writes of the list. */
  public static final class Entry {
    final Object from;
    Object to;
    /** In order: {at, count, inserted} for a splice, {at, -1, 0} for an element changed in place. */
    final List<int[]> ops = new ArrayList<>(2);

    Entry(Object from) {
      this.from = from;
    }

    void splice(int at, int count, int inserted) {
      if (count > 0 || inserted > 0) {
        ops.add(new int[] {at, count, inserted});
      }
    }

    void changed(int at) {
      ops.add(new int[] {at, -1, 0});
    }

    /** What it did, in order: {at, count, inserted} for a splice, {at, -1, 0} for an element changed in place. */
    public List<int[]> ops() {
      return ops;
    }
  }

  /**
   * Where the places that came or changed stand after ops, ascending: what a run that follows them has to look at, worked
   * out from the ops alone, not by looking at the list.
   */
  public static int[] placed(List<int[]> ops) {
    List<Integer> holes = new ArrayList<>();
    for (int[] op : ops) {
      int at = op[0];
      if (op[1] < 0) {
        if (!holes.contains(at)) {
          holes.add(at);
        }
        continue;
      }
      int count = op[1];
      int inserted = op[2];
      List<Integer> moved = new ArrayList<>(holes.size() + inserted);
      for (int h : holes) {
        if (h < at) {
          moved.add(h);
        } else if (h >= at + count) {
          moved.add(h + inserted - count);
        }
      }
      for (int i = 0; i < inserted; i++) {
        moved.add(at + i);
      }
      holes = moved;
    }
    int[] out = new int[holes.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = holes.get(i);
    }
    java.util.Arrays.sort(out);
    return out;
  }

  private static final int KEPT = 16;
  private final ArrayDeque<Entry> entries = new ArrayDeque<>();

  void add(Entry entry) {
    entries.addLast(entry);
    if (entries.size() > KEPT) {
      entries.removeFirst();
    }
  }

  /**
   * The entries that took the list from backing from to backing to, in order: empty when they are the same, null when
   * the log does not hold such a chain, as when something else wrote the list in between.
   */
  public List<Entry> between(Object from, Object to) {
    if (from == to) {
      return java.util.Collections.emptyList();
    }
    List<Entry> out = null;
    Object at = from;
    for (Entry e : entries) {
      if (out == null && e.from == from) {
        out = new ArrayList<>();
      }
      if (out != null) {
        if (e.from != at) {
          return null;
        }
        out.add(e);
        at = e.to;
        if (at == to) {
          return out;
        }
      }
    }
    return null;
  }

}
