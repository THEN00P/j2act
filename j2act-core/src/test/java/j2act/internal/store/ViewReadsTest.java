package j2act.internal.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import j2act.internal.signals.Runtime;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * ADR 0037: a click is checked against what its page read of a shared store as it rendered, so every way to read a
 * store's map, set or list says what it read. Each read method java.util gives them is called here, as a page's render
 * would, and fails if it told the check nothing: a read method that forgets lets a click through on data that changed.
 */
class ViewReadsTest {

  private final java.util.ArrayDeque<Runnable> microtasks = new java.util.ArrayDeque<>();
  private final Runtime rt = new Runtime(Runnable::run, microtasks::add);
  private final JavaShape shape = new JavaShape(rt);

  /** What changes a collection, and what compares views by identity, as the store's views do: neither reads. */
  private static final Set<String> NOT_READS = Set.of("add", "addAll", "remove", "removeAll", "retainAll", "removeIf",
    "clear", "set", "sort", "replaceAll", "put", "putAll", "putIfAbsent", "replace", "computeIfAbsent",
    "computeIfPresent", "compute", "merge", "addFirst", "addLast", "removeFirst", "removeLast", "putFirst", "putLast",
    "pollFirstEntry", "pollLastEntry", "equals", "hashCode");

  @Test
  void everyReadOfAMapSaysWhatItRead() {
    Map<String, String> map = new LinkedHashMap<>();
    map.put("a", "1");
    map.put("b", "2");
    everyRead(shape.value(shape.create(map)), Map.class, "a");
  }

  @Test
  void everyReadOfASetSaysWhatItRead() {
    everyRead(shape.value(shape.create(new LinkedHashSet<>(List.of("a", "b")))), Set.class, "a");
  }

  @Test
  void everyReadOfAListSaysWhatItRead() {
    everyRead(shape.value(shape.create(new ArrayList<>(List.of("a", "b")))), List.class, "a");
  }

  /** What each read says: asking for a key says whether it is there, size() says how many, a walk each it gave. */
  @Test
  void readsSayWhatTheyDependOn() {
    Map<String, String> map = new TreeMap<>(Map.of("a", "1", "b", "2"));
    Map<?, ?> view = (Map<?, ?>) shape.value(shape.create(map));
    assertEquals(List.of(JavaShape.Reads.HAS), kinds(() -> view.containsKey("a")));
    assertEquals(List.of(JavaShape.Reads.SIZE), kinds(view::size));
    Set<?> set = (Set<?>) shape.value(shape.create(new LinkedHashSet<>(List.of("a", "b"))));
    assertEquals(List.of(JavaShape.Reads.HAS, JavaShape.Reads.HAS), kinds(() -> new ArrayList<>(set)),
      "a copy reads each member, not how many");
    List<?> list = (List<?>) shape.value(shape.create(new ArrayList<>(List.of("a", "b"))));
    assertEquals(List.of(JavaShape.Reads.VALUE, JavaShape.Reads.VALUE), kinds(() -> new ArrayList<>(list)),
      "a copy reads each element, not how many: a post holds up no click on another message");
    assertEquals(List.of(JavaShape.Reads.VALUE, JavaShape.Reads.VALUE), kinds(() -> {
      for (Object e : list) {
        e.hashCode();
      }
    }));
    assertEquals(List.of(JavaShape.Reads.SIZE), kinds(list::isEmpty));
  }

  private void everyRead(Object view, Class<?> api, Object present) {
    List<String> checked = new ArrayList<>();
    for (Method m : api.getMethods()) {
      if (Modifier.isStatic(m.getModifiers()) || NOT_READS.contains(m.getName())) {
        continue;
      }
      Object[] args = new Object[m.getParameterCount()];
      for (int i = 0; i < args.length; i++) {
        args[i] = sample(m.getParameterTypes()[i], i, present, m);
      }
      List<Integer> kinds = kinds(() -> {
        try {
          drain(m.invoke(view, args));
        } catch (ReflectiveOperationException e) {
          throw new IllegalStateException(m + " failed", e);
        }
      });
      assertTrue(!kinds.isEmpty(), m + " reads " + api.getSimpleName() + " without saying what it read");
      checked.add(m.getName());
    }
    assertTrue(checked.size() > 5, "checked " + checked);
  }

  /** What run read, by kind, as a page's render reads inside its effect. */
  private List<Integer> kinds(Runnable run) {
    List<Integer> kinds = new ArrayList<>();
    shape.reads((target, key, kind) -> kinds.add(kind));
    rt.createRoot(owner -> {
      rt.createEffect(prev -> {
        run.run();
        return null;
      }, (value, prev) -> null);
      return null;
    });
    rt.flush();
    shape.reads(null);
    return kinds;
  }

  /** Walks what a read gave back, as code that iterates it would. */
  private static void drain(Object result) {
    if (result instanceof Map) {
      drain(((Map<?, ?>) result).entrySet());
    } else if (result instanceof Iterable) {
      ((Iterable<?>) result).forEach(e -> { });
    } else if (result instanceof Iterator) {
      ((Iterator<?>) result).forEachRemaining(e -> { });
    } else if (result instanceof java.util.Spliterator) {
      ((java.util.Spliterator<?>) result).forEachRemaining(e -> { });
    } else if (result instanceof java.util.stream.BaseStream) {
      ((java.util.stream.BaseStream<?, ?>) result).iterator().forEachRemaining(e -> { });
    }
  }

  /** An argument for parameter i of m: the int ones count up, so subList(0, 1) holds the element. */
  private static Object sample(Class<?> type, int i, Object present, Method m) {
    if (type == Object.class) {
      return present;
    }
    if (type == int.class) {
      return i;
    }
    if (type == Collection.class) {
      return List.of(present);
    }
    if (type == Object[].class) {
      return new Object[0];
    }
    if (type == java.util.function.IntFunction.class) {
      return (java.util.function.IntFunction<Object[]>) Object[]::new;
    }
    if (type == java.util.function.Consumer.class) {
      return (java.util.function.Consumer<Object>) e -> { };
    }
    if (type == java.util.function.BiConsumer.class) {
      return (java.util.function.BiConsumer<Object, Object>) (k, v) -> { };
    }
    return fail("ViewReadsTest has no sample for a " + type + " of " + m + ": add one");
  }
}
