package fixtures;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import j2act.LiveComponent;
import j2act.View;

/** A chat's page with its lines kept by id: each(items, key, row) (ADR 0036). */
public final class KeyedRoomPage extends LiveComponent {
  public static int views;
  public static int rows;
  /** The room the page last showed, for a test to post to from outside the tab. */
  public static volatile Room room;

  @Override protected View setup() {
    Room room = useBrowserStore(Room.class);
    KeyedRoomPage.room = room;
    String name = "ada";
    return () -> {
      views++;
      return html(
      head(title("room")),
      body(
        div(each(room.lines(), Line::getId, line -> {
          rows++;
          return div(
            span(line.getAuthor() + ": " + line.getText()),
            name.equals(line.getAuthor()) ? button("delete " + line.getId()).onClick(e -> room.dropOldest()) : null
          );
        })).withId("lines")));
    };
  }
}
