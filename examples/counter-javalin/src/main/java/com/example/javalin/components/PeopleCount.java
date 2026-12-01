package com.example.javalin.components;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import jakarta.inject.Inject;

import com.example.javalin.model.People;
import j2act.View;
import j2act.ComponentTag;

/**
 * The repository injected by Guice through the members injector (ADR 0004). The count is awaited for the first
 * paint; the export streams from JDBC on the request thread that serves the download (ADR 0012).
 */
public final class PeopleCount extends ComponentTag {

  @Inject private People people;

  public static PeopleCount peopleCount() {
    return new PeopleCount();
  }

  @Override protected View setup() {
    var count = createMemo(() -> async(() -> people.count()));
    var export = createDownload((Void none, OutputStream out) -> {
    out.write("name\n".getBytes(StandardCharsets.UTF_8));
    for (String name : people.all()) {
      out.write((name + "\n").getBytes(StandardCharsets.UTF_8));
    }
  })
    .withFileName("people.csv")
    .withContentType("text/csv;charset=UTF-8");
    return () -> div(
      loading(() -> p("people in H2: " + count.get()))
        .withFallback(p("counting…")),
      button("Export CSV").withId("people-export").onClick(e -> export.mutate(null)),
      small("export: " + export.status()).withId("export-status")
    );
  }
}
