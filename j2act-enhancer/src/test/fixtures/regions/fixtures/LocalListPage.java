package fixtures;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import j2act.LiveComponent;
import j2act.View;
import java.util.ArrayList;
import java.util.List;

/** A list kept by id over a store of the page's own, edited by a click, as the demo's stores page has one. */
public final class LocalListPage extends LiveComponent<LocalListPage> {
  public static int rows;

  @Override protected View setup() {
    var lines = createStore(new ArrayList<>(List.of(new Line(1, "ada", "m1"), new Line(2, "ada", "m2"),
      new Line(3, "ada", "m3"))));
    return () -> html(
      head(title("local")),
      body(
        div(each(lines.get(), Line::getId, line -> {
          rows++;
          return div(span(line.getText()), input().withClass("note"));
        })).withId("lines"),
        button("edit").onClick(e -> lines.update(d -> d.get(1).setText(d.get(1).getText() + "!")))));
  }
}
