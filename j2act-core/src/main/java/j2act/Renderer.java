package j2act;

import j2act.internal.html.Nesting;

import j2act.internal.signals.Errors.NotReadyError;
import j2act.internal.signals.Errors.StatusError;
import j2act.internal.signals.Node;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Walks one component's tree to HTML. Each component renders with its own scope as
 * observer, so its reads subscribe only itself, and gets a data-j2-scope anchor on its root
 * element for targeted morphs (ADR 0003). Lane-only.
 */
final class Renderer {

  private final Tab tab;
  private final long epoch;
  StringBuilder out = new StringBuilder(256);
  /** The CSP nonce for the bootstrap tags, set only when rendering the served page. */
  String nonce;

  Renderer(Tab tab, long epoch) {
    this.tab = tab;
    this.epoch = epoch;
  }

  /** Renders a scope; a read that stops it unwinds up to a boundary, with what is mounted kept (ADR 0031). */
  void renderScope(Scope scope) {
    try {
      if (scope.instance instanceof RegionTag) {
        renderRegion(scope);
      } else if (scope.instance instanceof AttrTag) {
        renderAttr(scope);
      } else if (scope.instance instanceof Reveal) {
        renderReveal(scope);
      } else if (scope.instance instanceof Boundary) {
        renderBoundary(scope);
      } else {
        renderComponent(scope);
      }
    } catch (NotReadyError | StatusError e) {
      unwind(scope);
      throw e;
    }
  }

  /** The render stopped: what it placed stays mounted beside what it had not reached, and handlers stay valid. */
  private void unwind(Scope scope) {
    scope.rendering = false;
    tab.handlers.abort(scope);
    Map<String, Scope> merged = new java.util.LinkedHashMap<>(scope.previousChildren);
    merged.putAll(scope.children);
    scope.children = merged;
    scope.previousChildren = Scope.NO_CHILDREN;
  }


  /** The elements being rendered, innermost first, outside any component's root: what the parser has open there. */
  Nesting.Open open;
  /**
   * Inside a template's content, the view's own or a pending element's, or inside an element the parser reads as text
   * (Nesting.TEXT): inert, where the client finds no region's markers, no attribute region's element and no
   * stub (ADR 0036). What is cut out there stays part of the view around it.
   */
  boolean inert;
  /**
   * Directly in the page's html, outside its head and body elements: the parser puts a comment there under html, not
   * in the body the client looks for stubs in, so a scope placed here is never a stub (Tab.stubbed).
   */
  boolean inDocument;

  private void renderBoundary(Scope scope) {
    // Its wrapper is a div, which the parser must keep where it stands, or the boundary parts from what it wraps.
    Nesting.Fix fix = Nesting.repair("div", open);
    if (fix != null) {
      throw new IllegalStateException(scope.instance.getClass().getSimpleName().toLowerCase() + "(...) cannot stand"
        + " inside <" + open.name + ">, whose parsing would move it out of there (" + fix + "): put the boundary"
        + " around the whole <" + fix.at.name + "> (ADR 0031)");
    }
    if (scope.renderedEpoch == epoch) {
      throw new IllegalStateException("one boundary was rendered twice in the same pass");
    }
    scope.renderedEpoch = epoch;
    tab.clearDirty(scope);
    Boundary<?> boundary = (Boundary<?>) scope.instance;
    String shown;
    if (scope.boundaryOutput == null) {
      // Each of these runs again on its own, in whatever job its flush falls in.
      // A later description may add an on, or take it away, so one is there either way.
      java.util.function.Supplier<?> on = !(boundary instanceof Loading) ? null : () -> {
        java.util.function.Supplier<?> current = ((Loading) scope.instance).on;
        return current == null ? null : Tracking.in(tab, scope, current);
      };
      scope.boundaryOutput = tab.rt.runWithOwner(scope.slot, () -> tab.rt.boundaryNode(boundary instanceof Loading,
        previous -> Tracking.in(tab, scope, () -> renderContent(scope)),
        () -> Tracking.in(tab, scope, () -> renderLoadingFallback(scope)),
        (error, reset) -> Tracking.in(tab, scope, () -> renderErrorFallback(scope, error, reset)), on));
    } else if (scope.contentNode != null) {
      // A new description from the parent: what it wraps may be something else now.
      tab.rt.recomputeNow(scope.contentNode);
      scope.fallbackRedescribed = tab.rt.boundaryRedescribed(scope.boundaryOutput);
    }
    shown = (String) tab.rt.read(scope.boundaryOutput);
    boolean showingFallback = tab.rt.showsFallback(scope.boundaryOutput);
    (boundary instanceof Loading ? tab.showingFallback : tab.showingError).remove(scope);
    if (showingFallback) {
      (boundary instanceof Loading ? tab.showingFallback : tab.showingError).add(scope);
    }
    out.append("<div");
    attribute("data-j2-scope", scope.anchor);
    attribute("data-j2-boundary", "");
    attribute("style", "display:contents");
    out.append('>');
    if (shown != null) {
      out.append(shown);
    }
    out.append("</div>");
  }

