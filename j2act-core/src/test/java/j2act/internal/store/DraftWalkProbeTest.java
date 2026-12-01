package j2act.internal.store;

import static org.junit.jupiter.api.Assertions.assertSame;

import j2act.internal.signals.Runtime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DraftWalkProbeTest {
  public static class Line implements Tracked {
    private long id;
    private String text;
    private Object j2act$record;
    Line() {}
    Line(long id, String text) { this.id = id; this.text = text; }
    @Override public Object j2act$record() { return j2act$record; }
    @Override public void j2act$record(Object record) { j2act$record = record; }
    public long getId() { return (Long) StoreReads.value(this, id, "id", long.class); }
    public String getText() { return (String) StoreReads.value(this, text, "text", String.class); }
    public void setText(String text) { this.text = text; }
  }

  @Test
  void aWalkThatReadsLeavesElementsAsTheyWere() {
    java.util.ArrayDeque<Runnable> micro = new java.util.ArrayDeque<>();
    Runtime rt = new Runtime(Runnable::run, micro::add);
    JavaShape shape = new JavaShape(rt);
    List<Line> lines = new ArrayList<>(List.of(new Line(1, "a"), new Line(2, "b"), new Line(3, "c")));
    Object store = shape.create(lines);
    Object before = shape.snapshot(store);
    shape.<List<Line>>update(store, d -> {
      for (Line line : d) {
        if (line.getId() == 2) line.setText("edited");
      }
    });
    rt.flush();
    Object after = shape.snapshot(store);
    assertSame(((List<?>) before).get(0), ((List<?>) after).get(0), "line 1 was only read");
    assertSame(((List<?>) before).get(2), ((List<?>) after).get(2), "line 3 was only read");
  }
}
