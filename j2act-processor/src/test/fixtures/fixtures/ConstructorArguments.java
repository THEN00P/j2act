package fixtures;

import static j2act.html.TagCreator.*;

import j2act.ComponentTag;
import j2act.DomContent;
import j2act.Layout;
import j2act.LayoutView;
import j2act.LiveComponent;
import j2act.Prop;
import j2act.View;

/** A component's constructor arguments reach only its first instance (ADR 0031). */
public class ConstructorArguments {

  public static final class Shell extends ComponentTag<Shell> {
    private final DomContent child;
    private final Prop<String> title = prop("");
    private final int max;

    public Shell(DomContent child) { // expect: the constructor sets plain field child from its arguments
      this.child = child;
      this.max = 3;
    }

    @Override protected View setup() {
      return () -> div(span(title.get() + max), child);
    }
  }

  public static final class Bare extends ComponentTag<Bare> {
    private String label;

    public Bare(String l) { // expect: the constructor sets plain field label from its arguments
      label = l.trim();
    }

    @Override protected View setup() {
      return () -> span(label);
    }
  }

  public static final class WithProp extends ComponentTag<WithProp> {
    private final Prop<String> label = prop("");

    public WithProp(String l) {
      label.set(l);
    }

    @Override protected View setup() {
      return () -> span(label.get());
    }
  }

  public static final class PropFromArgument extends ComponentTag<PropFromArgument> {
    private final Prop<String> label;

    public PropFromArgument(String l) {
      this.label = prop(l);
    }

    @Override protected View setup() {
      return () -> span(label.get());
    }
  }

  /** The router makes pages and layouts, so their constructor arguments are theirs for good. */
  public static final class Page extends LiveComponent<Page> {
    private final String kind;

    public Page(String kind) {
      this.kind = kind;
    }

    @Override protected View setup() {
      return () -> html(body(span(kind)));
    }
  }

  public static final class Frame extends Layout<Frame> {
    private final String name;

    public Frame(String name) {
      this.name = name;
    }

    @Override protected LayoutView setup() {
      return child -> html(body(span(name), child));
    }
  }
}
