package com.example.vite.pages;

import static j2act.Reactive.*;
import static com.example.vite.components.SalesChart.salesChart;
import static j2act.Vite.vite;
import static j2act.html.TagCreator.*;

import j2act.View;
import j2act.LiveComponent;
import j2act.Signal;
import j2act.html.tags.HtmlTag;

/** Tailwind from Java class names, a TS client module, and a counter whose state must survive a re-import. */
public class HomePage extends LiveComponent<HomePage> {

  @Override protected View setup() {
    var count = createSignal(0);
    return () -> html(
      head(
        title("j2act · Vite, Gradle on Spring Boot"),
        vite("src/main/frontend/app.css")
      ),
      body(
        h1("Vite, Tailwind and TypeScript on Spring Boot")
          .withId("title")
          .withClass("text-3xl font-bold text-sky-700"),
        div(
          span("count " + count.get()).withId("count"),
          button("+1")
            .withId("inc")
            .withClass("ml-2 rounded bg-sky-600 px-3 py-1 text-white")
            .onClick(e -> count.set(count.get() + 1))
        ).withClass("my-4"),
        salesChart()
      ).withClass("p-6")
    );
  }
}