  /** A boundary's content, in the engine's own computation under the boundary, so what it places is caught there. */
  private String renderContent(Scope scope) {
    if (scope.contentNode == null && tab.rt.getOwner() instanceof Node) {
      scope.contentNode = (Node) tab.rt.getOwner();
    }
    // It runs again on its own, so this can be a pass of its own, not the one that made it.
    tab.enterRender();
    Renderer inner = new Renderer(tab, tab.renderEpoch());
    inner.open = open;
    inner.inert = inert;
    // Inside the boundary's wrapper, where a stub stays.
    inner.inDocument = false;
    tab.handlers.begin(scope);
    scope.previousChildren = scope.children;
    scope.children = Scope.NO_CHILDREN;
    Scope previousScope = Tracking.swapScope(scope);
    scope.rendering = true;
    // What the last render made goes once this one placed what it keeps of it (keptOrReleased).
    List<CutTag> was = new ArrayList<>(scope.regionsMade);
    scope.regionsMade.clear();
    try {
      // Rows the last render made that this one makes again with the same item are kept (ADR 0036).
      RegionTag.reusing(tab, was, () -> {
        inner.renderChildren(scope, "/0", latest((Boundary<?>) scope.instance).children(), false);
        return null;
      });
      inner.finish(scope);
    } catch (NotReadyError | StatusError e) {
      unwind(scope);
      throw e;
    } finally {
      scope.rendering = false;
      Tracking.swapScope(previousScope);
      tab.exitRender();
      CutTag.dropUnplaced(tab, was);
    }
    return inner.out.toString();
  }

  private String renderLoadingFallback(Scope scope) {
    DomContent fallback = ((Loading) latest((Boundary<?>) scope.instance)).fallback;
    return renderFallback(scope, fallback);
  }

  private String renderErrorFallback(Scope scope, Throwable error, Runnable reset) {
    java.util.function.BiFunction<Throwable, Runnable, ? extends DomContent> fallback = ((Errored) latest((Boundary<?>) scope.instance)).fallback;
    Runnable retry = () -> tab.post(reset);
    return renderFallback(scope, fallback == null ? null : fallback.apply(error, retry));
  }

  /** The fallback renders as a scope of its own, which goes when the content takes over. */
  private String renderFallback(Scope scope, DomContent fallback) {
    // A new description from the parent runs this again with the same fallback on screen, so what is in it keeps its
    // state. Any other run is a fallback coming back, which starts over.
    Scope kept = scope.fallbackScope;
    boolean same = scope.fallbackRedescribed && kept != null && !kept.disposed;
    scope.fallbackRedescribed = false;
    if (kept != null && !same) {
      kept.dispose();
    }
    Scope own = same ? kept : new Scope(tab, scope, scope.address + "/fallback");
    own.instance = scope.instance;
    scope.fallbackScope = own;
    int run = ++own.fallbackRuns;
    tab.rt.onCleanup(() -> {
      // During a hold this comes at the commit, so a later run may have taken the scope already.
      if (scope.fallbackRedescribed || own.fallbackRuns != run) {
        return;
      }
      if (scope.fallbackScope == own) {
        scope.fallbackScope = null;
      }
      own.dispose();
    });
    own.previousChildren = own.children;
    own.children = Scope.NO_CHILDREN;
    tab.enterRender();
    Renderer inner = new Renderer(tab, tab.renderEpoch());
    inner.open = open;
    inner.inert = inert;
    // Inside the boundary's wrapper, where a stub stays.
    inner.inDocument = false;
    tab.handlers.begin(own);
    Scope previousScope = Tracking.swapScope(own);
    try {
      if (fallback != null) {
        inner.renderNode(own, "/fallback", fallback, false);
      }
      inner.finish(own);
    } finally {
      Tracking.swapScope(previousScope);
      tab.exitRender();
    }
    // No effect of its own shows this, so what it no longer places goes now.
    own.removing.forEach(Scope::dispose);
    own.removed();
    // What is in the fallback patches itself, so it needs to find itself in what is around it.
    own.html = inner.out.toString();
    return own.html;
  }

  private static Boundary<?> latest(Boundary<?> boundary) {
    return boundary instanceof Loading ? ((Loading) boundary).latest : ((Errored) boundary).latest;
  }

  /** Boundaries under a reveal show in its order, which the engine keeps under this scope's owner. */
  private void renderReveal(Scope scope) {
    if (scope.renderedEpoch == epoch) {
      throw new IllegalStateException("one reveal was rendered twice in the same pass");
    }
    scope.renderedEpoch = epoch;
    tab.clearDirty(scope);
    Reveal reveal = (Reveal) scope.instance;
    if (scope.revealOwner == null) {
      scope.revealOwner = tab.rt.runWithOwner(scope.slot, () -> tab.rt.createRevealOwner(
        () -> ((Reveal) scope.instance).order, () -> ((Reveal) scope.instance).collapsed));
    }
    tab.handlers.begin(scope);
    scope.previousChildren = scope.children;
    scope.children = Scope.NO_CHILDREN;
    out.append("<div");
    attribute("data-j2-scope", scope.anchor);
    attribute("style", "display:contents");
    out.append('>');
    Scope previousScope = Tracking.swapScope(scope);
    scope.rendering = true;
    // Inside the reveal's wrapper, where a stub stays.
    boolean outerInDocument = inDocument;
    inDocument = false;
    try {
      tab.rt.runWithOwner(scope.revealOwner, () -> {
        renderChildren(scope, "/0", reveal.latest.children(), false);
        return null;
      });
      List<Object> slots = new java.util.ArrayList<>();
      revealSlots(scope, slots);
      tab.rt.revealRendered(scope.revealOwner, slots);
    } finally {
      inDocument = outerInDocument;
      scope.rendering = false;
      Tracking.swapScope(previousScope);
    }
    out.append("</div>");
    finish(scope);
  }

  /** What takes a place in this reveal's order, top to bottom: a boundary keeps what is under it to itself. */
  private static void revealSlots(Scope scope, List<Object> slots) {
    for (Scope child : scope.children.values()) {
      if (child.instance instanceof Reveal) {
        slots.add(child.revealOwner);
      } else if (child.instance instanceof Loading) {
        slots.add(child.boundaryOutput);
      } else {
        revealSlots(child, slots);
      }
    }
  }

