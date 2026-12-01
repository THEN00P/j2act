package j2act.internal.store;

import java.util.AbstractList;
import java.util.Collection;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.RandomAccess;

/**
 * A list whose copy costs nothing (ADR 0036, 0037): a counted tree of chunks of at most 32 elements, which a copy
 * (fork) shares until either side writes, and then only the chunks on the way to what it writes are copied. Reading,
 * writing, inserting and removing at any index take a few steps down the tree, not a shift of everything after it, so
 * a list of rows that changes in one place costs that place, however long it is. A list in its own right otherwise,
 * equal to any list with the same elements. Not thread-safe, as an ArrayList is not; public for the engine, not API.
 */
public final class Vec<E> extends AbstractList<E> implements RandomAccess {

  private static final int MAX = 32;

  /** What this list may write in place: nodes made with its token. A fork gives both lists new ones. */
  private Object edit = new Object();
  private Node root;
  private int size;

  private abstract static class Node {
    Object edit;
    int n;
  }

  private static final class Leaf extends Node {
    final Object[] items;

    Leaf(Object edit, Object[] items, int n) {
      this.edit = edit;
      this.items = items;
      this.n = n;
    }
  }

  private static final class Branch extends Node {
    final Node[] kids;
    /** Each kid's element count. */
    final int[] sizes;

    Branch(Object edit, Node[] kids, int[] sizes, int n) {
      this.edit = edit;
      this.kids = kids;
      this.sizes = sizes;
      this.n = n;
    }
  }

  public Vec() {
    root = new Leaf(edit, new Object[MAX], 0);
  }

  /** A list of these elements, in their order. */
  public Vec(Collection<? extends E> elements) {
    this();
    for (E e : elements) {
      add(e);
    }
  }

  /** A copy, at once: both share every chunk until one of them writes it. */
  public Vec<E> fork() {
    Vec<E> copy = new Vec<>(root, size);
    edit = new Object();
    return copy;
  }

  private Vec(Node root, int size) {
    this.root = root;
    this.size = size;
  }

  /** This list holds what other holds from now on, as a fork of it would, at once. */
  public void become(Vec<? extends E> other) {
    root = other.root;
    size = other.size;
    edit = new Object();
    other.edit = new Object();
  }

  @Override public int size() {
    return size;
  }

  @SuppressWarnings("unchecked")
  @Override public E get(int index) {
    check(index, size);
    Node node = root;
    int i = index;
    while (node instanceof Branch) {
      Branch b = (Branch) node;
      int k = 0;
      while (i >= b.sizes[k]) {
        i -= b.sizes[k];
        k++;
      }
      node = b.kids[k];
    }
    return (E) ((Leaf) node).items[i];
  }

  private static void check(int index, int size) {
    if (index < 0 || index >= size) {
      throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
    }
  }

  // ---- writing: what is written is first made this list's own, on the way down

  private Leaf own(Leaf l) {
    return l.edit == edit ? l : new Leaf(edit, l.items.clone(), l.n);
  }

  private Branch own(Branch b) {
    return b.edit == edit ? b : new Branch(edit, b.kids.clone(), b.sizes.clone(), b.n);
  }

  @SuppressWarnings("unchecked")
  @Override public E set(int index, E element) {
    check(index, size);
    Object[] old = new Object[1];
    root = set(root, index, element, old);
    return (E) old[0];
  }

  private Node set(Node node, int i, Object element, Object[] old) {
    if (node instanceof Leaf) {
      Leaf l = own((Leaf) node);
      old[0] = l.items[i];
      l.items[i] = element;
      return l;
    }
    Branch b = own((Branch) node);
    int k = 0;
    while (i >= b.sizes[k]) {
      i -= b.sizes[k];
      k++;
    }
    b.kids[k] = set(b.kids[k], i, element, old);
    return b;
  }

