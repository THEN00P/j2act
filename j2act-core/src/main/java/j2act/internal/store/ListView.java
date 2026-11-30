package j2act.internal.store;

import j2act.internal.signals.StoreShape;
import j2act.internal.signals.StoreTarget;
import java.util.AbstractList;
import java.util.RandomAccess;

/**
 * The view of a list, a List itself. Reading an element or the size subscribes to just that. Inside
 * update(...) it is the draft: its writes are the store's, each one a write to an index and to the length,
 * as a JavaScript array's are.
 */
public final class ListView<E> extends AbstractList<E> implements StoreView, RandomAccess {
  private final JavaShape shape;
  private final StoreTarget target;

  ListView(JavaShape shape, StoreTarget target) {
    this.shape = shape;
    this.target = target;
  }

  @Override public StoreTarget target() {
    return target;
  }

  /** Solid's $TRACK: subscribes to its membership and order, as mapArray reads a list, and to none of its elements. */
  public void track() {
    shape.at(target, () -> {
      shape.rt.storeTrack(target);
      return null;
    });
  }

  /** Its element at i as a reader gets it, subscribing to nothing. */
  public Object untracked(int i) {
    return shape.rt.untrack(() -> shape.at(target, () -> shape.present(shape.rt.storeGet(target, i))));
  }

  /**
   * Its elements for a keyed list's rows (ADR 0036), subscribing to its membership and order ($TRACK), as mapArray
   * reads a list, and to none of its slots: a row reads what it shows of its element itself. An element of a class
   * that does not track its fields is read whole, as a reader of one always is, so a change in it runs the list
   * again, which then hands its row the element as it is now.
   */
  public Object[] rows() {
    return shape.at(target, () -> {
      shape.rt.storeTrack(target);
      Object[] out = shape.rt.untrack(() -> {
        int size = shape.rt.storeLength(target);
        Object[] values = new Object[size];
        for (int i = 0; i < size; i++) {
          values[i] = shape.rt.storeGet(target, i);
        }
        return values;
      });
      for (int i = 0; i < out.length; i++) {
        Object value = out[i];
        if (value instanceof BeanView && !JavaShape.tracks(((BeanView) value).type)) {
          // Read whole where the list reads it: what changes in it runs the list again.
          out[i] = shape.present(value);
        } else {
          Object v = value;
          out[i] = shape.rt.untrack(() -> shape.present(v));
        }
      }
      return out;
    });
  }

  @Override public int size() {
    return shape.at(target, () -> {
      int size = shape.rt.storeLength(target);
      shape.noted(target, Paths.WHOLE, JavaShape.Reads.SIZE);
      return size;
    });
  }

  /**
   * Its length, subscribed to, without saying so to a check of what a page rendered (ADR 0037): walking, copying or
   * streaming a list reads each element it gives, as a keyed list does, so a post never holds up a click on another
   * message. Only size() and isEmpty() read how many.
   */
  private int length() {
    return shape.at(target, () -> shape.rt.storeLength(target));
  }

  /** This list as a walk, a copy or a stream sees it: each element read as get(i) reads it, its size not. */
  private final java.util.List<E> quiet = new Quiet();

  private final class Quiet extends java.util.AbstractList<E> implements RandomAccess {
    @Override public E get(int index) {
      return ListView.this.get(index);
    }

    @Override public int size() {
      return length();
    }

    @Override public E set(int index, E element) {
      return ListView.this.set(index, element);
    }

    @Override public void add(int index, E element) {
      ListView.this.add(index, element);
    }

    @Override public E remove(int index) {
      return ListView.this.remove(index);
    }
  }

  /** A walk: each element read as get(i) reads it, and its end, once reached, as a read of how many (END). */
  @Override public java.util.Iterator<E> iterator() {
    return new java.util.Iterator<E>() {
      private int next;
      private int last = -1;

      @Override public boolean hasNext() {
        if (next < length()) {
          return true;
        }
        shape.noted(target, Paths.WHOLE, JavaShape.Reads.END);
        return false;
      }

      @Override public E next() {
        if (!hasNext()) {
          throw new java.util.NoSuchElementException();
        }
        last = next;
        return get(next++);
      }

      @Override public void remove() {
        if (last < 0) {
          throw new IllegalStateException();
        }
        ListView.this.remove(last);
        next = last;
        last = -1;
      }
    };
  }

