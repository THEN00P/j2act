package fixtures;

import static j2act.html.TagCreator.*;

import j2act.ComponentTag;
import j2act.View;

/** A whole page's view: a head and a body stay where they stand in html(...), anything else gets one made for it. */
public class Documents extends ComponentTag {

  @Override protected View setup() {
    return () -> html(
      head(
        title("Users"),
        meta().withCharset("utf-8"),
        div("late")), // expect: div in head(...): the browser's parser ends the head before it
      body(
        div("content")));
  }

  public static class Bare extends ComponentTag {

    @Override protected View setup() {
      return () -> html(
        title("Users"), // expect: title in html(...): the browser's parser puts it into a head of its own
        div("content")); // expect: div in html(...): the browser's parser puts it into a body of its own
    }
  }
}
