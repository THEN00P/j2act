package j2act;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * An HTML element. Params are children only; everything else is a with* builder
 * (ADR 0005). Global attributes come from the generated {@link GlobalAttributes};
 * element-specific ones live on the generated tag classes in j2act-html. Event
 * handlers, debounce and pending are declared here and shipped to the client as
 * attributes when the element renders (ADR 0013).
 */
public abstract class Tag<T extends Tag<T>> implements DomContent, GlobalAttributes<T> {

  final String name;
  /** Shared empty until written, as this tag's other maps and sets: most tags have few, and a list's rows keep theirs. */
  Map<String, String> attributes = java.util.Collections.emptyMap();

  Map<String, String> attributesToWrite() {
    if (!(attributes instanceof LinkedHashMap)) {
      attributes = new LinkedHashMap<>();
    }
    return attributes;
  }
  /**
   * Attributes this render removed on purpose, e.g. withCondChecked(false): controlled, not absent. This, events and
   * actions are shared empty ones until written, as most tags have none and a list's rows keep theirs.
   */
  Set<String> removed = java.util.Collections.emptySet();
  Map<String, Handler<?>> events = java.util.Collections.emptyMap();
  Object key;
  /** Attribute values the enhancer cut out of the view, which run again on their own (ADR 0036). */
  java.util.List<AttrTag> attrRegions = java.util.Collections.emptyList();
  /** While an attribute region's setter runs on it, the attributes that setter writes (ADR 0036). */
  Set<String> writing;
  /** While an attribute region's setter runs again: what it writes is its own, not a later call's. */
  boolean replaying;
  long debounceMillis = -1;
  long throttleMillis = -1;
  Preload preload;
  String keyFilter;
  DomContent pending;
  /** A Mount, or a client handle without props (ADR 0022). */
  Object client;
  /** Client actions bound to an event's gesture, by event name (ADR 0022). */
  Map<String, ActionBinding> actions = java.util.Collections.emptyMap();

  Set<String> removedToWrite() {
    if (removed.isEmpty() && !(removed instanceof HashSet)) {
      removed = new HashSet<>();
    }
    return removed;
  }

  private Map<String, Handler<?>> eventsToWrite() {
    if (events.isEmpty() && !(events instanceof LinkedHashMap)) {
      events = new LinkedHashMap<>();
    }
    return events;
  }

  private Map<String, ActionBinding> actionsToWrite() {
    if (actions.isEmpty() && !(actions instanceof LinkedHashMap)) {
      actions = new LinkedHashMap<>();
    }
    return actions;
  }

  /** One action bound to an event: the recorded client call, and what takes its result. */
  static final class ActionBinding {
    final Supplier<? extends CompletionStage<?>> action;
    final Consumer<Object> then;

    ActionBinding(Supplier<? extends CompletionStage<?>> action, Consumer<Object> then) {
      this.action = Objects.requireNonNull(action);
      this.then = Objects.requireNonNull(then);
    }
  }

  protected Tag(String name) {
    this.name = Objects.requireNonNull(name);
  }

  abstract boolean isVoid();

  @Override
  @SuppressWarnings("unchecked")
  public final T self() {
    return (T) this;
  }

  public String getTagName() {
    return name;
  }

  /** Sets an attribute; a null value removes it and marks it as removed on purpose. */
  @Override public T attr(String name, Object value) {
    wrote(name);
    if (value == null) {
      attributes.remove(name);
      removedToWrite().add(name);
    } else {
      attributesToWrite().put(name, String.valueOf(value));
      removed.remove(name);
    }
    return self();
  }

  /** Tells the attribute regions what a call writes: the one running, and those it comes after in the chain. */
  private void wrote(String name) {
    if (writing != null) {
      writing.add(name);
    }
    if (!replaying) {
      for (int i = 0; i < attrRegions.size(); i++) {
        attrRegions.get(i).later.add(name);
      }
    }
  }

  /** Sets a boolean attribute such as disabled or checked. */
  @Override public T attr(String name) {
    wrote(name);
    attributesToWrite().put(name, "");
    removed.remove(name);
    return self();
  }

  public T condAttr(boolean condition, String name, Object value) {
    return condition ? attr(name, value) : self();
  }

  /** Space-joins the given classes, skipping nulls so iff(...) can drop one. */
  public T withClasses(String... classes) {
    StringBuilder joined = new StringBuilder();
    for (String cls : classes) {
      if (cls != null && !cls.isEmpty()) {
        if (joined.length() > 0) {
          joined.append(' ');
        }
        joined.append(cls);
      }
    }
    return joined.length() == 0 ? self() : attr("class", joined.toString());
  }

  /** Sets data-{key}. */
  public T withData(String key, String value) {
    return attr("data-" + key, value);
  }

  public T withCondData(boolean condition, String key, String value) {
    return condition ? withData(key, value) : self();
  }

  /** Morph and slot identity for repeated rows; never rendered as HTML (ADR 0019). */
  public T withKey(Object key) {
    this.key = key;
    return self();
  }

  public T onClick(Handler<ClickEvent> handler) {
    return on("click", handler);
  }

  /**
   * Runs a client action inside the click itself, so gesture-gated browser APIs such as
   * clipboard, share and fullscreen work, then hands its result to then on the lane
   * (ADR 0022). The action is one call on a client handle, e.g.
   * onClick(camera::snapshot, photo::set); its arguments are taken when this renders.
   */
  public <V> T onClick(Supplier<? extends CompletionStage<V>> action, Consumer<? super V> then) {
    return bind("click", action, then);
  }

  /**
   * Runs one call inside the click and drops its result, e.g.
   * onClick(() -> window().navigator().share(data)); a failure goes to the server log and
   * the browser console (ADR 0022).
   */
  public T onClick(Supplier<? extends CompletionStage<?>> action) {
    return bindIgnoringResult("click", action);
  }