  private void renderComponent(Scope scope) {
    if (scope.renderedEpoch == epoch) {
      throw new IllegalStateException("one component object was rendered twice in the same pass: "
        + scope.instance.getClass().getName());
    }
    scope.renderedEpoch = epoch;
    tab.clearDirty(scope);
    tab.handlers.begin(scope);
    scope.previousChildren = scope.children;
    scope.children = Scope.NO_CHILDREN;

    Tag<?> root;
    Scope previousScope = Tracking.swapScope(scope);
    scope.rendering = true;
    // What the last run made goes only once this run placed what it keeps of it: a list made anew where the last one
    // was takes over that one's rows, which would go with it if it went first, as it would when nothing placed it
    // because the view stopped for a value that had not come yet (ADR 0036, 0037).
    List<CutTag> was = new ArrayList<>(scope.regionsMade);
    scope.regionsMade.clear();
    try {
      scope.refreshView();
      if (scope.shapeChanged(scope.instance.getClass())) {
        // Only a page or a layout reaches here: any other starts over when its next description
        // binds, and dev mode mounts changed pages and layouts again.
        tab.engine.log(System.Logger.Level.WARNING, "j2act dev: " + scope.instance.getClass().getName()
          + " has new fields, which stay unset until the page reloads", null);
        scope.shape = Scope.shapeOf(scope.instance.getClass());
      }
      // Rows the last run of the view made that this one makes again with the same item are kept (ADR 0036).
      root = RegionTag.reusing(tab, was, scope::renderView);
    } catch (RuntimeException | Error e) {
      scope.rendering = false;
      Tracking.swapScope(previousScope);
      CutTag.dropUnplaced(tab, was);
      throw e;
    }
    scope.rendering = false;
    Tracking.swapScope(previousScope);
    try {
      emit(scope, root);
      finish(scope);
    } finally {
      CutTag.dropUnplaced(tab, was);
    }
  }

  /**
   * Whether the parser keeps `content` between a region's markers with `at` open (ADR 0036): no element or text in it
   * closes, wraps or moves out what is open outside it, as a div closes a p, a tr gets a tbody of its own directly in
   * a table, and text is fostered out of a row. What a component renders and an unsafeHtml are not looked into.
   */
  static boolean fits(DomContent content, Nesting.Open at) {
    return fits(content, at, at);
  }

  private static boolean fits(DomContent node, Nesting.Open at, Nesting.Open open) {
    if (node instanceof Text) {
      return ((Text) node).text.trim().isEmpty() || stays(Nesting.repair(null, open), at);
    }
    if (node instanceof Fragment) {
      for (DomContent child : ((Fragment) node).children) {
        if (!fits(child, at, open)) {
          return false;
        }
      }
      return true;
    }
    if (node instanceof Hoisted) {
      return fits(((Hoisted) node).tree, at, open);
    }
    if (node instanceof RegionTag) {
      RegionTag region = (RegionTag) node;
      Object content = region.current();
      // What fits between its own markers, with these elements open, fits wherever a region around it stands: its
      // markers are inside that region's. A list of rows kept as they were is not looked into row by row again.
      if (content != null && content == region.fitContent && Nesting.Open.same(open, region.fitAt)) {
        return true;
      }
      return fits((DomContent) content, at, open);
    }
    if (!(node instanceof Tag)) {
      return true;
    }
    Tag<?> tag = (Tag<?>) node;
    Nesting.Fix fix = Nesting.repair(tag.name, open);
    if (!stays(fix, at)) {
      return false;
    }
    if (!(tag instanceof ContainerTag) || tag.name.equalsIgnoreCase("template")
      || Nesting.TEXT.contains(tag.name.toLowerCase(java.util.Locale.ROOT))) {
      return true;
    }
    // Where its children go: inside it, or, for a tag the parser drops or empties, where it stands.
    Nesting.Open inside = fix != null && (fix.repair == Nesting.Repair.DROPS || fix.repair == Nesting.Repair.EMPTIES)
      ? open : Nesting.Open.push(fix != null && fix.repair == Nesting.Repair.CLOSES ? fix.at.up : open, tag.name);
    for (DomContent child : ((ContainerTag<?>) tag).children) {
      if (child != null && !fits(child, at, inside)) {
        return false;
      }
    }
    return true;
  }

  /** Whether a region's content fits at its markers, which it remembers for the regions around it. */
  private boolean fitsHere(RegionTag region, DomContent content) {
    if (content != null && content == region.fitContent && Nesting.Open.same(open, region.fitAt)) {
      return true;
    }
    if (!fits(content, open)) {
      return false;
    }
    region.fitContent = content;
    region.fitAt = open;
    return true;
  }

  /** Whether what the parser does leaves what is open at a region's markers alone. */
  private static boolean stays(Nesting.Fix fix, Nesting.Open at) {
    return fix == null || fix.repair == Nesting.Repair.DROPS || fix.repair == Nesting.Repair.EMPTIES
      || at == null || !at.within(fix.at);
  }

