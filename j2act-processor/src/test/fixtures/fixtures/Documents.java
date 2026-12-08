package fixtures;

import static j2act.html.TagCreator.*;

import j2act.ComponentTag;
import j2act.View;

/**
 * A page's view, html(head(...), body(...)): the renderer places what html(...) holds itself, its head into the head
 * it writes and the rest after it, so each of those is looked at as a root of its own.
 */
public class Documents extends ComponentTag<Documents> {

  @Override protected View setup() {
    return () -> html(
      head(
        title("Users"),
        meta().withCharset("utf-8"),
        html( // expect: html in head(...): the browser's parser drops its tag
          meta()),
        div("late")), // expect: div in head(...): the browser's parser ends the head before it
      body(
        div("content"),
        div(
          html( // expect: html in div(...): the browser's parser drops its tag
            head( // expect: head in div(...): the browser's parser drops its tag
              meta())))));
  }

  /** What stands directly in a page's html is rendered where it stands, and nothing there is cut. */
  public static class Bare extends ComponentTag<Bare> {

    @Override protected View setup() {
      return () -> html(
        title("Users"),
        noscript("Turn on JavaScript"),
        body(
          p("one")),
        body(
          p("two")),
        div("after"),
        each(java.util.List.of("a"), x -> // expect: each(...) in html(...): the browser's parser puts its rows into a body
          div(x)));
    }
  }

  /** The same through with(...), whose arguments the enhancer cuts: what is below each is still looked at. */
  public static class Built extends ComponentTag<Built> {

    @Override protected View setup() {
      return () -> html()
        .with(
          head(
            title("Users")))
        .with(
          body(
            p(
              div("block")))); // expect: div in p(...): the browser's parser ends the p before it
    }
  }
}
