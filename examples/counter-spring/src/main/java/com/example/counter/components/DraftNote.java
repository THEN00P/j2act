package com.example.counter.components;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import jakarta.inject.Inject;

import j2act.View;
import j2act.Client;
import j2act.ComponentTag;
import j2act.Mount;
import j2act.Signal;
import j2act.html.tags.DivTag;

/**
 * Retained State (ADR 0026): the draft outlives the in-memory tab for this page load, such as a
 * laptop lid closed past the grace window, a pause or a restart, while a reload still clears it.
 * So does the signer, kept in the Signature store that any component of the tab can inject.
 */
public final class DraftNote extends ComponentTag<DraftNote> {

  /** Pause and Resume buttons (DraftNote.client.js): pausing is a browser call, j2act.pause(). */
  interface PauseControls extends Client {
    Mount<DivTag> mount();
  }

  @Inject private Signature signature;

  public static DraftNote draftNote() {
    return new DraftNote();
  }

  @Override protected View setup() {
    var draft = createRetained("");
    var pauseControls = createClient(PauseControls.class);
    return () -> div(
      label(
        text("Draft "),
        input()
          .withId("draft")
          .withAutocomplete("off")
          .withValue(draft.get())
          .onChange(e -> draft.set(e.value()))
      ),
      p("Saved draft: " + (draft.get().isEmpty() ? "none" : draft.get())).withId("draft-echo"),
      label(
        text("Signed by "),
        input()
          .withId("signer")
          .withAutocomplete("off")
          .withValue(signature.signer())
          .onChange(e -> signature.sign(e.value()))
      ),
      p("Signer: " + (signature.signer().isEmpty() ? "none" : signature.signer())).withId("signer-echo"),
      div().withId("pause-controls").withClient(pauseControls.mount()),
      // The server can ask too: this tab, or every tab as before a deploy. Each then pauses as if Pause was clicked.
      button("Pause this tab from the server").withId("pause-tab").onClick(e -> useTab().requestPause()),
      button("Pause every tab from the server").withId("pause-all").onClick(e -> useApplication().requestPause())
    );
  }
}
