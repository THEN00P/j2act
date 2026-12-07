package fixtures;

import static j2act.html.TagCreator.*;

import j2act.ComponentTag;
import j2act.View;

/**
 * A whole page's view, as the renderer serves it: its head taken out and written first, then the rest of what stands
 * in html(...). A head and one body stay; anything else goes into the head or a body.
 */
public class Documents extends ComponentTag {

  @Override protected View setup() {
    return () -> html(
      head(
        title("Users"),
        meta().withCharset("utf-8"),
        div("late")), // expect: div in head(...): the browser's parser ends the head before it
      body(
        div("content"),
        div(
          html( // expect: html in div(...): the browser's parser drops its tag
            head( // expect: head in div(...): the browser's parser drops its tag
              meta())))));
  }

  public static class Bare extends ComponentTag {

    @Override protected View setup() {
      return () -> html(
        title("Users"), // expect: title in html(...): the browser's parser puts it into the head j2act writes before it
        noscript("Turn on JavaScript"), // expect: noscript in html(...): the browser's parser puts it into a body of its own
        tr( // expect: tr in html(...): the browser's parser drops its tag
          td("cell")), // expect: td in body(...): the browser's parser drops its tag
        body(
          p("one")),
        body( // expect: body in html(...): the browser's parser drops its tag
          p("two")),
        div("after")); // expect: div in html(...): the browser's parser puts it into the body before it
    }
  }
}
