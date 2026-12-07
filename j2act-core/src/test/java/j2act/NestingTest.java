package j2act;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import j2act.internal.html.Nesting;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Node;

/**
 * ADR 0036: Nesting, the renderer's and the processor's table of where the HTML parser builds other than the markup
 * reads, against a parser, Validator.nu's. Random open elements, each where the table says the parser keeps it, and in
 * them a start tag or text between two comments, as a region's content stands between its markers: the table says the
 * parser repairs it exactly when the comments end up under two parents or what stood between them does not.
 */
class NestingTest {

  private static final List<String> ELEMENTS = Arrays.asList("div", "p", "span", "a", "button", "ul", "ol", "li", "dl",
    "dt", "dd", "table", "tbody", "thead", "tfoot", "tr", "td", "th", "caption", "colgroup", "select", "option",
    "optgroup", "form", "h1", "h2", "h3", "section", "ruby", "rt", "rp", "rb", "rtc", "pre", "label", "em", "b",
    "template", "my-el", "details", "summary", "fieldset", "legend", "nav", "header", "main", "blockquote", "figure",
    "figcaption", "address", "object", "menu", "center", "listing", "hgroup", "aside", "footer");
  // Not search: Validator.nu 1.4.16 is older than it, and the table closes a p for it as browsers now do. Not dialog,
  // which it counts among the special elements and the standard does not: the table goes by the standard, so an li
  // in a dialog in an li folds where it might not have to.
  private static final List<String> VOID = Arrays.asList("hr", "input", "img", "br", "col");
  /** What a whole page's view puts at its top and in its head, besides the elements above. */
  private static final List<String> DOCUMENT = Arrays.asList("html", "head", "body", "title", "style", "script",
    "noscript", "meta", "link", "base");
  private static final Set<String> VOIDS = new java.util.HashSet<>(Arrays.asList("hr", "input", "img", "br", "col",
    "meta", "link", "base"));

  @Test
  void theTableSaysWhereTheParserMovesWhatStandsBetweenTwoComments() {
    Random random = new Random(Long.getLong("nesting.seed", 1));
    int seeds = Integer.getInteger("nesting.seeds", 20000);
    List<String> wrong = new ArrayList<>();
    for (int i = 0; i < seeds && wrong.size() < 20; i++) {
      Nesting.Open open = Nesting.Open.push(null, "body");
      List<String> names = new ArrayList<>();
      int depth = 1 + random.nextInt(4);
      for (int d = 0; d < depth; d++) {
        String name = ELEMENTS.get(random.nextInt(ELEMENTS.size()));
        if (Nesting.repair(name, open) != null) {
          continue;
        }
        open = Nesting.Open.push(open, name);
        names.add(name);
      }
      int pick = random.nextInt(ELEMENTS.size() + VOID.size() + 3);
      String child = pick < ELEMENTS.size() ? ELEMENTS.get(pick)
        : pick < ELEMENTS.size() + VOID.size() ? VOID.get(pick - ELEMENTS.size()) : null;
      StringBuilder before = new StringBuilder("<!DOCTYPE html><html><head></head><body>");
      StringBuilder after = new StringBuilder();
      for (String name : names) {
        before.append('<').append(name).append('>');
        after.insert(0, "</" + name + ">");
      }
      after.append("</body></html>");
      String problem = check(before.toString(), after.toString(), names.isEmpty() ? "body" : names.get(names.size() - 1),
        open, child);
      if (problem != null) {
        wrong.add(problem);
      }
    }
    assertTrue(wrong.isEmpty(), String.join("\n", wrong));
  }

  /**
   * A whole page's view, html(head(...), body(...)), as the renderer serves it: its head taken out and the merged head
   * written first, then the html element's other children, before and after its body. And what stands in the head.
   */
  @Test
  void theTableSaysWhatTheParserDoesInAPagesHtmlAndInItsHead() {
    Nesting.Open page = Nesting.Open.document();
    Nesting.Open afterBody = page.next("body");
    Nesting.Open head = Nesting.Open.push(page, "head");
    List<String> children = new ArrayList<>(ELEMENTS);
    children.addAll(VOID);
    children.addAll(DOCUMENT);
    children.add(null);
    List<String> wrong = new ArrayList<>();
    for (String child : children) {
      List<String> problems = new ArrayList<>();
      if (!"head".equals(child)) {
        // A head is never where the view has it: the renderer takes it out.
        problems.add(check("<!DOCTYPE html><html><head></head>", "</html>", "html", page, child));
        problems.add(check("<!DOCTYPE html><html><head></head><body></body>", "</html>", "html", afterBody, child));
      }
      problems.add(check("<!DOCTYPE html><html><head>", "</head><body></body></html>", "head", head, child));
      for (String problem : problems) {
        if (problem != null) {
          wrong.add(problem);
        }
      }
    }
    assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    assertEquals(null, Nesting.repair("head", page));
    assertEquals(null, Nesting.repair("body", page));
    assertEquals(Nesting.Repair.DROPS, Nesting.repair("body", afterBody).repair);
    assertEquals("head", Nesting.repair("title", page).into);
    assertEquals("body", Nesting.repair("noscript", page).into);
    assertEquals("body", Nesting.repair("div", afterBody).into);
    assertTrue(page.next("div") == page && afterBody.next("body") == afterBody);
  }

