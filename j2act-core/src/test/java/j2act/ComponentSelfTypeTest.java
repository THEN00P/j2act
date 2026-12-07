package j2act;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * A component passes its own class to ComponentTag (#31). The processor checks the classes it sees; one declared inside
 * a method fails when it is made, before a chain after withKey(...) could cast it to another class. Their views never
 * render here.
 */
class ComponentSelfTypeTest {

  @Test
  void aComponentPassingAClassItIsNotFailsWhenMade() {
    class Right extends ComponentTag<Right> {
      @Override protected View setup() {
        return () -> null;
      }
    }
    class Wrong extends ComponentTag<Right> {
      @Override protected View setup() {
        return () -> null;
      }
    }
    IllegalStateException e = assertThrows(IllegalStateException.class, Wrong::new);
    assertTrue(e.getMessage().contains("passes") && e.getMessage().contains("Right"), e.getMessage());
    assertDoesNotThrow(() -> new Right().withKey(1));
  }

  @Test
  void aLocalGenericComponentPassingItsParameterOnOrAnotherArgumentFailsWhenMade() {
    class Open<T extends Open<T>> extends ComponentTag<T> {
      @Override protected View setup() {
        return () -> null;
      }
    }
    class Row<T> extends ComponentTag<Row<String>> {
      @Override protected View setup() {
        return () -> null;
      }
    }
    assertThrows(IllegalStateException.class, Open::new);
    assertThrows(IllegalStateException.class, Row::new);
  }

  @Test
  void subclassesGenericComponentsAndRawOnesAreFine() {
    class Base extends ComponentTag<Base> {
      @Override protected View setup() {
        return () -> null;
      }
    }
    class Special extends Base {
    }
    class Row<T> extends ComponentTag<Row<T>> {
      @Override protected View setup() {
        return () -> null;
      }
    }
    abstract class Labelled<T extends Labelled<T>> extends ComponentTag<T> {
    }
    class Card extends Labelled<Card> {
      @Override protected View setup() {
        return () -> null;
      }
    }
    abstract class Based<B extends Based<B>> extends ComponentTag<B> {
    }
    class Line<X> extends Based<Line<X>> {
      @Override protected View setup() {
        return () -> null;
      }
    }
    class Words extends Line<String> {
    }
    assertDoesNotThrow(() -> new Special().withKey(1));
    assertDoesNotThrow(() -> new Line<Integer>().withKey(1));
    assertDoesNotThrow(() -> new Words().withKey(1));
    assertDoesNotThrow(() -> new Row<String>().withKey(1));
    assertDoesNotThrow(() -> new Card().withKey(1));
    assertDoesNotThrow(() -> new LiveComponent() {
      @Override protected View setup() {
        return () -> null;
      }
    });
  }
}
