package j2act;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the server does with each message a page sends, one row per type (ADR 0013, 0037). The engine routes a message
 * by its row and nothing else, so a new type gets its row or is ignored, and InboundTest holds the rows equal to the
 * types runtime.js sends (protocol.ts).
 */
final class Inbound {

  /** What a message is to the server. */
  enum Kind {
    /**
     * Runs app code the page was given: a handler it rendered, or a callback its client module holds. It goes through
     * the tab's gate (Tab.intent): caught up, identity, then whether the handler may run (Handlers.eligible).
     */
    INTENT,
    /** Resumes code a handler already started, as a client call's answer: decided when that handler ran. */
    RESUME,
    /** A soft navigation or a preload: the route's guards decide, as for a full load. */
    NAVIGATION,
    /** The page's own state: what it shows, whether it is seen, what it lost. Runs no app code of its own. */
    PAGE,
    /** The socket and the tab's life: hello, acknowledgements, pausing and closing. */
    CONNECTION
  }

  /** How the engine handles one type of message. */
  @FunctionalInterface
  interface Handle {
    /** tab is null only for a message that comes before the socket has one: hello. */
    void handle(Tab tab, Connection connection, Map<String, String> message);
  }

  static final class Rule {
    final Kind kind;
    /** Counted against the tab's rate limit and the events it may have waiting; refused when over them. */
    final boolean admitted;
    /** Why this kind, for a reader of the table. */
    final String why;
    final Handle handle;

    Rule(Kind kind, boolean admitted, String why, Handle handle) {
      this.kind = kind;
      this.admitted = admitted;
      this.why = why;
      this.handle = handle;
    }
  }

  /** Builds the table, in the order protocol.ts lists the types. */
  static final class Table {
    private final Map<String, Rule> rules = new LinkedHashMap<>();

    Table row(String type, Kind kind, boolean admitted, String why, Handle handle) {
      if (rules.put(type, new Rule(kind, admitted, why, handle)) != null) {
        throw new IllegalStateException("two rows for " + type);
      }
      return this;
    }

    Map<String, Rule> build() {
      return Collections.unmodifiableMap(rules);
    }
  }

  private Inbound() {
  }
}
