package j2act;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;

/** Two heads in one html are merged as if they were one head, at the top and in a layout's frame. */
class TwoHeadsTest {

  static final class TwoHeads extends LiveComponent<TwoHeads> {
    @Override protected View setup() {
      return () -> T.tag("html", T.tag("head", T.tag("title", "first")),
        T.tag("head", new CustomEmptyTag("meta").attr("name", "second").attr("content", "x")),
        T.tag("body", T.span("page")));
    }
  }

  static final class Outer extends Layout<Outer> {
    @Override protected LayoutView setup() {
      return child -> T.tag("html", T.tag("head", T.tag("title", "outer")), T.tag("body", child));
    }
  }

  @Test
  void bothHeadsReachThePage() {
    try (Harness h = new Harness(TwoHeads::new)) {
      String html = h.load();
      String head = html.substring(html.indexOf("<head>"), html.indexOf("</head>"));
      assertTrue(head.contains("<title>first</title>"), html);
      assertTrue(head.contains("name=\"second\""), html);
    }
  }

  @Test
  void bothHeadsOfAFrameUnderALayoutReachThePage() {
    PageResolver resolver = new PageResolver() {
      @Override public PageMatch resolve(String path) {
        return PageMatch.of(Arrays.asList(new PageMatch.Frame("layout", Outer::new),
          new PageMatch.Frame("page", TwoHeads::new)), Collections.emptyMap(), Collections.emptyList());
      }

      @Override public PageMatch fallback() {
        return resolve("/");
      }
    };
    try (Harness h = new Harness(resolver, b -> { })) {
      String html = h.load();
      String head = html.substring(html.indexOf("<head>"), html.indexOf("</head>"));
      assertTrue(head.contains("<title>first</title>") && !head.contains("outer"), html);
      assertTrue(head.contains("name=\"second\""), html);
    }
  }
}