  @Override public void add(int index, E element) {
    if (index < 0 || index > size) {
      throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
    }
    Node[] split = new Node[1];
    Node now = add(root, index, element, split);
    if (split[0] != null) {
      // The root split: a new root over both halves.
      Node[] kids = new Node[MAX];
      int[] sizes = new int[MAX];
      kids[0] = now;
      sizes[0] = count(now);
      kids[1] = split[0];
      sizes[1] = count(split[0]);
      now = new Branch(edit, kids, sizes, 2);
    }
    root = now;
    size++;
    modCount++;
  }

  @Override public boolean add(E element) {
    add(size, element);
    return true;
  }

  /** Inserts at i below node; a node that splits gives its right half in split[0]. */
  private Node add(Node node, int i, Object element, Node[] split) {
    if (node instanceof Leaf) {
      Leaf l = own((Leaf) node);
      if (l.n < MAX) {
        System.arraycopy(l.items, i, l.items, i + 1, l.n - i);
        l.items[i] = element;
        l.n++;
        return l;
      }
      // Full: halves, and the element goes into its half.
      int half = MAX / 2;
      Leaf right = new Leaf(edit, new Object[MAX], MAX - half);
      System.arraycopy(l.items, half, right.items, 0, MAX - half);
      java.util.Arrays.fill(l.items, half, MAX, null);
      l.n = half;
      if (i <= half) {
        add(l, i, element, new Node[1]);
      } else {
        add(right, i - half, element, new Node[1]);
      }
      split[0] = right;
      return l;
    }
    Branch b = own((Branch) node);
    int k = 0;
    while (k < b.n - 1 && i > b.sizes[k]) {
      i -= b.sizes[k];
      k++;
    }
    Node[] below = new Node[1];
    b.kids[k] = add(b.kids[k], i, element, below);
    b.sizes[k] = count(b.kids[k]);
    if (below[0] == null) {
      return b;
    }
    if (b.n < MAX) {
      System.arraycopy(b.kids, k + 1, b.kids, k + 2, b.n - k - 1);
      System.arraycopy(b.sizes, k + 1, b.sizes, k + 2, b.n - k - 1);
      b.kids[k + 1] = below[0];
      b.sizes[k + 1] = count(below[0]);
      b.n++;
      return b;
    }
    // A full branch halves too, with the new kid in its half.
    int half = MAX / 2;
    Branch right = new Branch(edit, new Node[MAX], new int[MAX], MAX - half);
    System.arraycopy(b.kids, half, right.kids, 0, MAX - half);
    System.arraycopy(b.sizes, half, right.sizes, 0, MAX - half);
    java.util.Arrays.fill(b.kids, half, MAX, null);
    java.util.Arrays.fill(b.sizes, half, MAX, 0);
    b.n = half;
    Branch into = k + 1 <= half ? b : right;
    int at = k + 1 <= half ? k + 1 : k + 1 - half;
    System.arraycopy(into.kids, at, into.kids, at + 1, into.n - at);
    System.arraycopy(into.sizes, at, into.sizes, at + 1, into.n - at);
    into.kids[at] = below[0];
    into.sizes[at] = count(below[0]);
    into.n++;
    split[0] = right;
    return b;
  }

  private static int count(Node node) {
    if (node instanceof Leaf) {
      return node.n;
    }
    Branch b = (Branch) node;
    int c = 0;
    for (int k = 0; k < b.n; k++) {
      c += b.sizes[k];
    }
    return c;
  }

  @SuppressWarnings("unchecked")
  @Override public E remove(int index) {
    check(index, size);
    Object[] old = new Object[1];
    Node now = remove(root, index, old);
    // A root of one kid gives way to it.
    while (now instanceof Branch && now.n == 1) {
      now = ((Branch) now).kids[0];
    }
    if (now instanceof Branch && now.n == 0) {
      now = new Leaf(edit, new Object[MAX], 0);
    }
    root = now;
    size--;
    modCount++;
    return (E) old[0];
  }