  /** A region (ADR 0036): what its node holds now, between the markers that patches find it by. */
  private void renderRegion(Scope scope) {
    if (scope.renderedEpoch == epoch) {
      throw new IllegalStateException("one region was rendered twice in the same pass");
    }
    scope.renderedEpoch = epoch;
    tab.clearDirty(scope);
    tab.handlers.begin(scope);
    DomContent content;
    Scope previousScope = Tracking.swapScope(scope);
    try {
      content = ((RegionTag) scope.instance).content();
    } finally {
      Tracking.swapScope(previousScope);
    }
    RegionTag region = (RegionTag) scope.instance;
    Object renderedBefore = scope.renderedContent;
    scope.renderedContent = null;
    if (region.rows != null && content instanceof Fragment
        && (renderRowsByDiff(scope, (Fragment) content, renderedBefore) || rowsFit((Fragment) content))) {
      if (scope.renderedContent != content) {
        renderRows(scope, (Fragment) content);
      }
      return;
    }
    if (scope.rowScopes != null) {
      // No longer a list, or its rows cannot stand here: what it had of rows goes as any children do, and the page has
      // them as something else.
      scope.listFrom(null);
      scope.pageRows = null;
    }
    scope.previousChildren = scope.children;
    scope.children = Scope.NO_CHILDREN;
    if (region.rows != null && content != null) {
      // Its rows would not stay between its markers: the view that made it places them, as it does any region's.
      tab.markDirty(region.creator);
      content = null;
    }
    if (!java.util.Objects.equals(keyOf(content), region.key) || !fitsHere(region, content)) {
      // Keyed by what it showed when made, as the plain build's slot would be: another key is another slot, which
      // only the view that made it can place, so that view runs again and what was here goes. And so for what the
      // parser would move out of its markers: placed by that view, it is part of what is around it.
      tab.markDirty(region.creator);
      content = null;
    }
    out.append("<!--j2:").append(scope.anchor).append("-->");
    if (content != null) {
      renderNode(scope, "", content, false);
    }
    out.append("<!--/j2:").append(scope.anchor).append("-->");
    finish(scope);
    scope.renderedContent = content;
  }

  /** Whether every row of a list stays between its markers here: a row kept as it was is not looked into again. */
  private boolean rowsFit(Fragment rows) {
    for (DomContent row : rows.children) {
      if (!fitsHere((RegionTag) row, (DomContent) ((RegionTag) row).current())) {
        return false;
      }
    }
    return true;
  }

  /**
   * A list (ADR 0036, KeyedRows): its rows in its order, each the scope it was unless its row is new. What it renders
   * is only its markers, which is all that what is around it holds of it; its rows are its scope's own (Scope.rows).
   * A row that stays is neither rendered nor looked up again, and the children it had are changed, not made anew, so
   * the pass does nothing for the rows that stay but see that they did.
   */
  private void renderRows(Scope scope, Fragment content) {
    List<Scope> was = scope.rowScopes;
    if (was == null) {
      // Becoming a list: what it had are children like any, and the page has them as something else.
      was = new ArrayList<>(scope.children.values());
      scope.pageRows = null;
    }
    // Nothing swaps them: a pass that stops partway leaves the children as they are (unwind).
    scope.previousChildren = Scope.NO_CHILDREN;
    scope.rowsBase = null;
    long mark = ++tab.rowMarks;
    List<Scope> now = new j2act.internal.store.Vec<>();
    List<Scope> added = new ArrayList<>(0);
    try {
      for (DomContent child : content.children) {
        RegionTag row = (RegionTag) child;
        java.util.function.Supplier<RegionTag> again = row.again;
        row.again = null;
        Scope s = row.shownIn;
        if (s != null && !s.disposed && s.parent == scope && s.rowMark != mark && s.instance instanceof CutTag
            && ((CutTag) s.instance).node == row.node && s.rowIn == scope) {
          // Its own scope, where it was: kept as it is, or rendered again if what its node holds changed.
          keepRow(s, row, mark);
          now.add(s);
          continue;
        }
        // Made anew only when another scope shows it: a row never shown, as one a run that stopped made, is placed.
        now.add(placeRow(scope, again != null && row.shownIn != null ? again.get() : row, mark, now.size(), added));
      }
    } catch (RuntimeException | Error e) {
      unplace(scope, added);
      throw e;
    }
    for (Scope old : was) {
      if (old.rowMark != mark && old.rowIn == scope) {
        scope.children.remove(old.address);
        scope.removingToWrite().add(old);
        old.rowIn = null;
      } else if (old.rowMark != mark && scope.children.get(old.address) == old) {
        // A child it had before it was a list.
        scope.children.remove(old.address);
        scope.removingToWrite().add(old);
      }
    }
    endRows(scope, content, now);
  }

