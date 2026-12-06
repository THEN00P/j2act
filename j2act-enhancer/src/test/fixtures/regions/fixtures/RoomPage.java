package fixtures;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;
import static j2act.html.TagHelpers.each;

import j2act.LiveComponent;
import j2act.View;

/** A chat's page: a row per line, with a delete button on the reader's own lines. */
public final class RoomPage extends LiveComponent {
  public static int views;
  /** The room the page last showed, for a test to post to from outside the tab. */
  public static volatile Room room;
  public static int rows;

  @Override protected View setup() {
    Room room = useBrowserStore(Room.class);
    RoomPage.room = room;
    String name = "ada";
    return () -> {
      views++;
      // Read in the view itself, so the whole view runs again for each line, and makes its regions anew each time.
      int count = room.lines().size();
      return html(
      head(title("room")),
      body(
        p(count + " lines"),
        div(each(room.lines(), line -> {
          rows++;
          return div(
            span(line.getAuthor() + ": " + line.getText()),
            name.equals(line.getAuthor()) ? button("delete " + line.getId()).onClick(e -> room.dropOldest()) : null
          ).withKey(line.getId());
        })).withId("lines")));
    };
  }
}