  /** A walk either way: each element read as get(i) reads it, and the end, once reached going forward (END). */
  @Override public java.util.ListIterator<E> listIterator(int index) {
    java.util.ListIterator<E> walk = quiet.listIterator(index);
    return new java.util.ListIterator<E>() {
      @Override public boolean hasNext() {
        if (walk.hasNext()) {
          return true;
        }
        shape.noted(target, Paths.WHOLE, JavaShape.Reads.END);
        return false;
      }

      @Override public E next() {
        if (!hasNext()) {
          throw new java.util.NoSuchElementException();
        }
        return walk.next();
      }

      @Override public boolean hasPrevious() {
        return walk.hasPrevious();
      }

      @Override public E previous() {
        return walk.previous();
      }

      @Override public int nextIndex() {
        return walk.nextIndex();
      }

      @Override public int previousIndex() {
        return walk.previousIndex();
      }

      @Override public void remove() {
        walk.remove();
      }

      @Override public void set(E e) {
        walk.set(e);
      }

      @Override public void add(E e) {
        walk.add(e);
      }
    };
  }

  @Override public java.util.Spliterator<E> spliterator() {
    return java.util.Spliterators.spliterator(iterator(), length(), java.util.Spliterator.ORDERED);
  }

  @Override public Object[] toArray() {
    return walked().toArray();
  }

  @Override public <T> T[] toArray(T[] a) {
    return walked().toArray(a);
  }

  /** What a walk gives. */
  private java.util.List<E> walked() {
    java.util.List<E> out = new java.util.ArrayList<>();
    iterator().forEachRemaining(out::add);
    return out;
  }

  /**
   * A search: each element it looked at read, and when it found none, how many there are (SIZE), since one more could
   * be it. It decides what shows, as contains(...) in a condition does, so it counts from regions further out too.
   */
  @Override public int indexOf(Object o) {
    int i = quiet.indexOf(o);
    if (i < 0) {
      shape.noted(target, Paths.WHOLE, JavaShape.Reads.SIZE);
    }
    return i;
  }

  /** A search from the end, which one more element changes wherever it finds one: how many there are (SIZE). */
  @Override public int lastIndexOf(Object o) {
    shape.noted(target, Paths.WHOLE, JavaShape.Reads.SIZE);
    return quiet.lastIndexOf(o);
  }

  @Override public boolean contains(Object o) {
    return indexOf(o) >= 0;
  }

  @Override public java.util.List<E> subList(int from, int to) {
    return quiet.subList(from, to);
  }

  @Override @SuppressWarnings("unchecked") public E get(int index) {
    return shape.at(target, () -> {
      // The bound is checked without subscribing to the size: reading a row is reading that row, as arr[i] is.
      int size = shape.rt.untrack(() -> shape.rt.storeLength(target));
      if (index < 0 || index >= size) {
        // Out of range now, and worth knowing when the list grows to it.
        shape.rt.storeLength(target);
        shape.noted(target, Paths.WHOLE, JavaShape.Reads.SIZE);
        throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
      }
      Object value = shape.rt.storeGet(target, index);
      shape.noted(target, index, value, true);
      return (E) shape.present(value);
    });
  }

  @Override public E set(int index, E element) {
    return shape.at(target, () -> {
      shape.requireWriting(target);
      E old = get(index);
      shape.rt.storeSet(target, index, shape.unpresent(element));
      return old;
    });
  }

  @Override public void add(int index, E element) {
    shape.at(target, () -> {
      shape.requireWriting(target);
      int size = shape.rt.storeLength(target);
      if (index < 0 || index > size) {
        throw new IndexOutOfBoundsException("Index: " + index + ", Size: " + size);
      }
      for (int i = size; i > index; i--) {
        shape.rt.storeSet(target, i, shape.rt.storeGet(target, i - 1));
      }
      shape.rt.storeSet(target, index, shape.unpresent(element));
      return null;
    });
  }

  @Override public E remove(int index) {
    return shape.at(target, () -> {
      shape.requireWriting(target);
      E old = get(index);
      int size = shape.rt.storeLength(target);
      for (int i = index; i < size - 1; i++) {
        shape.rt.storeSet(target, i, shape.rt.storeGet(target, i + 1));
      }
      shape.rt.storeSet(target, StoreShape.LENGTH, size - 1);
      return old;
    });
  }

  @Override public void clear() {
    shape.at(target, () -> {
      shape.requireWriting(target);
      shape.rt.storeSet(target, StoreShape.LENGTH, 0);
      return null;
    });
  }

  @Override public boolean equals(Object o) {
    return o == this;
  }

  @Override public int hashCode() {
    return System.identityHashCode(this);
  }
}
