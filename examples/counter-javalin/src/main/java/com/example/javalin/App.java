package com.example.javalin;

import static j2act.router.Routes.*;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.example.javalin.model.TickBus;
import com.example.javalin.pages.HomePage;
import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;
import j2act.J2Act;
import j2act.javalin.J2ActPlugin;
import j2act.jdbc.JdbcRetainedStateStorage;

/**
 * The whole app: Javalin with the j2act plugin, Guice for the app's services, H2 for its data and Retained State.
 * Run it with {@code java -jar target/counter-javalin.jar}; the port and database come from -Ddemo.port and
 * -Ddemo.db.
 */
public final class App {

  private App() {
  }

  public static void main(String[] args) {
    Javalin app = start(Integer.getInteger("demo.port", 8093), System.getProperty("demo.db", "target/demo"));
    // Javalin stops only when told: so a SIGTERM stops it, and j2act saves its tabs' Retained State (ADR 0026).
    Runtime.getRuntime().addShutdownHook(new Thread(app::stop, "stop"));
  }

  public static Javalin start(int port, String database) {
    JdbcDataSource dataSource = new JdbcDataSource();
    // A file, so drafts saved on shutdown or at a checkpoint come back after a restart (ADR 0026).
    dataSource.setURL("jdbc:h2:file:" + Path.of(database).toAbsolutePath() + ";AUTO_SERVER=TRUE");
    dataSource.setUser("sa");
    migrate(dataSource);
    Injector injector = Guice.createInjector(new AbstractModule() {
      @Override protected void configure() {
        bind(DataSource.class).toInstance(dataSource);
      }
    });
    Javalin app = Javalin.create(config -> {
      config.router.contextPath = "/counter-javalin";
      config.concurrency.useVirtualThreads = true;
      // The page's classic scripts. Browser distributions from mvnpm jars come from the plugin, which serves every
      // jar's META-INF/resources as a servlet container does (ADR 0022).
      config.staticFiles.add("/public", Location.CLASSPATH);
      config.registerPlugin(new J2ActPlugin(j2act -> j2act
        .routes(routes(
          page("/", HomePage.class)
        ))
        .customize(builder -> customize(builder, injector, dataSource))));
      config.events.serverStopped(() -> injector.getInstance(TickBus.class).close());
    });
    return app.start(port);
  }

  /** j2act's table, from the script j2act-retained-jdbc ships, as an app's migrations would run it. */
  private static void migrate(DataSource dataSource) {
    try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
      s.execute("runscript from 'classpath:j2act/jdbc/schema-h2.sql'");
    } catch (SQLException e) {
      throw new IllegalStateException("cannot create j2act's tables", e);
    }
  }

  private static void customize(J2Act.Builder builder, Injector injector, DataSource dataSource) {
    // Guice fills components' @Inject fields (ADR 0004).
    builder.withMembersInjector(injector::injectMembers);
    builder.withRetainedStateStorage(JdbcRetainedStateStorage.of(dataSource)).withSaveOnShutdown();
    // The Retained State browser check evicts idle tabs quickly and pauses hidden tabs:
    // -Ddemo.idle-timeout=PT3S -Ddemo.auto-pause=PT1S. -Ddemo.checkpoint-interval=PT1S saves live
    // drafts too, so they survive the server being killed.
    String idleTimeout = System.getProperty("demo.idle-timeout");
    if (idleTimeout != null) {
      builder.withIdleTimeout(Duration.parse(idleTimeout)).withSweepInterval(Duration.ofSeconds(1));
    }
    String autoPause = System.getProperty("demo.auto-pause");
    if (autoPause != null) {
      builder.withAutoPause(Duration.parse(autoPause));
    }
    String checkpointInterval = System.getProperty("demo.checkpoint-interval");
    if (checkpointInterval != null) {
      builder.withCheckpointInterval(Duration.parse(checkpointInterval));
    }
  }
}
