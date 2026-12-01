package com.example.javalin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import io.javalin.Javalin;

/** The demo end to end: the page streams its slow read, the app's endpoint answers beside it, a click patches. */
class CounterJavalinAppTest {

  private static Javalin app;
  private static String base;
  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeAll
  static void start() {
    app = App.start(0);
    base = "http://localhost:" + app.port() + "/counter-javalin";
  }

  @AfterAll
  static void stop() {
    app.stop();
  }

  @Test
  void thePageStreamsItsSlowReadAndTheAppsEndpointAnswersBesideIt() throws Exception {
    HttpResponse<String> page = get("/");
    assertEquals(200, page.statusCode());
    assertTrue(page.body().contains("Loading…") && page.body().contains("Hello from a slow read"), page.body());
    assertEquals("hello from Javalin", get("/api/hello").body());
  }

  @Test
  void aClickPatchesOverTheSocket() throws Exception {
    String html = get("/").body();
    List<String> messages = new CopyOnWriteArrayList<>();
    WebSocket socket = http.newWebSocketBuilder()
      .buildAsync(URI.create(base.replace("http:", "ws:") + "/_j2act/ws"), new WebSocket.Listener() {
        private final StringBuilder partial = new StringBuilder();

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
          partial.append(data);
          if (last) {
            messages.add(partial.toString());
            partial.setLength(0);
          }
          ws.request(1);
          return null;
        }
      }).get(5, TimeUnit.SECONDS);
    socket.sendText("{\"type\":\"hello\",\"tab\":\"" + find(html, "name=\"j2-tab\" content=\"([^\"]+)\"")
      + "\",\"token\":\"" + find(html, "name=\"j2-token\" content=\"([^\"]+)\"") + "\"}", true).get(5, TimeUnit.SECONDS);
    await(messages, "\"type\":\"ready\"");
    String handler = find(html, "id=\"counter\" data-j2-click=\"([^\"]+)\"");
    socket.sendText("{\"type\":\"event\",\"handler\":\"" + handler + "\",\"id\":\"1\"}", true).get(5, TimeUnit.SECONDS);
    await(messages, "Clicked 1");
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void await(List<String> messages, String part) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5000;
    while (System.currentTimeMillis() < deadline) {
      if (messages.stream().anyMatch(m -> m.contains(part))) {
        return;
      }
      Thread.sleep(10);
    }
    fail("no message with " + part + " in " + messages);
  }

  private static String find(String html, String regex) {
    Matcher m = Pattern.compile(regex).matcher(html);
    if (!m.find()) {
      fail("no match for " + regex + " in " + html);
    }
    return m.group(1);
  }
}
