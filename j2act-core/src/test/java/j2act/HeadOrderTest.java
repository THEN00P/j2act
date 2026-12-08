package j2act;

import static j2act.Reactive.createSignal;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The head's children in a new order reach the page in that order: which stylesheet comes last decides. */
class HeadOrderTest {

  static final class Swapping extends LiveComponent<Swapping> {
    @Override protected View setup() {
      var swapped = createSignal(false);
      return () -> {
        CustomEmptyTag a = new CustomEmptyTag("link").attr("rel", "stylesheet").attr("href", "a.css");
        CustomEmptyTag b = new CustomEmptyTag("link").attr("rel", "stylesheet").attr("href", "b.css");
        return T.tag("html", T.tag("head", T.tag("title", "t"), swapped.get() ? b : a, swapped.get() ? a : b),
          T.tag("body", T.button("swap").onClick(e -> swapped.set(true))));
      };
    }
  }

  @Test
  void headChildrenInANewOrderReachThePage() {
    try (Harness h = new Harness(Swapping::new)) {
      String html = h.load();
      assertTrue(html.indexOf("a.css") < html.indexOf("b.css"), html);
      h.connect();
      int from = h.conn.size();
      h.click(Harness.clickOn(html, "swap"));
      Map<String, String> head = h.conn.await(from, m -> "head".equals(m.get("type")));
      String sent = head.get("html");
      assertTrue(sent.indexOf("b.css") < sent.indexOf("a.css"), sent);
    }
  }
}
