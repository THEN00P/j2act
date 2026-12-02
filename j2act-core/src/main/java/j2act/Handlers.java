package j2act;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A tab's event handlers by id: bound while their element renders, dropped when it stops,
 * and run with the event their wire message describes (ADR 0013).
 */
final class Handlers {

  /** A handler that reads the raw wire message: client callbacks and onClick(action, then) results. */
  @FunctionalInterface
  interface RawHandler {
    void handle(Map<String, String> message) throws Exception;
  }

  static final class Entry {
    final Scope scope;
    final String event;
    /** A Handler, or a RawHandler for client callbacks and results. */
    final Object handler;

    Entry(Scope scope, String event, Object handler) {
      this.scope = scope;
      this.event = event;
      this.handler = handler;
    }
  }

  private final Tab tab;
  private final Map<String, Entry> byId = new HashMap<>();

  Handlers(Tab tab) {
    this.tab = tab;
  }

  /**
   * Binds a handler for the element at {@code path}. The id stays the same while that
   * element keeps rendering there, so an event sent against the previous render still
   * lands; it is dropped when the element stops rendering (ADR 0013).
   */
  String register(Scope scope, String path, String event, Object handler) {
    String slot = path + "|" + event;
    String handlerId = scope.previousHandlerIds.remove(slot);
    if (handlerId == null) {
      handlerId = tab.engine.newSecret(12);
    }
    byId.put(handlerId, new Entry(scope, event, handler));
    scope.handlerIdsToWrite().put(slot, handlerId);
    return handlerId;
  }

  /** Called at the start of a scope's render: its current ids become reusable candidates. */
  void begin(Scope scope) {
    scope.touched();
    scope.previousHandlerIds = scope.handlerIds;
    scope.handlerIds = Scope.NO_IDS;
  }

  /** Called at the end of a scope's render: ids of elements that did not render again are dropped. */
  void end(Scope scope) {
    if (!scope.previousHandlerIds.isEmpty()) {
      scope.droppedHandlersToWrite().addAll(scope.previousHandlerIds.values());
    }
    scope.previousHandlerIds = Scope.NO_IDS;
  }

  /** The pass that stopped using these showed, so nothing on the page can send them any more. */
  void drop(Scope scope) {
    for (String handlerId : scope.droppedHandlers) {
      byId.remove(handlerId);
    }
    scope.droppedHandlers = java.util.Collections.emptyList();
  }

  /** A render stopped partway, and its output is dropped: what was on screen keeps its handlers. */
  void abort(Scope scope) {
    if (!scope.previousHandlerIds.isEmpty()) {
      scope.handlerIdsToWrite().putAll(scope.previousHandlerIds);
    }
    scope.previousHandlerIds = Scope.NO_IDS;
  }

  void remove(Scope scope) {
    for (String handlerId : scope.handlerIds.values()) {
      byId.remove(handlerId);
    }
    scope.handlerIds = Scope.NO_IDS;
    for (String handlerId : scope.actionHandlerIds.values()) {
      byId.remove(handlerId);
    }
    scope.actionHandlerIds = Scope.NO_IDS;
    end(scope);
    drop(scope);
  }

  /**
   * A callback passed to a client action called outside render (ADR 0022). It lives until
   * the component unmounts or the next call of the same action replaces it.
   */
  String registerAction(Scope scope, String key, Object handler) {
    String handlerId = tab.engine.newSecret(12);
    String previous = scope.actionHandlerIdsToWrite().put(key, handlerId);
    if (previous != null) {
      byId.remove(previous);
    }
    byId.put(handlerId, new Entry(scope, "callback", handler));
    return handlerId;
  }

  Entry get(String handlerId) {
    return byId.get(handlerId);
  }

  /**
   * Lane-only. The handler an intent names (Tab.intent) if it may run, else null; the only place that decides it
   * (ADR 0013, 0022, 0032, 0037):
   * <ul>
   * <li>Unknown, or its scope is gone: refused.</li>
   * <li>A callback a client action was given outside render (registerAction): runs while its component is
   * mounted.</li>
   * <li>Rendered by the latest render of its scope: runs.</li>
   * <li>One the latest render stopped using, while the patch saying so has not gone, as when the socket is full: it
   * runs if no other graph's revision was applied here since the page had that scope, as the page's own changes keep a
   * button working until its patch goes (ADR 0032). It is refused if one was: that revision may be what removed it, as
   * a revocation. Nothing here knows which write removed it, so any revision since counts.</li>
   * </ul>
   */
  Entry eligible(String handlerId) {
    Entry entry = handlerId == null ? null : byId.get(handlerId);
    if (entry == null || entry.scope.disposed) {
      return null;
    }
    Scope scope = entry.scope;
    if (tab.host.mirrors.othersApplied != scope.pageHasOthers && scope.droppedHandlers.contains(handlerId)) {
      return null;
    }
    return entry;
  }

  /** Test and diagnostics hook: number of handlers currently invokable. */
  int count() {
    return byId.size();
  }

  void clear() {
    byId.clear();
  }

  /** Runs the handler with the event its wire message describes. */
  @SuppressWarnings("unchecked")
  static void invoke(Entry entry, Map<String, String> message) throws Exception {
    String value = message.get("value");
    if (entry.handler instanceof RawHandler) {
      ((RawHandler) entry.handler).handle(message);
      return;
    }
    switch (entry.event) {
      case "click":
        ((Handler<ClickEvent>) entry.handler).handle(new ClickEvent());
        break;
      case "submit":
        ((Handler<SubmitEvent>) entry.handler).handle(new SubmitEvent(value));
        break;
      case "keydown":
        ((Handler<KeyEvent>) entry.handler).handle(new KeyEvent(message.get("key"), value,
          "true".equals(message.get("ctrlKey")), "true".equals(message.get("shiftKey")),
          "true".equals(message.get("altKey")), "true".equals(message.get("metaKey"))));
        break;
      case "pointerdown":
      case "pointerup":
        ((Handler<PointerEvent>) entry.handler).handle(new PointerEvent(message.get("pointerType"),
          number(message.get("clientX")), number(message.get("clientY"))));
        break;
      default:
        ((Handler<ValueEvent>) entry.handler).handle(new ValueEvent(value,
          UploadFile.fromWire(message), "true".equals(message.get("undo"))));
    }
  }

  private static double number(String value) {
    try {
      return value == null ? 0 : Double.parseDouble(value);
    } catch (NumberFormatException e) {
      return 0;
    }
  }
}
