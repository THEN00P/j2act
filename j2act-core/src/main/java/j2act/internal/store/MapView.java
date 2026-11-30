package j2act.internal.store;

import j2act.internal.signals.StoreTarget;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The view of a map, a Map itself. Reading a key subscribes to that key, asking whether it is there to its
 * presence, and walking the entries to membership. Inside update(...) it is the draft.
 */
public final class MapView<K, V> extends AbstractMap<K, V> implements StoreView {
  private final JavaShape shape;
  private final StoreTarget target;

  MapView(JavaShape shape, StoreTarget target) {
    this.shape = shape;
    this.target = target;
  }

  @Override public StoreTarget target() {
    return target;
  }

  @Override @SuppressWarnings("unchecked") public V get(Object key) {
    return shape.at(target, () -> {
      Object value = shape.rt.storeGet(target, key);
      shape.noted(target, key, value, true);
      return (V) shape.present(value);
    });
  }

  @Override public boolean containsKey(Object key) {
    return shape.at(target, () -> {
      boolean has = shape.rt.storeHas(target, key);
      shape.noted(target, key, JavaShape.Reads.HAS);
      return has;
    });
  }

  /** A search of the values: each it looked at read, and when none was it, how many there are (SIZE). */
  @Override public boolean containsValue(Object value) {
    for (Entry<K, V> e : entrySet()) {
      if (java.util.Objects.equals(e.getValue(), value)) {
        return true;
      }
    }
    shape.at(target, () -> {
      shape.noted(target, Paths.WHOLE, JavaShape.Reads.SIZE);
      return null;
    });
    return false;
  }

  @Override public int size() {
    return shape.at(target, () -> {
      int size = shape.rt.storeKeys(target).size();
      shape.noted(target, Paths.WHOLE, JavaShape.Reads.SIZE);
      return size;
    });
  }

  @Override public V put(K key, V value) {
    return shape.at(target, () -> {
      shape.requireWriting(target);
      V old = get(key);
      shape.rt.storeSet(target, key, shape.unpresent(value));
      return old;
    });
  }

  @Override public V remove(Object key) {
    return shape.at(target, () -> {
      shape.requireWriting(target);
      V old = get(key);
      shape.rt.storeDelete(target, key);
      return old;
    });
  }

  @Override public void clear() {
    shape.at(target, () -> {
      shape.requireWriting(target);
      for (Object key : shape.rt.storeKeys(target)) {
        shape.rt.storeDelete(target, key);
      }
      return null;
    });
  }

  /** Live, as a map's entry set is: each size() and walk reads the keys then, and subscribes to them. */
  @Override public Set<Entry<K, V>> entrySet() {
    return new AbstractSet<>() {
      @Override public int size() {
        return MapView.this.size();
      }

      @Override public Iterator<Entry<K, V>> iterator() {
        List<Object> keys = shape.at(target, () -> shape.rt.storeKeys(target));
        Iterator<Object> it = keys.iterator();
        return new Iterator<>() {
          private Object last;

          @Override public boolean hasNext() {
            if (it.hasNext()) {
              return true;
            }
            // The end of a walk: what it found depends on how many there are.
            shape.noted(target, Paths.WHOLE, JavaShape.Reads.END);
            return false;
          }

          @Override @SuppressWarnings("unchecked") public Entry<K, V> next() {
            last = it.next();
            K key = (K) last;
            return new SimpleEntry<>(key, get(key)) {
              private static final long serialVersionUID = 1L;

              @Override public V setValue(V value) {
                MapView.this.put(key, value);
                return super.setValue(value);
              }
            };
          }

          @Override public void remove() {
            MapView.this.remove(last);
          }
        };
      }
    };
  }

  @Override public boolean equals(Object o) {
    return o == this;
  }

  @Override public int hashCode() {
    return System.identityHashCode(this);
  }
}
