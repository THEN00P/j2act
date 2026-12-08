package j2act.javalin;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import j2act.BrowserScoped;
import j2act.Client;
import j2act.LiveComponent;
import j2act.Mount;
import j2act.Signal;
import j2act.Store;
import j2act.View;
import j2act.html.tags.DivTag;

/** What a page asks of the mount besides its socket: a download, an upload, the browser cookie, a client module. */
public final class Transfers extends LiveComponent<Transfers> {

  /** The browser half is Transfers.client.js, served under /_j2act/m/ (ADR 0022). */
  interface Box extends Client {
    Mount<DivTag> mount();
  }

  /** Browser state, whose first use over the socket offers the page its cookie (ADR 0030). */
  @BrowserScoped
  public static class Player extends Store {
    private final Signal<String> track = createSignal("");

    public String track() {
      return track.get();
    }

    public void play(String name) {
      track.set(name);
    }
  }

  @Override protected View setup() {
    var export = createDownload((Void none, OutputStream out) -> out.write("exported".getBytes(StandardCharsets.UTF_8)))
      .withFileName("export.txt")
      .withContentType("text/plain;charset=UTF-8");
    var file = createUpload();
    var box = createClient(Box.class);
    return () -> html(
      head(
        title("Transfers")
      ),
      body(
        button("Export")
          .withId("export")
          .onClick(e -> export.mutate(null)),
        input()
          .withId("attach")
          .withType("file")
          .onChange(e -> file.mutate(e.file())),
        p(file.isSuccess() ? "stored " + file.data().size() + " bytes" : "no file")
          .withId("status"),
        button("Play")
          .withId("play")
          .onClick(e -> useBrowserStore(Player.class).play("intro")),
        div()
          .withId("box")
          .withClient(box.mount())
      )
    );
  }
}
