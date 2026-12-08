package com.example.jakarta.pages;

import static j2act.Reactive.*;
import static com.example.jakarta.components.Attachment.attachment;
import static com.example.jakarta.components.BrowserApis.browserApis;
import static com.example.jakarta.components.ClockFeed.clockFeed;
import static com.example.jakarta.components.NoteEditor.noteEditor;
import static com.example.jakarta.components.SalesChart.salesChart;
import static com.example.jakarta.components.Countdown.countdown;
import static com.example.jakarta.components.Counter.counter;
import static com.example.jakarta.components.DraftNote.draftNote;
import static com.example.jakarta.components.PlayerBar.playerBar;
import static com.example.jakarta.components.GreetingForm.greetingForm;
import static com.example.jakarta.components.PeopleCount.peopleCount;
import static com.example.jakarta.components.SearchBox.searchBox;
import static j2act.html.TagCreator.*;

import j2act.View;
import j2act.LiveComponent;
import j2act.html.tags.HtmlTag;

/** The slice on WildFly: every section exercises one container integration. */
public class HomePage extends LiveComponent<HomePage> {

  @Override protected View setup() {
    return () -> html(
      head(
        // Classic scripts run in document order, before the client modules mount.
        script()
          .withSrc("/counter-jakarta/js/marks.js"),
        script()
          .withSrc("/counter-jakarta/js/countdown-face.js"),
        script()
          .withSrc("/counter-jakarta/_static/chart.js/4.5.1/dist/chart.umd.js"),
        script()
          .withSrc("/counter-jakarta/_static/quill/2.0.3/dist/quill.js"),
        link()
          .withRel("stylesheet")
          .withHref("/counter-jakarta/_static/quill/2.0.3/dist/quill.snow.css"),
        title("j2act · WildFly")
      ),
      body(
        h1("j2act on WildFly"),
        section(
          h2("Counters"),
          counter().withLabel("A"),
          counter().withLabel("B")
        ),
        section(
          h2("JPA through an injected repository"),
          searchBox()
        ),
        section(
          h2("@PersistenceContext in a component"),
          peopleCount(),
          attachment()
        ),
        section(
          h2("Push from a ManagedScheduledExecutorService"),
          clockFeed()
        ),
        section(
          h2("Client module"),
          countdown()
        ),
        section(
          h2("window(): browser APIs from Java"),
          browserApis()
        ),
        section(
          h2("Spikes: Chart.js with a server legend, Quill with live server errors"),
          salesChart(),
          noteEditor()
        ),
        section(
          h2("Form"),
          greetingForm()
        ),
        section(
          h2("Retained State: a draft that outlives the in-memory tab"),
          draftNote()
        ),
        section(
          h2("Browser state: shared live by every tab of this browser"),
          playerBar()
        )
      )
    );
  }
}
