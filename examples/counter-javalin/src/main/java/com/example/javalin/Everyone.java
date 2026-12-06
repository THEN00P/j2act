package com.example.javalin;

import static j2act.Reactive.*;

import j2act.SharedScoped;
import j2act.Signal;
import j2act.Store;

/** One count for every visitor of the app: useSharedStore(Everyone.class) (ADR 0037). */
@SharedScoped
public class Everyone extends Store {
  private final Signal<Integer> clicks = createSignal(0);

  public int clicks() {
    return clicks.get();
  }

  public void click() {
    clicks.update(n -> n + 1);
  }
}