  /** Like onClick(action), inside the submit. */
  public T onSubmit(Supplier<? extends CompletionStage<?>> action) {
    return bindIgnoringResult("submit", action);
  }

  /** Like onClick(action), inside the keydown. */
  public T onKeyDown(Supplier<? extends CompletionStage<?>> action) {
    return bindIgnoringResult("keydown", action);
  }

  /** Like onClick(action), inside the pointerdown. */
  public T onPointerDown(Supplier<? extends CompletionStage<?>> action) {
    return bindIgnoringResult("pointerdown", action);
  }

  /** Like onClick(action), inside the pointerup. */
  public T onPointerUp(Supplier<? extends CompletionStage<?>> action) {
    return bindIgnoringResult("pointerup", action);
  }

  /** Like onClick(action, then), inside the submit; the form's fields are not sent. */
  public <V> T onSubmit(Supplier<? extends CompletionStage<V>> action, Consumer<? super V> then) {
    return bind("submit", action, then);
  }

  /** Like onClick(action, then), inside the keydown; withKeyFilter still applies first. */
  public <V> T onKeyDown(Supplier<? extends CompletionStage<V>> action, Consumer<? super V> then) {
    return bind("keydown", action, then);
  }

  /** Like onClick(action, then), inside the pointerdown. */
  public <V> T onPointerDown(Supplier<? extends CompletionStage<V>> action, Consumer<? super V> then) {
    return bind("pointerdown", action, then);
  }

  /** Like onClick(action, then), inside the pointerup, which grants activation to touch and pen. */
  public <V> T onPointerUp(Supplier<? extends CompletionStage<V>> action, Consumer<? super V> then) {
    return bind("pointerup", action, then);
  }

  public T onPointerDown(Handler<PointerEvent> handler) {
    return on("pointerdown", handler);
  }

  public T onPointerUp(Handler<PointerEvent> handler) {
    return on("pointerup", handler);
  }

  private T on(String event, Handler<?> handler) {
    eventsToWrite().put(event, handler);
    actions.remove(event);
    return self();
  }

  private T bindIgnoringResult(String event, Supplier<? extends CompletionStage<?>> action) {
    events.remove(event);
    actionsToWrite().put(event, new ActionBinding(action, ignored -> { }));
    return self();
  }

  @SuppressWarnings("unchecked")
  private <V> T bind(String event, Supplier<? extends CompletionStage<V>> action, Consumer<? super V> then) {
    events.remove(event);
    actionsToWrite().put(event, new ActionBinding(action, (Consumer<Object>) then));
    return self();
  }

  /**
   * Attaches a client module to this element with its props (ADR 0022). The element type
   * must match the Mount: a Mount&lt;VideoTag&gt; only fits video(). The element keeps its
   * identity across morphs, and its children belong to the client; server attributes still
   * update and attributes the client added stay.
   */
  public T withClient(Mount<T> mount) {
    this.client = Objects.requireNonNull(mount);
    return self();
  }

  /** Attaches a client module that has no mount(...) props. */
  public T withClient(Client client) {
    this.client = Objects.requireNonNull(client);
    return self();
  }

  public T onInput(Handler<ValueEvent> handler) {
    eventsToWrite().put("input", handler);
    return self();
  }

  public T onChange(Handler<ValueEvent> handler) {
    eventsToWrite().put("change", handler);
    return self();
  }

  /** A form submit; the browser's own submit is prevented and the fields arrive decoded. */
  public T onSubmit(Handler<SubmitEvent> handler) {
    return on("submit", handler);
  }

  /** Every keydown, unless narrowed with withKeyFilter so typing does not become traffic. */
  public T onKeyDown(Handler<KeyEvent> handler) {
    return on("keydown", handler);
  }

  /** Only these DOM key names reach onKeyDown, filtered on the client, e.g. "Enter", "Escape". */
  public T withKeyFilter(String... keys) {
    this.keyFilter = String.join(" ", keys);
    return self();
  }

  public T onFocus(Handler<ValueEvent> handler) {
    eventsToWrite().put("focus", handler);
    return self();
  }

  public T onBlur(Handler<ValueEvent> handler) {
    eventsToWrite().put("blur", handler);
    return self();
  }

  /** Client-side debounce for this element's events. Default is none. */
  public T withDebounce(Duration debounce) {
    this.debounceMillis = debounce.toMillis();
    return self();
  }

  /**
   * Client-side throttle for this element's events: the first goes out at once, then at
   * most one per interval. Input and change send the latest value at the end of the
   * interval; clicks inside it are dropped. Default is none.
   */
  public T withThrottle(Duration throttle) {
    this.throttleMillis = throttle.toMillis();
    return self();
  }

  /**
   * For a link: pre-mount its target on hover, focus or touch so the click lands on loaded
   * data (ADR 0011). Guards and queries run ahead; Effects wait for the click. Overrides the
   * mount's default; Preload.NONE opts a link out.
   */
  public T withPreload(Preload mode) {
    this.preload = mode;
    return self();
  }

  /** Markup swapped in on the client the instant a click is sent, reverted on ack. */
  public T withPending(DomContent content) {
    this.pending = content;
    return self();
  }

  /** Renders to HTML outside any tab: no handlers, components render with initial state. */
  public String render() {
    StringBuilder out = new StringBuilder();
    render(out);
    return out.toString();
  }

  public void render(Appendable out) {
    try {
      StaticRenderer.render(this, out, false);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Like render(), with one element per line and four-space indentation. */
  public String renderFormatted() {
    StringBuilder out = new StringBuilder();
    try {
      StaticRenderer.render(this, out, true);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toString();
  }

  @Override public String toString() {
    return render();
  }
}
