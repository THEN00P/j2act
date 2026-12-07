package j2act;

import java.util.ArrayList;
import java.util.List;

/**
 * A reusable component (ADR 0031). A slot keeps one instance for as long as it renders: setup()
 * runs once, creates what the component needs through {@link Reactive} and returns its view. A
 * factory call in a parent's view is only a description, whose Props the kept instance takes.
 *
 * <pre>{@code
 * public final class Counter extends ComponentTag<Counter> {
 *   private final Prop<String> label = prop("");
 *
 *   public static Counter counter() { return new Counter(); }
 *   public Counter withLabel(String l) { label.set(l); return this; }
 *
 *   @Override protected View setup() {
 *     var count = createSignal(0);
 *     return () -> button(label.get() + ": " + count.get())
 *       .onClick(e -> count.set(count.get() + 1));
 *   }
 * }
 * }</pre>
 *
 * <p>T is the component's own class, as {@code Tag<T>} has it for tags, so that withKey(...) returns it and the
 * component's own with* builders can follow in any order.
 */
public abstract class ComponentTag<T extends ComponentTag<T>> implements DomContent {

  /** The Props its field initializers created. */
  /** Shared empty until a primitive is made, as a region's are never. */
  List<Primitive> primitives = java.util.Collections.emptyList();

  List<Primitive> primitivesToWrite() {
    if (!(primitives instanceof ArrayList)) {
      primitives = new ArrayList<>(4);
    }
    return primitives;
  }
  Scope scope;
  Object key;
  /** Mounted by the router as one level of a route, so it has a route of its own (see FrameRouteCell). */
  boolean routeFrame;

  /** Runs once per slot, after injection: creates what this component needs and returns its view. */
  protected abstract View setup();

  /** On a re-render: takes the Props of this render's description, which is then dropped. */
  final void adoptProps(ComponentTag<?> description) {
    for (int i = 0; i < primitives.size() && i < description.primitives.size(); i++) {
      ((Prop<?>) primitives.get(i)).adopt((Prop<?>) description.primitives.get(i));
    }
  }

  /** Slot identity among repeated siblings; never rendered (ADR 0019). */
  public T withKey(Object key) {
    this.key = key;
    return self();
  }

  /** This component as its own class, for a builder of a base class shared by several components. */
  @SuppressWarnings("unchecked")
  protected T self() {
    return (T) this;
  }

  /**
   * Fails at once for a component whose type argument is a class it is not: a chain after withKey(...) would cast it
   * to that class. The processor reports it at compile time, but for a class declared inside a method, which it does
   * not see.
   */
  protected ComponentTag() {
    String wrong = SELF_TYPE.get(getClass());
    if (wrong != null) {
      throw new IllegalStateException(wrong);
    }
  }

  private static final ClassValue<String> SELF_TYPE = new ClassValue<String>() {
    @Override protected String computeValue(Class<?> type) {
      return selfTypeProblem(type);
    }
  };

  /** What is wrong with the class a component passes to ComponentTag, or null; a raw one passes nothing to check. */
  static String selfTypeProblem(Class<?> type) {
    java.util.Map<java.lang.reflect.TypeVariable<?>, java.lang.reflect.Type> bound = new java.util.HashMap<>();
    for (Class<?> c = type; c != ComponentTag.class; ) {
      java.lang.reflect.Type parent = c.getGenericSuperclass();
      if (!(parent instanceof java.lang.reflect.ParameterizedType)) {
        if (!(parent instanceof Class) || ((Class<?>) parent).getTypeParameters().length > 0) {
          return null;
        }
        c = (Class<?>) parent;
        continue;
      }
      java.lang.reflect.ParameterizedType p = (java.lang.reflect.ParameterizedType) parent;
      Class<?> raw = (Class<?>) p.getRawType();
      java.lang.reflect.TypeVariable<?>[] vars = raw.getTypeParameters();
      java.lang.reflect.Type[] args = p.getActualTypeArguments();
      for (int i = 0; i < vars.length; i++) {
        java.lang.reflect.Type arg = args[i];
        bound.put(vars[i], arg instanceof java.lang.reflect.TypeVariable && bound.containsKey(arg) ? bound.get(arg) : arg);
      }
      c = raw;
    }
    java.lang.reflect.Type self = bound.get(ComponentTag.class.getTypeParameters()[0]);
    Class<?> selfClass = self instanceof Class ? (Class<?>) self
      : self instanceof java.lang.reflect.ParameterizedType
        ? (Class<?>) ((java.lang.reflect.ParameterizedType) self).getRawType() : null;
    if (selfClass == null || selfClass.isAssignableFrom(type)) {
      return null;
    }
    return type.getName() + " passes " + selfClass.getName() + " as its own type to ComponentTag, so a chain after"
      + " withKey(...) would cast it to that class; pass " + type.getSimpleName() + " itself (ADR 0031)";
  }

  /** A tracked input, written by a with* builder: the only field a parent's description hands over. */
  protected final <T> Prop<T> prop() {
    return addProp(new Prop<>(null));
  }

  protected final <T> Prop<T> prop(T fallback) {
    return addProp(new Prop<>(fallback));
  }

  private <T> Prop<T> addProp(Prop<T> prop) {
    primitivesToWrite().add(prop);
    return prop;
  }
}
