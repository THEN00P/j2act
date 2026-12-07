package j2act;

/** A component mounted at a route: its view returns html(head(...), body(...)). */
public abstract class LiveComponent<T extends LiveComponent<T>> extends ComponentTag<T> {
}
