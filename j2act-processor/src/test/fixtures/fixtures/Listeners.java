package fixtures;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import j2act.LiveComponent;
import j2act.Memo;
import j2act.Store;
import j2act.TabScoped;
import j2act.View;
import java.util.function.Consumer;

/** createFrom's overloads infer with no casts on javac and ECJ; an effect that tracks nothing says so. */
public class Listeners extends LiveComponent<Listeners> {

  /** A listener-shaped source, as apps have them. */
  static final class Saves {
    int saved() {
      return 0;
    }

    Runnable onSaved(Consumer<Integer> listener) {
      return () -> { };
    }
  }

  private final Saves store = new Saves();

  /** A store has no moment it is on screen, so its warning leaves onSettled out. */
  @TabScoped
  public static class Kept extends Store {
    public Kept() {
      createEffect(() -> 1, once -> null); // expect: a listener's latest value with createFrom(source::listen, initial), which subscribes then and stops with its owner (ADR 0031)
    }
  }

  @Override protected View setup() {
    var saved = createFrom(store::onSaved, store.saved());
    var unprimed = createFrom(store::onSaved);
    var lambda = createFrom((Consumer<Integer> next) -> store.onSaved(next), 0);
    Memo<String> feed = createFrom((next, error, complete) -> () -> { }, "");
    Memo<String> bare = createFrom((next, error, complete) -> {
      next.accept("x");
      return null;
    });
    var count = createSignal(0);

    createEffect(() -> 0, x -> store.onSaved(count::set)); // expect: createEffect's first lambda reads nothing reactive
    createEffect(() -> { // expect: createEffect's first lambda reads nothing reactive
      return "once";
    }, x -> null);
    createEffect(() -> null, (x, previous) -> null); // expect: createEffect's first lambda reads nothing reactive
    createEffect(count::get, x -> null);
    createEffect(() -> count.get(), x -> null);
    createEffect(() -> saved.get() + 1, x -> null);
    onSettled(() -> store.onSaved(count::set));

    return () -> div(
      span(String.valueOf(saved.get())),
      span(String.valueOf(unprimed.get())),
      span(String.valueOf(lambda.get())),
      span(feed.get()),
      span(bare.get()));
  }
}
