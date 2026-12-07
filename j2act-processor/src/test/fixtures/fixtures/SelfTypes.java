package fixtures;

import static j2act.html.TagCreator.*;

import j2act.ComponentTag;
import j2act.Prop;
import j2act.View;

/** A component passes its own class to ComponentTag, so withKey(...) can stand anywhere in a chain of its builders. */
public class SelfTypes extends ComponentTag<SelfTypes> {

  private final Prop<String> title = prop("");

  public SelfTypes withTitle(String value) {
    title.set(value);
    return this;
  }

  @Override protected View setup() {
    return () -> div(
      new SelfTypes().withKey(1).withTitle("first"),
      new Card().withKey(2).withLabel("second").withKey(3));
  }

  /** A base shared by several components passes its parameter on, and its builders return self(). */
  public abstract static class Labelled<T extends Labelled<T>> extends ComponentTag<T> {

    final Prop<String> label = prop("");

    public T withLabel(String value) {
      label.set(value);
      return self();
    }
  }

  public static final class Card extends Labelled<Card> {

    @Override protected View setup() {
      return () -> p(label.get());
    }
  }

  public static final class Raw extends ComponentTag { // expect: Raw extends a component class without a type argument

    @Override protected View setup() {
      return () -> p("raw");
    }
  }

  /** A member of a generic class passes itself, which javac and ECJ both take. */
  public static class Outer<P> {

    public class Inner extends ComponentTag<Inner> {

      @Override protected View setup() {
        return () -> p("inner");
      }
    }

    public class Rows<T> extends ComponentTag<Rows<T>> {

      @Override protected View setup() {
        return () -> p("rows");
      }
    }
  }

  /** A subclass of a component inherits its argument, which it is. */
  public static final class Special extends SelfTypes {
  }

  public static final class Row<T> extends ComponentTag<Row<String>> { // expect: Row passes fixtures.SelfTypes.Row<java.lang.String> as its own type

    @Override protected View setup() {
      return () -> p("row");
    }
  }

  public static class Open<T extends Open<T>> extends ComponentTag<T> { // expect: Open passes its type parameter on to ComponentTag but can be made

    @Override protected View setup() {
      return () -> p("open");
    }
  }

  public static final class Borrowed extends ComponentTag<SelfTypes> { // expect: Borrowed passes fixtures.SelfTypes as its own type

    @Override protected View setup() {
      return () -> p("borrowed");
    }
  }
}
