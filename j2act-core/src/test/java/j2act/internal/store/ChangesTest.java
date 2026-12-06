package j2act.internal.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import j2act.internal.signals.Runtime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * ADR 0037: a store's changes between two snapshots, applied to a copy, leave it as the second, and the splice that
 * moves a list's elements runs what the index writes it stands for would run.
 */
class ChangesTest {

  public static class Row {
    private long id;
    private String label;

    Row() {
    }

    Row(long id, String label) {
      this.id = id;
      this.label = label;
    }

    public long getId() {
      return id;
    }

    public String getLabel() {
      return label;
    }
  }

  private final java.util.ArrayDeque<Runnable> microtasks = new java.util.ArrayDeque<>();
  private final Runtime rt = new Runtime(Runnable::run, microtasks::add);
  private final JavaShape shape = new JavaShape(rt);

  private final class Reader<T> {
    int runs;
    T last;

    Reader(Supplier<T> read) {
      rt.createRoot(owner -> {
        rt.<T>createEffect(prev -> read.get(), (value, prev) -> {
          runs++;
          last = value;
          return null;
        });
        return null;
      });
      rt.flush();
    }
  }

  private static List<Row> rows(Random random, int n, long[] next) {
    List<Row> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(new Row(++next[0], "r" + next[0]));
    }
    return out;
  }

  /** Readers of a list: each index's label, the length, and every label in order. */
  private List<Reader<Object>> readers(Object store, int indices) {
    List<Reader<Object>> out = new ArrayList<>();
    for (int i = 0; i < indices; i++) {
      int at = i;
      out.add(new Reader<>(() -> {
        @SuppressWarnings("unchecked") List<Row> l = (List<Row>) shape.value(store);
        return at < l.size() ? l.get(at).getLabel() : "-";
      }));
    }
    out.add(new Reader<>(() -> ((List<?>) shape.value(store)).size()));
    out.add(new Reader<>(() -> {
      StringBuilder b = new StringBuilder();
      @SuppressWarnings("unchecked") List<Row> l = (List<Row>) shape.value(store);
      for (Row r : l) {
        b.append(r.getLabel()).append(',');
      }
      return b.toString();
    }));
    return out;
  }

  @Test
  void aSpliceRunsWhatItsIndexWritesWould() {
    for (int seed = 0; seed < 200; seed++) {
      Random random = new Random(seed);
      long[] next = {0};
      List<Row> start = rows(random, random.nextInt(12), next);
      Object spliced = shape.create(new ArrayList<>(start));
      Object written = shape.create(new ArrayList<>(start));
      List<Reader<Object>> a = readers(spliced, 14);
      List<Reader<Object>> b = readers(written, 14);
      for (int step = 0; step < 6; step++) {
        int n = ((List<?>) shape.value(spliced)).size();
        int at = random.nextInt(n + 1);
        int count = random.nextInt(n - at + 1);
        Object[] items = rows(random, random.nextInt(4), next).toArray();
        shape.<List<Row>>update(spliced, d -> rt.storeSplice(((StoreView) d).target(), at, count, items));
        List<Row> now = new ArrayList<>(start.size());
        shape.<List<Row>>update(written, d -> {
          // What Solid's store does for a splice: each index from at written, then the length.
          List<Row> was = new ArrayList<>(d);
          List<Row> want = new ArrayList<>(was.subList(0, at));
          for (Object item : items) {
            want.add((Row) item);
          }
          want.addAll(was.subList(at + count, was.size()));
          for (int i = at; i < Math.min(was.size(), want.size()); i++) {
            d.set(i, want.get(i));
          }
          for (int i = was.size(); i < want.size(); i++) {
            d.add(want.get(i));
          }
          while (d.size() > want.size()) {
            d.remove(d.size() - 1);
          }
          now.addAll(want);
        });
        rt.flush();
        for (int r = 0; r < a.size(); r++) {
          assertEquals(b.get(r).last, a.get(r).last, "seed " + seed + " step " + step + " reader " + r);
          assertEquals(b.get(r).runs, a.get(r).runs, "seed " + seed + " step " + step + " reader " + r + " runs");
        }
      }
    }
  }

  private static String labels(List<?> list) {
    StringBuilder b = new StringBuilder();
    for (Object o : list) {
      Row r = (Row) o;
      b.append(r.getId()).append(':').append(r.getLabel()).append(',');
    }
    return b.toString();
  }

  public static class Node {
    private String label;
    private Node next;

    public String getLabel() {
      return label;
    }

    public void setLabel(String label) {
      this.label = label;
    }

    public Node getNext() {
      return next;
    }

    public void setNext(Node next) {
      this.next = next;
    }
  }

  /**
   * A cycle is built anew in each snapshot, and changes cannot point back up at an object above them: the whole value
   * goes, where descending into it would never end.
   */
  @Test
  void aCycleGoesWhole() {
    Node a = new Node();
    Node b = new Node();
    a.setLabel("a");
    b.setLabel("b");
    a.setNext(b);
    b.setNext(a);
    Object store = shape.create(a);
    Object before = shape.snapshot(store);
    shape.<Node>update(store, d -> d.getNext().setLabel("b2"));
    rt.flush();
    Object after = shape.snapshot(store);
    assertNull(Changes.between(before, after, JavaShape.ROW_KEY));

    Node self = new Node();
    self.setLabel("self");
    self.setNext(self);
    Object alone = shape.create(self);
    Object was = shape.snapshot(alone);
    shape.<Node>update(alone, d -> d.setLabel("self2"));
    rt.flush();
    assertNull(Changes.between(was, shape.snapshot(alone), JavaShape.ROW_KEY));
  }

  public static class Tree {
    private String label;
    private List<Leaf> leaves = new ArrayList<>();

    public String getLabel() {
      return label;
    }

    public void setLabel(String label) {
      this.label = label;
    }

    public List<Leaf> getLeaves() {
      return leaves;
    }

    public void setLeaves(List<Leaf> leaves) {
      this.leaves = leaves;
    }
  }

  public static class Leaf {
    private String label;
    private Tree owner;

    public String getLabel() {
      return label;
    }

    public void setLabel(String label) {
      this.label = label;
    }

    public Tree getOwner() {
      return owner;
    }

    public void setOwner(Tree owner) {
      this.owner = owner;
    }
  }

  /**
   * A cycle through what goes whole, a list's element or a map's new value pointing back at what holds it: written
   * whole into a copy, it would point at after's object, not the copy's, so the whole value goes.
   */
  @Test
  void aCycleThroughWhatGoesWholeGoesWhole() {
    Tree tree = new Tree();
    tree.setLabel("t");
    Leaf first = new Leaf();
    first.setLabel("1");
    first.setOwner(tree);
    tree.getLeaves().add(first);
    Object store = shape.create(tree);
    Object before = shape.snapshot(store);
    shape.<Tree>update(store, d -> {
      Leaf second = new Leaf();
      second.setLabel("2");
      second.setOwner(d);
      d.getLeaves().add(second);
    });
    rt.flush();
    assertNull(Changes.between(before, shape.snapshot(store), JavaShape.ROW_KEY));
  }

  /**
   * An object the store holds as one value (withStoreOpaque) is never looked into: another one in its place goes whole,
   * since the copy has nothing below it to change.
   */
  @Test
  void anOpaqueValueReplacedGoesWhole() {
    shape.opaque(o -> o instanceof Row);
    java.util.Map<String, Row> initial = new java.util.LinkedHashMap<>();
    initial.put("item", new Row(1, "a"));
    Object store = shape.create(new java.util.LinkedHashMap<>(initial));
    Object copy = shape.create(new java.util.LinkedHashMap<>(initial));
    Object before = shape.snapshot(store);
    shape.<java.util.Map<String, Row>>update(store, d -> d.put("item", new Row(1, "b")));
    rt.flush();
    Changes changes = Changes.between(before, shape.snapshot(store), JavaShape.ROW_KEY, shape::opaque);
    assertNotNull(changes);
    shape.<java.util.Map<String, Row>>update(copy, d -> changes.applyTo(shape, d, new Changes.Run(shape)));
    rt.flush();
    @SuppressWarnings("unchecked") java.util.Map<String, Row> has = (java.util.Map<String, Row>) shape.value(copy);
    assertEquals("b", has.get("item").getLabel());
  }

  /**
   * One list under two keys. A copy holds it the same way, as one object, so what goes into it shows under both keys:
   * the store replacing the list under one key leaves the other's as it was on the copy too, and the store adding to
   * the list itself adds once under both.
   */
  @Test
  void aListUnderTwoKeysChangesOnTheCopyAsInTheStore() {
    java.util.function.BiConsumer<String, java.util.function.Consumer<java.util.Map<String, List<String>>>> check =
      (what, write) -> {
        Supplier<java.util.Map<String, List<String>>> initial = () -> {
          List<String> shared = new ArrayList<>(List.of("x"));
          java.util.Map<String, List<String>> m = new java.util.LinkedHashMap<>();
          m.put("a", shared);
          m.put("b", shared);
          return m;
        };
        Object store = shape.create(initial.get());
        Object copy = shape.create(initial.get());
        Object before = shape.snapshot(store);
        shape.update(store, write);
        rt.flush();
        Changes changes = Changes.between(before, shape.snapshot(store), JavaShape.ROW_KEY);
        assertNotNull(changes, what);
        shape.<java.util.Map<String, List<String>>>update(copy, d -> changes.applyTo(shape, d, new Changes.Run(shape)));
        rt.flush();
        assertEquals(String.valueOf(shape.snapshot(store)), String.valueOf(shape.snapshot(copy)), what);
      };
    check.accept("replaced under one key", d -> d.put("a", new ArrayList<>(List.of("y"))));
    check.accept("added to in place", d -> d.get("a").add("y"));
  }

  /**
   * A map or set replaced by another kind, or one sorted another way: the copy, changed by puts, would keep its own
   * kind and order, so the whole value goes, and asking one of the other's keys fails nothing.
   */
  @Test
  void aMapOrSetOfAnotherKindGoesWhole() {
    java.util.Map<String, String> withNull = new java.util.LinkedHashMap<>();
    withNull.put(null, "n");
    java.util.Map<String, Object> before = new java.util.LinkedHashMap<>();
    before.put("m", withNull);
    java.util.Map<String, Object> after = new java.util.LinkedHashMap<>();
    after.put("m", new java.util.TreeMap<>(java.util.Map.of("k", "v")));
    Changes map = Changes.between(before, after, JavaShape.ROW_KEY);
    assertTrue(map != null && map.size() == 1, "the map under m is written whole");

    java.util.TreeSet<String> reverse = new java.util.TreeSet<>(java.util.Comparator.reverseOrder());
    reverse.add("a");
    java.util.TreeSet<String> natural = new java.util.TreeSet<>(List.of("a", "b"));
    assertNull(Changes.between(reverse, natural, JavaShape.ROW_KEY), "another order: the whole set");
    assertNull(Changes.between(new java.util.HashSet<>(List.of("a")), new java.util.LinkedHashSet<>(List.of("a", "b")),
      JavaShape.ROW_KEY), "another kind of set: the whole set");
    java.util.TreeSet<String> more = new java.util.TreeSet<>(java.util.Comparator.reverseOrder());
    more.addAll(List.of("a", "0"));
    assertNotNull(Changes.between(reverse, more, JavaShape.ROW_KEY), "the same order, a key at its end: a change");
  }

  public static class Member {
    private long id;
    private String label;

    Member() {
    }

    Member(long id, String label) {
      this.id = id;
      this.label = label;
    }

    public long getId() {
      return id;
    }

    public String getLabel() {
      return label;
    }

    @Override public boolean equals(Object o) {
      return o instanceof Member && ((Member) o).id == id;
    }

    @Override public int hashCode() {
      return Long.hashCode(id);
    }
  }

  /**
   * A set member replaced by another object its equals calls the same, as one compared by id: membership cannot say
   * what else changed, so the whole set goes. A set whose members stayed the very objects has no changes.
   */
  @Test
  void aSetMemberReplacedByAnEqualOneGoesWhole() {
    Member old = new Member(1, "old");
    java.util.Set<Member> before = new java.util.HashSet<>(java.util.List.of(old));
    assertNull(Changes.between(before, new java.util.HashSet<>(java.util.List.of(new Member(1, "new"))), JavaShape.ROW_KEY));
    Changes same = Changes.between(before, new java.util.HashSet<>(java.util.List.of(old)), JavaShape.ROW_KEY);
    assertNotNull(same);
    assertTrue(same.isEmpty(), "the very member, nothing changed");
  }

  /** The same for a map's key: the copy would keep the key it had. */
  @Test
  void aMapKeyReplacedByAnEqualOneGoesWhole() {
    Member old = new Member(1, "old");
    java.util.Map<Member, String> before = new java.util.HashMap<>(java.util.Map.of(old, "x"));
    assertNull(Changes.between(before, new java.util.HashMap<>(java.util.Map.of(new Member(1, "new"), "x")),
      JavaShape.ROW_KEY));
    Changes same = Changes.between(before, new java.util.HashMap<>(java.util.Map.of(old, "y")), JavaShape.ROW_KEY);
    assertNotNull(same);
    assertTrue(!same.isEmpty(), "the value changed under the very key");
  }

  /** A list edited at random, as a room is: what the changes make of a copy is what the store has. */
  @Test
  void changesMakeTheCopyWhatTheStoreHas() {
    java.util.function.Function<Object, Object> id = r -> r instanceof Row ? ((Row) r).getId() : null;
    for (int seed = 0; seed < 300; seed++) {
      Random random = new Random(seed);
      long[] next = {0};
      List<Row> before = rows(random, random.nextInt(15), next);
      Object copy = shape.create(new ArrayList<>(before));
      List<Reader<Object>> readers = readers(copy, 4);
      for (int step = 0; step < 8; step++) {
        List<Row> after = new ArrayList<>(before);
        int edits = 1 + random.nextInt(3);
        for (int e = 0; e < edits; e++) {
          int kind = random.nextInt(5);
          if (kind == 0 || after.isEmpty()) {
            after.add(random.nextInt(after.size() + 1), new Row(++next[0], "r" + next[0]));
          } else if (kind == 1) {
            after.remove(random.nextInt(after.size()));
          } else if (kind == 2) {
            int i = random.nextInt(after.size());
            after.set(i, new Row(after.get(i).getId(), after.get(i).getLabel() + "'"));
          } else if (kind == 3) {
            Row moved = after.remove(random.nextInt(after.size()));
            after.add(random.nextInt(after.size() + 1), moved);
          } else {
            java.util.Collections.shuffle(after, random);
          }
        }
        Changes changes = Changes.between(before, after, id);
        assertNotNull(changes);
        shape.<List<Row>>update(copy, d -> changes.applyTo(shape, d, new Changes.Run(shape)));
        rt.flush();
        @SuppressWarnings("unchecked") List<Row> has = (List<Row>) shape.value(copy);
        assertEquals(labels(after), labels(has), "seed " + seed + " step " + step);
        before = after;
      }
      // The readers read what the copy has.
      assertEquals(((List<?>) shape.value(copy)).size(), readers.get(4).last);
    }
  }

  /**
   * An insertion-ordered map or set keeps its order on a copy that applies the changes, or the changes are the whole
   * value: a key that came before one that stayed, or a reordering, cannot be given by puts and removes.
   */
  @Test
  void orderedMapsAndSetsKeepTheirOrderOrGoWhole() {
    java.util.function.Function<Object, Object> id = r -> null;
    java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<>();
    map.put("a", "1");
    map.put("c", "3");
    java.util.LinkedHashMap<String, String> inserted = new java.util.LinkedHashMap<>();
    inserted.put("a", "1");
    inserted.put("b", "2");
    inserted.put("c", "3");
    assertEquals(null, Changes.between(map, inserted, id), "a key before one that stayed: the whole map");
    java.util.LinkedHashMap<String, String> appended = new java.util.LinkedHashMap<>(map);
    appended.put("d", "4");
    Changes changes = Changes.between(map, appended, id);
    assertNotNull(changes, "a key at the end is a change");
    Object copy = shape.create(new java.util.LinkedHashMap<>(map));
    shape.<java.util.Map<String, String>>update(copy, d -> changes.applyTo(shape, d, new Changes.Run(shape)));
    rt.flush();
    assertEquals(List.of("a", "c", "d"), new ArrayList<>(((java.util.Map<?, ?>) shape.value(copy)).keySet()));

    java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>(List.of("a", "c"));
    assertEquals(null, Changes.between(set, new java.util.LinkedHashSet<>(List.of("a", "b", "c")), id),
      "a member before one that stayed: the whole set");
    assertEquals(null, Changes.between(set, new java.util.LinkedHashSet<>(List.of("c", "a")), id),
      "a reordering: the whole set");
    assertNotNull(Changes.between(set, new java.util.LinkedHashSet<>(List.of("a", "c", "d")), id));
  }

  /**
   * A sorted map or set: a key that lands between others is the whole value, since a copy over the wire holds an
   * insertion-ordered one and would put it last; one that lands last is a change, which keeps the sorted kind.
   */
  @Test
  void sortedMapsAndSetsKeepTheirOrderOrGoWhole() {
    java.util.function.Function<Object, Object> id = r -> null;
    java.util.TreeMap<String, String> map = new java.util.TreeMap<>(java.util.Map.of("a", "1", "c", "3"));
    java.util.TreeMap<String, String> inserted = new java.util.TreeMap<>(map);
    inserted.put("b", "2");
    assertEquals(null, Changes.between(map, inserted, id), "a key between two: the whole map");
    java.util.TreeMap<String, String> appended = new java.util.TreeMap<>(map);
    appended.put("d", "4");
    Changes changes = Changes.between(map, appended, id);
    assertNotNull(changes, "a key at the end is a change");
    Object onto = changes.onto(map);
    assertEquals(java.util.TreeMap.class, onto.getClass());
    assertEquals(List.of("a", "c", "d"), new ArrayList<>(((java.util.Map<?, ?>) onto).keySet()));
    Object overWire = changes.onto(new java.util.LinkedHashMap<>(map));
    assertEquals(List.of("a", "c", "d"), new ArrayList<>(((java.util.Map<?, ?>) overWire).keySet()));

    java.util.TreeSet<String> set = new java.util.TreeSet<>(java.util.Comparator.reverseOrder());
    set.addAll(List.of("c", "e"));
    java.util.TreeSet<String> between = new java.util.TreeSet<>(set);
    between.add("d");
    assertEquals(null, Changes.between(set, between, id), "a member between two: the whole set");
    java.util.TreeSet<String> last = new java.util.TreeSet<>(set);
    last.add("a");
    Object setOnto = Changes.between(set, last, id).onto(set);
    assertEquals(List.of("e", "c", "a"), new ArrayList<>((java.util.Set<?>) setOnto), "the comparator stays");
  }

  /** A post and a delete: one splice each, and what read other rows runs not at all. */
  @Test
  void aPostAndADeleteAreASpliceEach() {
    java.util.function.Function<Object, Object> id = r -> ((Row) r).getId();
    long[] next = {0};
    List<Row> before = rows(new Random(1), 100, next);
    List<Row> after = new ArrayList<>(before);
    after.remove(1);
    after.add(new Row(++next[0], "new"));
    Changes changes = Changes.between(before, after, id);
    assertEquals(2, changes.size());
    Object copy = shape.create(new ArrayList<>(before));
    Reader<Object> first = new Reader<>(() -> ((Row) ((List<?>) shape.value(copy)).get(0)).getLabel());
    Reader<Object> size = new Reader<>(() -> ((List<?>) shape.value(copy)).size());
    shape.<List<Row>>update(copy, d -> changes.applyTo(shape, d, new Changes.Run(shape)));
    rt.flush();
    assertEquals(1, first.runs, "what read a row that stayed where it was runs not at all");
    assertEquals(1, size.runs, "one went and one came: the size is the same");
    @SuppressWarnings("unchecked") List<Row> has = (List<Row>) shape.value(copy);
    assertTrue(labels(has).endsWith(",101:new,"), labels(has));
  }

  /**
   * A copy lives in a graph of its own, as a page's does, and holds an object at two places only where the store
   * does: a list the store moved to another key, while a new one took its place, is two lists on the copy too, though
   * the copy still reads the first under its old key.
   */
  @Test
  @SuppressWarnings("unchecked")
  void aListMovedToAnotherKeyIsItsOwnOnTheCopy() {
    Runtime copyRt = new Runtime(Runnable::run, x -> { });
    JavaShape copyShape = new JavaShape(copyRt);
    java.util.Map<String, List<String>> initial = new java.util.LinkedHashMap<>();
    initial.put("a", new ArrayList<>(List.of("x")));
    Object store = shape.create(initial);
    Object[] before = {shape.snapshot(store)};
    Object copy = copyShape.create(copyShape.detach(before[0], false));
    List<Object> reading = new ArrayList<>();
    java.util.function.BiConsumer<String, java.util.function.Consumer<java.util.Map<String, List<String>>>> step =
      (what, write) -> {
        shape.update(store, write);
        rt.flush();
        Object after = shape.snapshot(store);
        Changes changes = Changes.between(before[0], after, JavaShape.ROW_KEY);
        assertNotNull(changes, what);
        copyShape.<java.util.Map<String, List<String>>>update(copy, d -> {
          Changes.Run run = new Changes.Run(copyShape);
          changes.applyTo(copyShape, d, run);
          run.close();
        });
        copyRt.flush();
        assertEquals(String.valueOf(after), String.valueOf(copyShape.snapshot(copy)), what);
        // What a page reads stays read, so the copy's records live on as a page's do.
        for (Object key : ((java.util.Map<?, ?>) after).keySet()) {
          reading.add(copyRt.untrack(() -> ((java.util.Map<Object, Object>) copy).get(key)));
        }
        before[0] = after;
      };
    step.accept("a list put under b", d -> d.put("b", new ArrayList<>(List.of("y"))));
    step.accept("b's list moved to c, a new one under b", d -> {
      List<String> moved = d.get("b");
      d.put("b", new ArrayList<>(List.of("z")));
      d.put("c", moved);
    });
    step.accept("the moved list changed", d -> d.get("c").add("w"));
    assertTrue(reading.size() > 0);
  }

  /**
   * Where the store holds one object at two places, so does a copy that took its changes: one list put under two
   * keys in one revision, and a list put under another key besides its own in a later one, as a copy that took the
   * whole snapshot at once holds them.
   */
  @Test
  @SuppressWarnings("unchecked")
  void oneListAtTwoPlacesIsOneOnTheCopy() {
    Runtime copyRt = new Runtime(Runnable::run, x -> { });
    JavaShape copyShape = new JavaShape(copyRt);
    java.util.Map<String, List<String>> initial = new java.util.LinkedHashMap<>();
    initial.put("a", new ArrayList<>(List.of("x")));
    Object store = shape.create(initial);
    Object[] before = {shape.snapshot(store)};
    java.util.Map<Object, Object> copies = new java.util.IdentityHashMap<>();
    Object copy = copyShape.create(copyShape.detach(before[0], false, copies));
    java.util.function.BiConsumer<String, java.util.function.Consumer<java.util.Map<String, List<String>>>> step =
      (what, write) -> {
        shape.update(store, write);
        rt.flush();
        Object after = shape.snapshot(store);
        Changes changes = Changes.between(before[0], after, JavaShape.ROW_KEY);
        assertNotNull(changes, what);
        copyShape.<java.util.Map<String, List<String>>>update(copy, d -> {
          Changes.Run run = new Changes.Run(copyShape, copies);
          changes.applyTo(copyShape, d, run);
          run.close();
        });
        copyRt.flush();
        assertEquals(shared(after), shared(copyShape.snapshot(copy)), what);
        before[0] = after;
      };
    java.util.function.BiPredicate<String, String> one = (k1, k2) -> {
      java.util.Map<?, ?> has = (java.util.Map<?, ?>) copyShape.snapshot(copy);
      return has.get(k1) == has.get(k2);
    };
    step.accept("one new list under b and c", d -> {
      List<String> list = new ArrayList<>(List.of("p"));
      d.put("b", list);
      d.put("c", list);
    });
    assertTrue(one.test("b", "c"), "one list in one revision");
    step.accept("changed under b", d -> d.get("b").add("q"));
    assertTrue(one.test("b", "c"), "changed under one key, still one");
    step.accept("a's list under e too", d -> d.put("e", d.get("a")));
    assertTrue(one.test("a", "e"), "one list over two revisions");
    step.accept("changed under e", d -> d.get("e").add("y"));
    assertEquals("[x, y]", String.valueOf(((java.util.Map<?, ?>) copyShape.snapshot(copy)).get("a")));
    step.accept("two empty lists", d -> {
      d.put("f", new ArrayList<>());
      d.put("g", new ArrayList<>());
    });
    step.accept("f's list onto g, an equal one", d -> d.put("g", d.get("f")));
    assertTrue(one.test("f", "g"), "one list where an equal one was");
    step.accept("g's list under h, a new one under g", d -> {
      d.put("h", d.get("g"));
      d.put("g", new ArrayList<>(List.of("n")));
    });
    assertTrue(!one.test("g", "h") && one.test("f", "h"), "the list that moved on is not the one that came");
    step.accept("changed under f", d -> d.get("f").add("z"));
  }

  /** What a map holds, and which of its keys hold one object. */
  private static String shared(Object map) {
    java.util.Map<?, ?> m = (java.util.Map<?, ?>) map;
    StringBuilder b = new StringBuilder(String.valueOf(m));
    List<Object> keys = new ArrayList<>(m.keySet());
    for (int i = 0; i < keys.size(); i++) {
      for (int j = i + 1; j < keys.size(); j++) {
        if (m.get(keys.get(i)) == m.get(keys.get(j))) {
          b.append(' ').append(keys.get(i)).append('=').append(keys.get(j));
        }
      }
    }
    return b.toString();
  }

  /**
   * Random writes to a map of lists, lists put under other keys among them, against plain Java maps and lists, and a
   * copy that applies each revision's changes: both hold what Java holds, one list at two places included, also with
   * the records of what nothing reads collected between writes (seeds: -Dchanges.seeds).
   */
  @Test
  void randomWritesHoldWhatJavaHoldsOnTheStoreAndOnACopy() {
    int seeds = Integer.getInteger("changes.seeds", 300);
    for (int seed = 0; seed < seeds; seed++) {
      String failed = randomWrites(seed, seed % 20 == 0);
      if (failed != null) {
        throw new AssertionError("seed " + seed + ": " + failed);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static String randomWrites(long seed, boolean collect) {
    java.util.Random r = new java.util.Random(seed);
    Runtime srcRt = new Runtime(Runnable::run, x -> { });
    JavaShape src = new JavaShape(srcRt);
    Runtime copyRt = new Runtime(Runnable::run, x -> { });
    JavaShape copyShape = new JavaShape(copyRt);
    java.util.Map<String, List<String>> model = new java.util.LinkedHashMap<>();
    java.util.Map<String, List<String>> initial = new java.util.LinkedHashMap<>();
    initial.put("k0", new ArrayList<>(List.of("a")));
    model.put("k0", new ArrayList<>(List.of("a")));
    Object store = src.create(initial);
    Object before = src.snapshot(store);
    java.util.Map<Object, Object> copies = new java.util.IdentityHashMap<>();
    Object copy = copyShape.create(copyShape.detach(before, false, copies));
    List<Object> read = new ArrayList<>();
    int n = 0;
    for (int step = 0; step < 40; step++) {
      List<java.util.function.Consumer<java.util.Map<String, List<String>>>> writes = new ArrayList<>();
      for (int o = 1 + r.nextInt(3); o > 0; o--) {
        String k = "k" + r.nextInt(4);
        String k2 = "k" + r.nextInt(4);
        String v = "v" + n++;
        List<String> at = model.get(k);
        switch (r.nextInt(6)) {
          case 0:
            model.put(k, new ArrayList<>(List.of(v)));
            writes.add(d -> d.put(k, new ArrayList<>(List.of(v))));
            break;
          case 1:
            if (at != null) {
              model.put(k2, at);
              writes.add(d -> d.put(k2, d.get(k)));
            }
            break;
          case 2:
            if (at != null) {
              at.add(v);
              writes.add(d -> d.get(k).add(v));
            }
            break;
          case 3:
            if (at != null && !at.isEmpty()) {
              at.set(0, v);
              writes.add(d -> d.get(k).set(0, v));
            }
            break;
          case 4:
            if (at != null) {
              model.remove(k);
              writes.add(d -> d.remove(k));
            }
            break;
          default:
            if (at != null && !at.isEmpty()) {
              at.remove(0);
              writes.add(d -> d.get(k).remove(0));
            }
        }
      }
      src.<java.util.Map<String, List<String>>>update(store, d -> writes.forEach(w -> w.accept(d)));
      srcRt.flush();
      if (r.nextInt(3) == 0) {
        String k = "k" + r.nextInt(4);
        read.add(srcRt.untrack(() -> ((java.util.Map<String, Object>) store).get(k)));
      }
      if (r.nextInt(4) == 0) {
        read.clear();
      }
      if (collect) {
        System.gc();
      }
      Object after = src.snapshot(store);
      if (!shared(after).equals(shared(model))) {
        return "step " + step + ": the store has " + shared(after) + ", Java " + shared(model);
      }
      Changes changes = Changes.between(before, after, JavaShape.ROW_KEY);
      if (changes != null) {
        copyShape.<java.util.Map<String, List<String>>>update(copy, d -> {
          Changes.Run run = new Changes.Run(copyShape, copies);
          changes.applyTo(copyShape, d, run);
          run.close();
        });
      } else {
        copyShape.set(copy, copyShape.detach(after, false, copies));
      }
      copyRt.flush();
      if (collect) {
        System.gc();
      }
      Object has = copyShape.snapshot(copy);
      if (!shared(has).equals(shared(model))) {
        return "step " + step + ": the copy has " + shared(has) + ", Java " + shared(model);
      }
      before = after;
    }
    return null;
  }
}