  /**
   * A list's pass that moves its rows by what its list's log said since the content it rendered last (KeyedRows.diff):
   * only the places that came or changed are looked at and placed, every other row is the scope it was, untouched.
   * False when that does not hold: the pass then looks at every row.
   */
  private boolean renderRowsByDiff(Scope scope, Fragment content, Object renderedBefore) {
    List<Scope> was = scope.rowScopes;
    RegionTag region = (RegionTag) scope.instance;
    List<int[]> diff = was == null || region.rows == null ? null : region.rows.diff(content, renderedBefore);
    if (diff == null || scope.rowsOpen != open || scope.rowsInert != inert) {
      return false;
    }
    // A fork of the rows it had, at once: what follows writes only where the log says.
    @SuppressWarnings("unchecked")
    List<Scope> now = was instanceof j2act.internal.store.Vec ? ((j2act.internal.store.Vec<Scope>) was).fork()
      : new j2act.internal.store.Vec<>(was);
    java.util.Set<Scope> going = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    // The rows whose place only changed in place, by where that place stands as later splices move it: such a row, if
    // it comes back to its own place, never left it on the page.
    java.util.Map<Scope, Integer> inPlace = null;
    for (int[] op : diff) {
      int at = op[0];
      if (op[1] < 0) {
        Scope there = now.get(at);
        if (there != null) {
          going.add(there);
          if (inPlace == null) {
            inPlace = new java.util.IdentityHashMap<>();
          }
          inPlace.put(there, at);
        }
        now.set(at, null);
      } else {
        List<Scope> gone = now.subList(at, at + op[1]);
        going.addAll(gone);
        gone.clear();
        if (op[2] > 0) {
          now.addAll(at, java.util.Collections.nCopies(op[2], (Scope) null));
        }
        if (inPlace != null) {
          for (java.util.Iterator<Map.Entry<Scope, Integer>> it = inPlace.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Scope, Integer> e = it.next();
            int place = e.getValue();
            if (place >= at + op[1]) {
              e.setValue(place + op[2] - op[1]);
            } else if (place >= at) {
              // Its place was spliced out: wherever it comes, it moved.
              it.remove();
            }
          }
        }
      }
    }
    going.remove(null);
    if (now.size() != content.children.size()) {
      return false;
    }
    // What comes must stay between the markers, as every row did: only the rows placed are looked at.
    int[] holes = j2act.internal.store.ListLog.placed(diff);
    for (int p : holes) {
      RegionTag row = (RegionTag) content.children.get(p);
      if (!fitsHere(row, (DomContent) row.current())) {
        return false;
      }
    }
    scope.previousChildren = Scope.NO_CHILDREN;
    long mark = ++tab.rowMarks;
    List<Scope> added = new ArrayList<>(0);
    int[] placed = new int[holes.length];
    int count = 0;
    try {
      for (int p : holes) {
        RegionTag row = (RegionTag) content.children.get(p);
        java.util.function.Supplier<RegionTag> again = row.again;
        row.again = null;
        Scope s = row.shownIn;
        Scope at;
        if (s != null && going.contains(s) && !s.disposed && s.parent == scope && s.instance instanceof CutTag
            && ((CutTag) s.instance).node == row.node && s.rowIn == scope) {
          // A row that moved: its own scope.
          keepRow(s, row, mark);
          at = s;
        } else {
          at = placeRow(scope, again != null && row.shownIn != null ? again.get() : row, mark, p, added);
        }
        if (going.remove(at)) {
          Integer stood = inPlace == null ? null : inPlace.get(at);
          if (stood != null && stood == p) {
            // On the page already, where it stood: patched if it changed, not moved.
            at.rowStayMark = mark;
          } else {
            // On the page already, in another place or with other content: moved, and patched if it changed.
            at.rowWasMark = mark;
          }
        }
        now.set(p, at);
        placed[count++] = p;
      }
    } catch (RuntimeException | Error e) {
      unplace(scope, added);
      throw e;
    }
    List<Scope> gone = new ArrayList<>(going.size());
    for (Scope old : going) {
      if (old.rowIn == scope) {
        scope.children.remove(old.address);
        scope.removingToWrite().add(old);
        old.rowIn = null;
        gone.add(old);
      }
    }
    scope.rowsBase = was;
    scope.rowsGone = gone;
    scope.rowsPlaced = java.util.Arrays.copyOf(placed, count);
    scope.rowsPlacedMark = mark;
    endRows(scope, content, now);
    return true;
  }

  /** A row kept in its own scope: rendered again only if what its node holds changed. */
  private void keepRow(Scope s, RegionTag row, long mark) {
    s.rowMark = mark;
    s.placedOpen = open;
    s.placedInert = inert;
    s.placedInDocument = inDocument;
    if (!kept(s, row)) {
      s.renderInParent();
    }
  }

  /** A row placed at its key's slot: the scope there, or one coming back from removing, or a new one. */
  private Scope placeRow(Scope scope, RegionTag row, long mark, int position, List<Scope> added) {
    String local = "/k" + row.listKey + "@" + RegionTag.class.getName();
    String address = scope.address + local;
    Scope at = scope.children.get(address);
    if (at != null && at.rowMark == mark) {
      // A key the list has twice: the second is a slot of its own.
      tab.engine.log(System.Logger.Level.WARNING, "duplicate key " + row.listKey + " in each(items, key, row) at "
        + scope.address + "; each item needs a key of its own (ADR 0036)", null);
      local = local + "#dup" + position;
      address = scope.address + local;
      at = scope.children.get(address);
    }
    if (at == null) {
      for (java.util.Iterator<Scope> it = scope.removing.iterator(); it.hasNext(); ) {
        Scope going = it.next();
        if (going.address.equals(address)) {
          // Not placed by the last pass, but that pass has not shown yet, so it is still there.
          at = going;
          it.remove();
          break;
        }
      }
    }
    if (at == null || at.disposed) {
      at = new Scope(tab, scope, address, row);
      added.add(at);
    }
    at.localPath = local;
    at.bind(row);
    scope.placeChild(address, at);
    at.rowIn = scope;
    at.rowMark = mark;
    at.placedOpen = open;
    at.placedInert = inert;
    at.placedInDocument = inDocument;
    if (!kept(at, row)) {
      at.renderInParent();
    }
    return at;
  }

  /** A row stopped this pass: the list stays as it was, and the scopes made for it go as unplaced children do. */
  private static void unplace(Scope scope, List<Scope> added) {
    for (Scope s : added) {
      if (scope.children.get(s.address) == s) {
        scope.children.remove(s.address);
        scope.removingToWrite().add(s);
      }
      s.rowIn = null;
    }
  }

  private void endRows(Scope scope, Fragment content, List<Scope> now) {
    scope.listFrom(now);
    scope.rowsOpen = open;
    scope.rowsInert = inert;
    out.append("<!--j2:").append(scope.anchor).append("--><!--/j2:").append(scope.anchor).append("-->");
    tab.handlers.end(scope);
    scope.codeEpoch = tab.engine.codeEpoch;
    scope.renderedContent = content;
  }