  private Node remove(Node node, int i, Object[] old) {
    if (node instanceof Leaf) {
      Leaf l = own((Leaf) node);
      old[0] = l.items[i];
      System.arraycopy(l.items, i + 1, l.items, i, l.n - i - 1);
      l.items[--l.n] = null;
      return l;
    }
    Branch b = own((Branch) node);
    int k = 0;
    while (i >= b.sizes[k]) {
      i -= b.sizes[k];
      k++;
    }
    b.kids[k] = remove(b.kids[k], i, old);
    b.sizes[k]--;
    if (b.sizes[k] == 0) {
      // An empty kid goes.
      System.arraycopy(b.kids, k + 1, b.kids, k, b.n - k - 1);
      System.arraycopy(b.sizes, k + 1, b.sizes, k, b.n - k - 1);
      b.n--;
      b.kids[b.n] = null;
      b.sizes[b.n] = 0;
    } else {
      merge(b, k);
    }
    return b;
  }

  /** A small leaf joins its neighbour when both fit in one, so the tree stays shallow as elements come and go. */
  private void merge(Branch b, int k) {
    if (!(b.kids[k] instanceof Leaf) || b.kids[k].n >= MAX / 4) {
      return;
    }
    int with = k + 1 < b.n ? k + 1 : k - 1;
    if (with < 0 || !(b.kids[with] instanceof Leaf) || b.kids[k].n + b.kids[with].n > MAX) {
      return;
    }
    int left = Math.min(k, with);
    Leaf a = own((Leaf) b.kids[left]);
    Leaf c = (Leaf) b.kids[left + 1];
    System.arraycopy(c.items, 0, a.items, a.n, c.n);
    a.n += c.n;
    b.kids[left] = a;
    b.sizes[left] = a.n;
    System.arraycopy(b.kids, left + 2, b.kids, left + 1, b.n - left - 2);
    System.arraycopy(b.sizes, left + 2, b.sizes, left + 1, b.n - left - 2);
    b.n--;
    b.kids[b.n] = null;
    b.sizes[b.n] = 0;
  }

  @Override protected void removeRange(int from, int to) {
    for (int i = from; i < to; i++) {
      remove(from);
    }
  }

  @Override public boolean addAll(int index, Collection<? extends E> c) {
    int i = index;
    for (E e : c) {
      add(i++, e);
    }
    return !c.isEmpty();
  }

  @Override public void clear() {
    root = new Leaf(edit, new Object[MAX], 0);
    size = 0;
    modCount++;
  }

  /** Walks the chunks in order, not each element from the root. */
  @Override public Iterator<E> iterator() {
    return new Iterator<E>() {
      private final java.util.ArrayDeque<Object[]> stack = new java.util.ArrayDeque<>();
      private Leaf leaf;
      private int at;
      private int seen;
      private final int expected = modCount;

      {
        descend(root);
      }

      private void descend(Node node) {
        while (node instanceof Branch) {
          Branch b = (Branch) node;
          stack.push(new Object[] {b, 1});
          node = b.kids[0];
        }
        leaf = (Leaf) node;
        at = 0;
      }

      @Override public boolean hasNext() {
        return seen < size;
      }

      @SuppressWarnings("unchecked")
      @Override public E next() {
        if (modCount != expected) {
          throw new java.util.ConcurrentModificationException();
        }
        if (seen >= size) {
          throw new NoSuchElementException();
        }
        while (at >= leaf.n) {
          // The next leaf: up to a branch with a kid left, then down its first.
          Object[] top = stack.peek();
          while ((Integer) top[1] >= ((Branch) top[0]).n) {
            stack.pop();
            top = stack.peek();
          }
          int k = (Integer) top[1];
          top[1] = k + 1;
          descend(((Branch) top[0]).kids[k]);
        }
        seen++;
        return (E) leaf.items[at++];
      }
    };
  }
}
