package j2act;

import j2act.internal.json.Json;
import j2act.internal.store.Changes;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;

/**
 * What a page gets of a shared value, as it would cross between two servers (ADR 0037): the value as JSON, or what
 * changed since the page's copy as JSON, read back as the types the store's fields declare. j2act runs on one server,
 * but nothing in a shared store may need it to: with the shared store checks on (J2Act.Builder.withSharedStoreChecks), each revision a page gets takes this
 * trip first, and the page applies what came back. A value that cannot make it reaches the page as an error, so a
 * test of a page that keeps one fails. Harness turns it on for every core test.
 */
final class Wire {

  private Wire() {
  }

  /** The state as the page would get it from another server; an error state when it cannot be written or read. */
  @SuppressWarnings("unchecked")
  static Published.State across(Cell cell, Published.State state, J2Act engine) {
    Store store = cell.owner == null ? null : cell.owner.store;
    if (store == null || !state.hasValue || state.value == null) {
      // A hub's own values, as its route, are not a store's; and no value has nothing to carry.
      return state;
    }
    Type type = typeOf(store, cell.address);
    try {
      Object value = engine.json.read(engine.json.write(state.value), type);
      Changes changes = null;
      if (state.changes != null) {
        StringBuilder text = new StringBuilder();
        Json.write(state.changes.wire(engine.json::write), text);
        changes = Changes.unwire((List<Object>) Json.parse(text.toString()), type, engine.json::read);
      }
      return state.across(value, changes);
    } catch (RuntimeException e) {
      return state.failing(new IllegalStateException(cell.address + " of " + store.getClass().getName() + " does not"
        + " make the trip between two servers as JSON, which every value of a shared store has to (ADR 0037): "
        + e.getMessage(), e));
    }
  }

  /** What copy(...) gives when the value cannot cross as JSON. */
  static final Object NO_COPY = new Object();

  /** A cell's value as another server would hold it: written as JSON and read back as its field's type. */
  static Object copy(Cell cell, Object value, J2Act engine) {
    Store store = cell.owner == null ? null : cell.owner.store;
    if (store == null || value == null) {
      return value;
    }
    try {
      return engine.json.read(engine.json.write(value), typeOf(store, cell.address));
    } catch (RuntimeException e) {
      return NO_COPY;
    }
  }

  /** The type the store's field declares for the value at address: a projection's is a list of its rows. */
  static Type typeOf(Store store, String address) {
    int hash = address.lastIndexOf('#');
    int index = Integer.parseInt(address.substring(hash + 1));
    if (index >= store.primitives.size()) {
      return Object.class;
    }
    Primitive primitive = store.primitives.get(index);
    java.lang.reflect.Field field = Retained.fieldHolding(store, primitive);
    Type type = field == null ? null : Retained.valueType(field);
    if (type == null) {
      return Object.class;
    }
    return primitive instanceof Projection ? list(type) : type;
  }

  private static Type list(Type element) {
    return new ParameterizedType() {
      @Override public Type[] getActualTypeArguments() {
        return new Type[] {element};
      }

      @Override public Type getRawType() {
        return List.class;
      }

      @Override public Type getOwnerType() {
        return null;
      }
    };
  }
}