  /** An attribute region (ADR 0036): its value set on its tag, and the attributes that gives, for its patch. */
  private void renderAttr(Scope scope) {
    if (scope.renderedEpoch == epoch) {
      throw new IllegalStateException("one attribute region was rendered twice in the same pass");
    }
    scope.renderedEpoch = epoch;
    tab.clearDirty(scope);
    Scope previousScope = Tracking.swapScope(scope);
    try {
      out.append(((AttrTag) scope.instance).render());
    } finally {
      Tracking.swapScope(previousScope);
    }
  }

  /** The scope rendered: handlers no element uses go, and so do children it did not place again. */
  private void finish(Scope scope) {
    tab.handlers.end(scope);
    scope.codeEpoch = tab.engine.codeEpoch;

    Map<Scope, Boolean> kept = new IdentityHashMap<>();
    for (Scope child : scope.children.values()) {
      kept.put(child, Boolean.TRUE);
    }
    for (Scope old : scope.previousChildren.values()) {
      if (!kept.containsKey(old)) {
        scope.removingToWrite().add(old);
      }
    }
    scope.previousChildren = Scope.NO_CHILDREN;
  }

  private void emit(Scope scope, Tag<?> root) {
    if ("html".equals(root.name) && root instanceof ContainerTag) {
      if (scope == tab.root) {
        renderDocument(scope, (ContainerTag<?>) root);
      } else {
        renderOutlet(scope, (ContainerTag<?>) root);
      }
    } else {
      renderTag(scope, "", root, scope.anchor);
    }
  }

  /**
   * The tab root's html: the body renders first so nested frames record their heads,
   * then the merged head is written in front of it (ADR 0007).
   */
  private void renderDocument(Scope scope, ContainerTag<?> html) {
    StringBuilder document = out;
    out = new StringBuilder(1024);
    // Every head of the html, in order, merged as if they were one.
    List<ContainerTag<?>> heads = new java.util.ArrayList<>(1);
    List<DomContent> children = html.children;
    boolean outerInDocument = inDocument;
    inDocument = true;
    try {
      for (int i = 0; i < children.size(); i++) {
        DomContent child = documentChild(children.get(i));
        if (child instanceof ContainerTag && "head".equals(((ContainerTag<?>) child).name)) {
          heads.add((ContainerTag<?>) child);
        } else if (child != null) {
          renderNode(scope, "/" + i, child, false);
        }
      }
    } finally {
      inDocument = outerInDocument;
    }
    String body = out.toString();
    out = document;
    tab.heads.record(scope, heads);
    out.append("<html");
    attribute("data-j2-scope", scope.anchor);
    for (Map.Entry<String, String> attr : html.attributes.entrySet()) {
      attribute(attr.getKey(), attr.getValue());
    }
    out.append("><head>").append(tab.mergedHead(nonce)).append("</head>").append(body).append("</html>");
  }

  /**
   * A nested frame's html inside a layout: its body children render in a display:contents
   * wrapper that carries the anchor, and its head joins the document head.
   */
  private void renderOutlet(Scope scope, ContainerTag<?> html) {
    out.append("<div");
    attribute("data-j2-scope", scope.anchor);
    attribute("data-j2-outlet", "");
    attribute("style", "display:contents");
    out.append('>');
    List<ContainerTag<?>> heads = new java.util.ArrayList<>(1);
    List<DomContent> children = html.children;
    // Inside the outlet's wrapper, where a stub stays.
    boolean outerInDocument = inDocument;
    inDocument = false;
    try {
      for (int i = 0; i < children.size(); i++) {
        DomContent child = documentChild(children.get(i));
        if (child instanceof ContainerTag && "head".equals(((ContainerTag<?>) child).name)) {
          heads.add((ContainerTag<?>) child);
        } else if (child instanceof ContainerTag && "body".equals(((ContainerTag<?>) child).name)) {
          renderChildren(scope, "/" + i, ((ContainerTag<?>) child).children, false);
        } else if (child != null) {
          renderNode(scope, "/" + i, child, false);
        }
      }
    } finally {
      inDocument = outerInDocument;
    }
    tab.heads.record(scope, heads);
    out.append("</div>");
  }

