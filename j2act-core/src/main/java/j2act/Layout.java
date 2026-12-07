package j2act;

/**
 * A component in a layout() route position. Its view renders the matched child, received as a
 * plain child node (ADR 0005). Shared layouts stay mounted, with their State, across soft
 * navigations between routes below them (ADR 0011).
 */
public abstract class Layout<T extends Layout<T>> extends ComponentTag<T> {

  DomContent content;

  @Override
  protected abstract LayoutView setup();
}
