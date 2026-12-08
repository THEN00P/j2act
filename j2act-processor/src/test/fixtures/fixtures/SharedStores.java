package fixtures;

import static j2act.Reactive.*;

import j2act.Reactive;
import j2act.SharedScoped;
import j2act.Signal;
import j2act.Store;
import j2act.Stored;
import j2act.TabScoped;

/** ADR 0037: a shared store's code runs once for every reader, so it cannot read what differs between them. */
public class SharedStores {

  @TabScoped
  public static class Sidebar extends Store {
    final Signal<Boolean> open = createSignal(false);
  }

  @SharedScoped
  public static class Room extends Store {
    final Signal<String> topic = createSignal("");
    final Signal<String> who = createSignal("");

    public Room() {
      createEffect(() -> topic.get(), value -> {
        who.set(auth().name()); // expect: auth() differs between the readers of a @SharedScoped store
        String id = Reactive.pathParam("id"); // expect: pathParam() differs between the readers
        useTabStore(Sidebar.class); // expect: useTabStore() differs between the readers
        useSharedStore(Lobby.class);
        return null;
      });
    }
  }

  /** Inherited: a subclass of a shared store is one too. */
  public static class Annex extends Room {
    public Annex() {
      createEffect(createSignal(1)::get, value -> {
        useTab(); // expect: useTab() differs between the readers
        liveWhileHidden(); // expect: liveWhileHidden() differs between the readers
        return null;
      });
    }
  }

  @SharedScoped
  public static class Lobby extends Store {
    final Signal<Integer> count = createSignal(0);
  }

  /** A row a shared store holds, as JSON can carry it. */
  public static class Line {
    private String text;
    private java.util.List<String> tags;

    public Line() {
    }
  }

  /** One JSON cannot make: no constructor without arguments. */
  public static class Fixed {
    private final String text;

    public Fixed(String text) {
      this.text = text;
    }
  }

  /** One that holds what JSON cannot carry, a field down. */
  public static class Worker {
    private Thread thread;

    public Worker() {
    }
  }

  /** What a shared store holds has to cross between servers as JSON (ADR 0037). */
  @SharedScoped
  public static class Values extends Store {
    final Signal<String> fine = createSignal("");
    final Stored<java.util.List<Line>> lines = createStore(new java.util.ArrayList<>());
    final Stored<java.util.Map<String, Line>> byId = createStore(new java.util.HashMap<>());
    final Signal<Object> anything = createSignal(null); // expect: anything of a @SharedScoped store holds an Object
    final Signal<Runnable> later = createSignal(null); // expect: later of a @SharedScoped store holds a function
    final Stored<java.util.List<Fixed>> fixed = createStore(new java.util.ArrayList<>()); // expect: fixed of a @SharedScoped store holds Fixed, which has no constructor without arguments
    final Signal<Worker> worker = createSignal(null); // expect: worker of a @SharedScoped store holds a Thread in Worker.thread
  }

  /** A tab store holds what it likes: it never leaves its tab. */
  @TabScoped
  public static class Local extends Store {
    final Signal<Object> anything = createSignal(null);
  }

  /** A tab store may read all of it. */
  @TabScoped
  public static class Mine extends Store {
    public Mine() {
      createEffect(createSignal(1)::get, value -> {
        auth();
        pathParam("id");
        return null;
      });
    }
  }
}
