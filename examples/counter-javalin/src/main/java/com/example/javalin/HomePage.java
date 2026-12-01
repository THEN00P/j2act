package com.example.javalin;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import j2act.LiveComponent;
import j2act.View;

/** A counter over the socket, and a slow read inside loading(...) that streams down the open response. */
public class HomePage extends LiveComponent {

  @Override protected View setup() {
    var count = createSignal(0);
    var greeting = createMemo(() -> CompletableFuture.supplyAsync(() -> "Hello from a slow read",
      CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS)));
    return () -> html(
      head(
        title("j2act · Javalin")
      ),
      body(
        h1("j2act on Javalin"),
        button("Clicked " + count.get())
          .withId("counter")
          .onClick(e -> count.set(count.get() + 1)),
        loading(() -> p(greeting.get())
          .withId("greeting"))
          .withFallback(p("Loading…")
            .withId("greeting"))
      )
    );
  }
}
