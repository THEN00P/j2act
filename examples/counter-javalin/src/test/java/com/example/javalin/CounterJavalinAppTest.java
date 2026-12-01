package com.example.javalin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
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

/** The demo end to end: Guice and JDBC on the first paint, the socket, assets from the mvnpm jars. */
class CounterJavalinAppTest {

  private static Javalin app;
  private static String base;
  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeAll
  static void start() throws Exception {
    app = App.start(0, Files.createTempDirectory("counter-javalin").resolve("db").toString());
    base = "http://localhost:" + app.port() + "/counter-javalin";
  }

  @AfterAll
  static void stop() {
    app.stop();
  }

  @Test
  void theFirstPaintAwaitsTheInjectedRepository() throws Exception {
    HttpResponse<String> page = get("/");
    assertEquals(200, page.statusCode());
    // The search runs outside any loading(...), so the page waits for it.
    assertTrue(page.body().contains("<li>Grace Hopper</li>"), page.body());
    assertTrue(page.body().contains("<script src=\"/counter-javalin/_j2act/runtime.js\""), page.body());
  }

  @Test
  void staticFilesAndTheMvnpmJarsAreServed() throws Exception {
    assertEquals(200, get("/js/marks.js").statusCode());
    assertEquals(200, get("/_static/chart.js/4.5.1/dist/chart.umd.js").statusCode());
    assertEquals(200, get("/_static/quill/2.0.3/dist/quill.snow.css").statusCode());
    assertEquals(200, get("/_j2act/runtime.js").statusCode());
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
    // The count is inside loading(...): down the response when it is still loading as the page goes out, else here.
    if (!html.contains("people in H2: 9")) {
      await(messages, "people in H2: 9");
    }
    String handler = find(html, "data-j2-click=\"([^\"]+)\">(?:<!--[^>]*-->)?A: 0");
    socket.sendText("{\"type\":\"event\",\"handler\":\"" + handler + "\",\"id\":\"1\"}", true).get(5, TimeUnit.SECONDS);
    await(messages, "A: 1");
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
