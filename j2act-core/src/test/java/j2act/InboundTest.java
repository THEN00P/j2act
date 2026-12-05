package j2act;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Every message a page sends has its row in the engine's table (Inbound), and only the ones that run app code the page
 * was given are intents, which go through the tab's gate.
 */
class InboundTest {

  /** The types of protocol.ts's ClientMessage, in its order. */
  private static List<String> clientTypes() throws Exception {
    String ts = new String(Files.readAllBytes(Paths.get("src/main/ts/protocol.ts")), StandardCharsets.UTF_8);
    int from = ts.indexOf("export type ClientMessage =");
    int to = ts.indexOf(';', ts.lastIndexOf("type: \"", ts.indexOf("export type Send")));
    Set<String> types = new LinkedHashSet<>();
    Matcher m = Pattern.compile("type: \"([A-Za-z]+)\"").matcher(ts.substring(from, to));
    while (m.find()) {
      types.add(m.group(1));
    }
    return new ArrayList<>(types);
  }

  @Test
  void everyMessageAPageSendsHasItsRow() throws Exception {
    try (Harness h = new Harness(() -> null)) {
      Map<String, Inbound.Rule> rows = h.engine.inbound;
      assertEquals(clientTypes(), new ArrayList<>(rows.keySet()), "the table lists what protocol.ts sends, in its order");
      for (Map.Entry<String, Inbound.Rule> row : rows.entrySet()) {
        assertFalse(row.getValue().why.isEmpty(), row.getKey() + " says why");
        if (row.getValue().kind == Inbound.Kind.INTENT) {
          assertEquals(true, row.getValue().admitted, row.getKey() + ": an intent is counted against the limits");
        }
      }
    }
  }

  @Test
  void onlyClicksAndCallbacksRunAppCodeThePageWasGiven() {
    try (Harness h = new Harness(() -> null)) {
      List<String> intents = new ArrayList<>();
      h.engine.inbound.forEach((type, rule) -> {
        if (rule.kind == Inbound.Kind.INTENT) {
          intents.add(type);
        }
      });
      assertEquals(List.of("event", "callback"), intents);
    }
  }
}
