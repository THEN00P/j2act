package com.example.javalin;

import static j2act.router.Routes.*;

import io.javalin.Javalin;
import j2act.javalin.J2ActPlugin;

/**
 * The whole mount: the j2act plugin with its routes, next to the app's own endpoint. Run it with
 * {@code java -jar target/counter-javalin.jar}; -Ddemo.port sets the port.
 */
public final class App {

  private App() {
  }

  public static void main(String[] args) {
    Javalin app = start(Integer.getInteger("demo.port", 8093));
    // Javalin stops only when told: so a SIGTERM closes j2act too.
    Runtime.getRuntime().addShutdownHook(new Thread(app::stop, "stop"));
  }

  public static Javalin start(int port) {
    return Javalin.create(config -> {
      config.router.contextPath = "/counter-javalin";
      // Virtual threads where the JVM has them: lanes and action bodies run on them, with no cap on blocking work.
      config.concurrency.useVirtualThreads = true;
      config.routes.get("/api/hello", ctx -> ctx.result("hello from Javalin"));
      config.registerPlugin(new J2ActPlugin(j2act -> j2act
        .routes(routes(
          page("/", HomePage.class)
        ))));
    }).start(port);
  }
}