  /** An html nested in a view is not a page's: the parser drops it, and with it a head or body inside it. */
  @Test
  void anHtmlNestedInAViewIsDropped() {
    Nesting.Open body = Nesting.Open.push(null, "body");
    for (Nesting.Open html : Arrays.asList(Nesting.Open.push(body, "html"), Nesting.Open.push(null, "html"))) {
      assertEquals(Nesting.Repair.DROPS, Nesting.repair("head", html).repair);
      assertEquals(Nesting.Repair.DROPS, Nesting.repair("body", html).repair);
      assertEquals(null, Nesting.repair("div", html));
    }
    assertEquals(Nesting.Repair.DROPS, Nesting.repair("html", body).repair);
  }

  @Test
  void aRegionInTheHeadEndsItWithWhatTheHeadDoesNotTake() {
    Nesting.Open head = Nesting.Open.push(Nesting.Open.push(null, "html"), "head");
    assertEquals(null, Nesting.repair("title", head));
    assertEquals(Nesting.Repair.CLOSES, Nesting.repair("div", head).repair);
    assertEquals(Nesting.Repair.CLOSES, Nesting.repair(null, head).repair);
  }

  /** What is wrong with the table for `child` in these open elements, or null. */
  private static String check(String before, String after, String innermost, Nesting.Open open, String child) {
    StringBuilder html = new StringBuilder(before);
    html.append("<!--a-->");
    if (child == null) {
      html.append("text");
    } else if (VOIDS.contains(child)) {
      html.append('<').append(child).append(" data-t>");
    } else if (child.equals("head")) {
      // Text in a head would end it: a head holds what belongs there.
      html.append("<head data-t><meta></head>");
    } else {
      html.append('<').append(child).append(" data-t>x</").append(child).append('>');
    }
    html.append("<!--b-->").append(after);
    Document doc = BrowserParse.parse(html.toString());
    Node a = comment(doc, "a");
    Node b = comment(doc, "b");
    Nesting.Fix fix = Nesting.repair(child, open);
    // A dropped tag keeps what is around it together only where text would stay: at a page's top even a dropped col
    // starts a body, and what it held goes where its text would.
    boolean predicted = fix == null || fix.repair == Nesting.Repair.EMPTIES
      || fix.repair == Nesting.Repair.DROPS && Nesting.repair(null, open) == null;
    // A repair can move what came before too, as the adoption agency does for an a in an a.
    if (predicted && (a == null || b == null || !innermost.equals(a.getParentNode().getLocalName()))) {
      return "the parser did not keep the open elements " + open + ": " + BrowserParse.canonical(doc);
    }
    // Kept: the comments under one parent, and what stood between them still there, text where a tag was dropped.
    boolean kept = a != null && b != null && a.getParentNode() == b.getParentNode();
    if (kept) {
      boolean found = false;
      for (Node n = a.getNextSibling(); n != null && n != b; n = n.getNextSibling()) {
        found |= child == null || fix != null && fix.repair == Nesting.Repair.DROPS ? n.getNodeType() == Node.TEXT_NODE
          : child.equals(n.getLocalName());
      }
      kept = found || fix != null && fix.repair == Nesting.Repair.DROPS && VOIDS.contains(child);
    }
    if (kept != predicted) {
      return (child == null ? "text" : "<" + child + ">") + " in " + open + ": the table says " + fix + ", the parser "
        + (kept ? "keeps it between" : "moves it from between") + " the comments: " + BrowserParse.canonical(doc);
    }
    // Where it went: into the element the table names, or nowhere for a tag it drops (a body's or html's attributes
    // go onto the one there).
    Node placed = child == null ? text(doc) : marked(doc);
    if (fix != null && (fix.repair == Nesting.Repair.WRAPS || fix.repair == Nesting.Repair.MOVES)
      && (placed == null || !fix.into.equals(placed.getParentNode().getLocalName()))) {
      return (child == null ? "text" : "<" + child + ">") + " in " + open + ": the table says " + fix + " into <"
        + fix.into + ">, the parser puts it " + (placed == null ? "nowhere" : "into <"
        + placed.getParentNode().getLocalName() + ">") + ": " + BrowserParse.canonical(doc);
    }
    if (fix != null && fix.repair == Nesting.Repair.DROPS && child != null && !child.equals("body")
      && !child.equals("html") && placed != null && child.equals(placed.getLocalName())) {
      return "<" + child + "> in " + open + ": the table says " + fix + ", the parser keeps the element: "
        + BrowserParse.canonical(doc);
    }
    return null;
  }

  /** The element the check put in, by its data-t attribute. */
  private static Node marked(Node node) {
    for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child.getNodeType() == Node.ELEMENT_NODE && ((org.w3c.dom.Element) child).hasAttribute("data-t")) {
        return child;
      }
      Node found = marked(child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  /** The text the check put in. */
  private static Node text(Node node) {
    for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child.getNodeType() == Node.TEXT_NODE && child.getNodeValue().contains("text")) {
        return child;
      }
      Node found = text(child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static Node comment(Node node, String data) {
    for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child.getNodeType() == Node.COMMENT_NODE && child.getNodeValue().equals(data)) {
        return child;
      }
      Node found = comment(child, data);
      if (found != null) {
        return found;
      }
    }
    return null;
  }
}
