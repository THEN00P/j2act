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
}