  private void renderTag(Scope scope, String path, Tag<?> tag, String anchor) {
    // Its attribute regions run first, inside this pass, setting what the tag's attributes are now.
    List<Scope> attrs = null;
    for (int i = 0; i < tag.attrRegions.size(); i++) {
      if (attrs == null) {
        attrs = new java.util.ArrayList<>();
      }
      if (inert) {
        // Set here, as its own scope would, and read by the scope around it, which renders again when it changes.
        tag.attrRegions.get(i).render();
        continue;
      }
      attrs.add(place(scope, path + "/@" + i, tag.attrRegions.get(i), false));
    }
    out.append('<').append(tag.name);
    if (anchor != null) {
      attribute("data-j2-scope", anchor);
    }
    String controlled = Html.controlled(tag);
    if (controlled != null) {
      attribute("data-j2-controlled", controlled);
    }
    for (Map.Entry<String, String> attr : tag.attributes.entrySet()) {
      if (!Html.isTextareaText(tag, attr.getKey())) {
        attribute(attr.getKey(), attr.getValue());
      }
    }
    if (attrs != null) {
      for (Scope attr : attrs) {
        // With its empty value written out, so data-j2-a-s2 never reads as the start of data-j2-a-s21.
        out.append(' ').append(Scope.attrMark(attr.anchor));
      }
    }
    for (Map.Entry<String, Handler<?>> event : tag.events.entrySet()) {
      String id = tab.handlers.register(scope, path, event.getKey(), event.getValue());
      attribute("data-j2-" + event.getKey(), id);
    }
    if (tag.debounceMillis >= 0) {
      attribute("data-j2-debounce", String.valueOf(tag.debounceMillis));
    }
    if (tag.preload != null) {
      attribute("data-j2-preload", tag.preload == Preload.INTENT ? "intent" : "none");
    }
    if (tag.throttleMillis >= 0) {
      attribute("data-j2-throttle", String.valueOf(tag.throttleMillis));
    }
    if (tag.keyFilter != null) {
      attribute("data-j2-keys", tag.keyFilter);
    }
    for (Map.Entry<String, Tag.ActionBinding> action : tag.actions.entrySet()) {
      String[] bound = tab.clients.bindAction(scope, path, action.getKey(), action.getValue());
      attribute("data-j2-" + action.getKey(), bound[0]);
      attribute("data-j2-call-" + action.getKey(), bound[1]);
    }
    Clients.Binding client = tag.client == null ? null : tab.clients.bind(scope, path, tag.client, epoch);
    if (client != null) {
      // Like LiveView hooks, a client element has an id: morphs match it and never replace it.
      if (!tag.attributes.containsKey("id")) {
        attribute("id", "j2c-" + client.id);
      }
      attribute("data-j2-client", client.id);
      attribute("data-j2-module", client.url);
      attribute("data-j2-export", client.export);
      if (client.style != null) {
        attribute("data-j2-css", client.style);
      }
      if (client.props != null) {
        attribute("data-j2-props", client.props);
      }
    }
    out.append('>');
    if (tag.isVoid()) {
      if (client != null && !client.slots.isEmpty()) {
        throw new IllegalStateException("<" + tag.name + "> is a void element, so it cannot carry the DomContent props of "
          + client.export + " (ADR 0022)");
      }
      return;
    }
    if (client != null) {
      for (Clients.Slot slot : client.slots) {
        out.append("<div");
        attribute("data-j2-slot", slot.id);
        attribute("style", "display:contents");
        out.append('>');
        renderNode(scope, path + "/slot:" + slot.name, slot.content, false);
        out.append("</div>");
      }
    }
    if (tag.pending != null) {
      out.append("<template data-j2-pending>");
      boolean wasInert = inert;
      inert = true;
      try {
        renderNode(scope, path + "/pending", tag.pending, false);
      } finally {
        inert = wasInert;
      }
      out.append("</template>");
    }
    Nesting.Open outer = open;
    boolean outerInert = inert;
    boolean outerInDocument = inDocument;
    inDocument = false;
    // As the parser has it: any case, and below an element it reads as text, all of what is there is text.
    open = Nesting.Open.push(open, tag.name);
    inert |= open.name.equals("template") || Nesting.TEXT.contains(open.name);
    int contentStart = out.length();
    try {
      String text = Html.textareaText(tag);
      if (text != null) {
        Html.escape(text, out);
      } else {
        renderChildren(scope, path, ((ContainerTag<?>) tag).children, Html.isRawText(open.name));
      }
    } finally {
      open = outer;
      inert = outerInert;
      inDocument = outerInDocument;
    }
    if (Html.dropsFirstNewline(tag.name) && out.length() > contentStart && out.charAt(contentStart) == '\n') {
      out.insert(contentStart, '\n');
    }
    out.append("</").append(tag.name).append('>');
  }

  private void renderChildren(Scope scope, String path, List<DomContent> children, boolean rawText) {
    for (int i = 0; i < children.size(); i++) {
      DomContent child = children.get(i);
      if (child == null) {
        continue;
      }
      Object key = keyOf(child);
      String segment = key != null ? "k" + key : String.valueOf(i);
      renderNode(scope, path + "/" + segment, child, rawText);
    }
  }

  private void renderNode(Scope scope, String path, DomContent node, boolean rawText) {
    if (node instanceof Text) {
      if (rawText) {
        Html.rawText(((Text) node).text, out);
      } else {
        Html.escape(((Text) node).text, out);
      }
    } else if (node instanceof UnsafeHtml) {
      out.append(((UnsafeHtml) node).html);
    } else if (node instanceof Fragment) {
      renderChildren(scope, path, ((Fragment) node).children, rawText);
    } else if (node instanceof Hoisted) {
      Hoisted constant = (Hoisted) node;
      if (rawText) {
        renderNode(scope, path, constant.tree, true);
      } else {
        String html = constant.html;
        if (html == null) {
          // Rendered as any tree is, once: nothing in it reads, binds a handler or places a component.
          StringBuilder outer = out;
          out = new StringBuilder();
          try {
            renderNode(scope, path, constant.tree, false);
            html = out.toString();
          } finally {
            out = outer;
          }
          constant.html = html;
        }
        out.append(html);
      }
    } else if (node instanceof Tag) {
      renderTag(scope, path, (Tag<?>) node, null);
    } else if (node instanceof RegionTag && (rawText || inert || !fits((DomContent) ((RegionTag) node).current(), open))) {
      // Where no marker can stand, or the parser would move it out of its markers, it is part of what is around it,
      // which runs again for it.
      DomContent content = ((RegionTag) node).content();
      if (content != null) {
        renderNode(scope, path, content, rawText);
      }
    } else if (node instanceof ComponentTag) {
      place(scope, path, (ComponentTag<?>) node);
    } else {
      throw new IllegalArgumentException("unknown node " + node.getClass().getName());
    }
  }

  /** Finds or creates the child's scope: a route's frame is its own, anything else matches by slot (ADR 0031). */
  private void place(Scope parent, String path, ComponentTag<?> component) {
    if (component.routeFrame && component.scope == null && !tab.holdsFrame(component)) {
      // A route frame the router let go, still held by what is rendering, as a layout's child handed on in a Prop: it
      // is never set up again, and what holds it renders again with what replaced it (ADR 0011). One the router still
      // has, as a child a layout hid and shows again, is set up anew.
      return;
    }
    place(parent, path, component, true);
  }

