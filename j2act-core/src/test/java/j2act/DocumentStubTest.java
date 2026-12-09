package j2act;

import static j2act.Reactive.*;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * A component placed directly in a page's html never goes as a stub (ADR 0036): the parser puts a comment there under
 * html, and the client looks for stubs only in the body, so the page's content would disappear.
 */
class DocumentStubTest {

  /** Renders the page's body; reads nothing the page's title does. */
  static final class Body extends ComponentTag<Body> {
    private final Signal<String> title;

    Body(Signal<String> title) {
      this.title = title;
    }

    @Override protected View setup() {
      return () -> T.tag("body", T.button("rename").onClick(e -> title.set(title.get() + "!")), T.span("content"));
    }
  }

  /** Renders a div straight in the html, which the parser puts in a body it makes. */
  static final class Loose extends ComponentTag<Loose> {
    private final Signal<String> title;

    Loose(Signal<String> title) {
      this.title = title;
    }

    @Override protected View setup() {
      return () -> T.div(T.button("rename").onClick(e -> title.set(title.get() + "!")), T.span("content"));
    }
  }

  static final class BodyPage extends LiveComponent<BodyPage> {
    @Override protected View setup() {
      var title = createSignal("t");
      return () -> T.tag("html", T.tag("head", T.tag("title", title.get())), new Body(title));
    }
  }

  static final class LoosePage extends LiveComponent<LoosePage> {
    @Override protected View setup() {
      var title = createSignal("t");
      return () -> T.tag("html", T.tag("head", T.tag("title", title.get())), new Loose(title));
    }
  }

  /** Never changes once rendered. */
  static final class Steady extends ComponentTag<Steady> {
    @Override protected View setup() {
      return () -> T.span("steady");
    }
  }

  /**
   * A boundary directly in the html, whose content runs again on its own: what it places is inside its div, where a
   * stub stays.
   */
  static final class BoundaryPage extends LiveComponent<BoundaryPage> {
    @Override protected View setup() {
      var n = createSignal(0);
      return () -> T.tag("html", T.tag("head", T.tag("title", "t")), loading(() -> new Fragment(java.util.Arrays.asList(
        T.button("n " + n.get()).onClick(e -> n.set(n.get() + 1)), new Steady()))).withFallback(T.span("…")));
    }
  }

  @Test
  void aComponentInsideABoundaryStraightInTheHtmlIsStillAStub() {
    try (Harness h = new Harness(BoundaryPage::new)) {
      String html = h.load();
      h.connect();
      String patch = Harness.last(h.click(Harness.clickOn(html, "n 0")), "patch");
      assertTrue(patch.contains("n 1"), patch);
      assertTrue(patch.contains("<!--j2=") && !patch.contains("steady"), "the unchanged component goes as a stub: " + patch);
      assertTrue(h.page().contains(">steady</span>") && h.page().contains("n 1"), h.page());
    }
  }

  @Test
  void aComponentRenderingTheBodyGoesWholeWhenThePageChanges() {
    check(new Harness(BodyPage::new));
  }

  @Test
  void aComponentStraightInTheHtmlGoesWholeWhenThePageChanges() {
    check(new Harness(LoosePage::new));
  }

  private static void check(Harness harness) {
    try (Harness h = harness) {
      String html = h.load();
      h.connect();
      String first = Harness.last(h.click(Harness.clickOn(html, "rename")), "patch");
      assertTrue(first.contains("<title>t!</title>"), first);
      assertFalse(first.contains("<!--j2="), "nothing directly in the html is a stub: " + first);
      assertTrue(h.page().contains("<span>content</span>"), h.page());
      String second = Harness.last(h.click(Harness.clickOn(h.page(), "rename")), "patch");
      assertTrue(second.contains("<title>t!!</title>") && !second.contains("<!--j2="), second);
      assertTrue(h.page().contains("<span>content</span>"), h.page());
    }
  }

  @Test
  void thePageModelRejectsAComponentTurningFromADivIntoTheBody() {
    String before = "<html><head></head><div data-j2-scope=\"s2\">a</div></html>";
    String after = "<html><head></head><body data-j2-scope=\"s2\"><button>b</button></body></html>";
    String problem = BrowserParse.patchProblem(before, after, "s2", "<body data-j2-scope=\"s2\"><button>b</button></body>");
    assertTrue(problem != null && problem.contains("cannot morph"), String.valueOf(problem));
  }
}
