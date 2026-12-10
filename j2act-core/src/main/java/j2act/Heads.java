package j2act;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The head children each frame rendered last, merged into the page's one head (ADR 0007):
 * title and meta child-wins, link and script deduplicated.
 */
final class Heads {

  private final Map<Scope, Map<String, String>> byScope = new IdentityHashMap<>();
  /** Counts changes of what the frames rendered, so a merge that changes nothing is not made again. */
  private long version;
  private long mergedAt = -1;
  private Scope[] mergedFrames;
  private String mergedHtml;

  /** What a frame's heads hold, in order, as if they were one head. */
  void record(Scope scope, List<ContainerTag<?>> heads) {
    if (heads.isEmpty()) {
      if (byScope.remove(scope) != null) {
        version++;
      }
      return;
    }
    Map<String, String> items = new LinkedHashMap<>();
    int seq = 0;
    for (ContainerTag<?> head : heads) {
      record(head, scope, items, seq);
      seq += head.children.size();
    }
    if (!sameInOrder(items, byScope.put(scope, items))) {
      version++;
    }
  }

  private static void record(ContainerTag<?> head, Scope scope, Map<String, String> items, int seq) {
    for (DomContent child : head.children) {
      // The head is merged as a whole, so a region in it is part of the view around it (ADR 0036).
      while (child instanceof RegionTag || child instanceof Hoisted) {
        child = child instanceof Hoisted ? ((Hoisted) child).tree : ((RegionTag) child).content();
      }
      if (child == null) {
        continue;
      }
      StringBuilder html = new StringBuilder();
      try {
        StaticRenderer.render(child, html, false);
      } catch (java.io.IOException e) {
        throw new IllegalStateException(e);
      }
      items.put(key(child, scope.anchor + "#" + seq++), html.toString());
    }
  }

  /** The same children in the same order: the order is the head's, as CSS precedence is, so it counts. */
  private static boolean sameInOrder(Map<String, String> now, Map<String, String> was) {
    return was != null && new java.util.ArrayList<>(now.entrySet()).equals(new java.util.ArrayList<>(was.entrySet()));
  }

  void forget(Scope scope) {
    if (byScope.remove(scope) != null) {
      version++;
    }
  }

  void clear() {
    byScope.clear();
    version++;
  }

  /** The merged children: the route's frames from the outer layout in, then any other scope's. */
  String merged(List<ComponentTag<?>> frames) {
    // The same heads in the same frames: the same merge, which every flush asks for.
    Scope[] now = new Scope[frames.size()];
    for (int i = 0; i < now.length; i++) {
      now[i] = frames.get(i).scope;
    }
    if (mergedAt == version && java.util.Arrays.equals(now, mergedFrames)) {
      return mergedHtml;
    }
    mergedHtml = merge(frames);
    mergedAt = version;
    mergedFrames = now;
    return mergedHtml;
  }

  private String merge(List<ComponentTag<?>> frames) {
    Map<String, String> merged = new LinkedHashMap<>();
    Set<Scope> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    for (ComponentTag<?> frame : frames) {
      if (frame.scope != null && byScope.containsKey(frame.scope)) {
        merged.putAll(byScope.get(frame.scope));
        seen.add(frame.scope);
      }
    }
    for (Map.Entry<Scope, Map<String, String>> entry : byScope.entrySet()) {
      if (!seen.contains(entry.getKey())) {
        merged.putAll(entry.getValue());
      }
    }
    StringBuilder b = new StringBuilder();
    merged.values().forEach(b::append);
    return b.toString();
  }

  private static String key(DomContent node, String unique) {
    if (!(node instanceof Tag)) {
      return unique;
    }
    Tag<?> tag = (Tag<?>) node;
    Map<String, String> a = tag.attributes;
    switch (tag.name) {
      case "title":
      case "base":
        return tag.name;
      case "meta":
        if (a.containsKey("charset")) {
          return "meta:charset";
        }
        if (a.containsKey("name")) {
          return "meta:name:" + a.get("name");
        }
        if (a.containsKey("property")) {
          return "meta:property:" + a.get("property");
        }
        if (a.containsKey("http-equiv")) {
          return "meta:http-equiv:" + a.get("http-equiv");
        }
        return unique;
      case "link":
        return a.containsKey("href") ? "link:" + a.get("rel") + ":" + a.get("href") : unique;
      case "script":
        return a.containsKey("src") ? "script:" + a.get("src") : unique;
      default:
        return unique;
    }
  }
}