  /** emit: what it renders goes into this pass's HTML; an attribute region's goes only into its own patches. */
  private Scope place(Scope parent, String path, ComponentTag<?> component, boolean emit) {
    Scope child;
    String local = path + "@" + component.getClass().getName();
    if (component instanceof RegionTag && ((RegionTag) component).again != null) {
      // A row kept for its item goes back where it is shown, or it is made anew: its node is that scope's, and an
      // unkeyed row that moved would land in another row's (ADR 0036).
      RegionTag kept = (RegionTag) component;
      Scope was = kept.shownIn;
      java.util.function.Supplier<RegionTag> again = kept.again;
      kept.again = null;
      if (was == null) {
        // Never shown, as a row a run that stopped made: it is placed as it is.
      } else if (was.disposed || was.parent != parent || !local.equals(was.localPath)
          || !(was.instance instanceof CutTag) || ((CutTag) was.instance).node != kept.node
          || parent.children.containsKey(was.address)) {
        component = again.get();
      } else {
        // Its own scope, where it was: no address to build or look up.
        parent.removing.remove(was);
        was.bind(component);
        return placed(parent, was, component, emit);
      }
    }
    Scope frame = component.scope;
    if (frame != null && frame.parent != parent && component.routeFrame && frame.renderedEpoch != epoch) {
      // A route frame is the router's, owned by its layout (Scope.frame): whatever scope places it holds it, as a
      // preloaded page adopted where the layout puts its child, or a child a layout wraps one time and not the next.
      // Its nodes keep the boundaries they were made under, as Solid's do: placed under other ones, it is set up anew.
      if (tab.rt.placesInContextOf(frame.slot)) {
        frame.moveTo(parent);
        // Its Retained State is saved where it stands now, where a fresh mount placed as it is would look (slotPath).
        frame.localPath = local;
        tab.rt.reparentSlotOwner(frame.slot);
      } else {
        frame.dispose();
      }
    }
    if (component.scope != null) {
      child = component.scope;
      if (child.parent != parent) {
        throw new IllegalStateException("one " + component.getClass().getName() + " was rendered in two places;"
          + " call its factory for each (ADR 0031)");
      }
      if (child.localPath == null) {
        // An adopted preloaded page (ADR 0011): its slot is where it renders now.
        child.localPath = local;
      }
      // Placed again before the pass that dropped it showed.
      parent.removing.remove(child);
    } else {
      String address = parent.address + local;
      if (parent.children.containsKey(address)) {
        tab.engine.log(System.Logger.Level.WARNING, "duplicate slot " + address
          + "; give repeated siblings distinct withKey values (ADR 0019)", null);
        local = local + "#dup" + parent.children.size();
        address = parent.address + local;
      }
      child = parent.previousChildren.get(address);
      if (child == null) {
        // Not placed by the last pass, but that pass has not shown yet, so it is still there.
        for (java.util.Iterator<Scope> it = parent.removing.iterator(); it.hasNext();) {
          Scope going = it.next();
          if (going.address.equals(address)) {
            child = going;
            it.remove();
            break;
          }
        }
      }
      if (child == null || child.disposed) {
        child = component instanceof CutTag ? new Scope(tab, parent, address, (CutTag) component)
          : component.routeFrame ? Scope.frame(tab, parent, address) : new Scope(tab, parent, address);
      }
      child.localPath = local;
      child.bind(component);
    }
    return placed(parent, child, component, emit);
  }

  private Scope placed(Scope parent, Scope child, ComponentTag<?> component, boolean emit) {
    parent.placeChild(child.address, child);
    child.placedOpen = open;
    child.placedInert = inert;
    child.placedInDocument = inDocument;
    String rendered = kept(child, component) ? child.rendered : child.renderInParent();
    if (emit) {
      out.append(rendered);
    }
    return child;
  }

  /**
   * A region placed again with the node it shows already, as a row of a list kept for its unchanged item (ADR 0036):
   * when it rendered in this very pass, or when what its node holds is the very content it last rendered, what it
   * rendered is what it renders, and it is not rendered again. A region inside it that changed patches itself.
   */
  private boolean kept(Scope child, ComponentTag<?> component) {
    if (!(component instanceof RegionTag) || !(child.instance instanceof RegionTag) || child.rendered == null
        || child.effect == null || child.dirty || child.renderFailure != null
        || ((CutTag) child.instance).node != ((CutTag) component).node) {
      return false;
    }
    return child.renderedEpoch == epoch
      || child.renderedContent != null && child.renderedContent == ((RegionTag) component).current();
  }

  /** The head and body of a page are found by what they are, so a constant is looked into (ADR 0036). */
  /**
   * A child of a page's html as what it is: html(...)'s arguments are never cut, but html().with(...)'s are, and a head
   * or body is found by being one. A region there renders as part of the page's view, which renders again for it.
   */
  private static DomContent documentChild(DomContent node) {
    while (node instanceof RegionTag || node instanceof Hoisted) {
      node = node instanceof Hoisted ? ((Hoisted) node).tree : ((RegionTag) node).content();
    }
    return node;
  }

  private static Object keyOf(DomContent node) {
    if (node instanceof Tag) {
      return ((Tag<?>) node).key;
    }
    if (node instanceof ComponentTag) {
      return ((ComponentTag<?>) node).key;
    }
    if (node instanceof Hoisted) {
      return ((Hoisted) node).key();
    }
    return null;
  }

  private void attribute(String name, String value) {
    out.append(' ').append(name);
    if (!value.isEmpty()) {
      out.append("=\"");
      Html.escape(value, out);
      out.append('"');
    }
  }
}
