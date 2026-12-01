package com.example.javalin.model;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** Host-owned repository on the app's H2 database, plain JDBC. j2act never sees a connection (ADR 0004). */
@Singleton
public class People {

  private static final List<String> NAMES = List.of("Ada Lovelace", "Alan Turing", "Barbara Liskov", "Donald Knuth",
    "Edsger Dijkstra", "Frances Allen", "Grace Hopper", "Ken Thompson", "Margaret Hamilton");

  private final DataSource dataSource;
  private final AtomicInteger searches = new AtomicInteger();

  @Inject
  public People(DataSource dataSource) throws SQLException {
    this.dataSource = dataSource;
    try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
      s.execute("create table if not exists person (id identity primary key, name varchar(200) not null)");
      try (ResultSet r = s.executeQuery("select count(*) from person")) {
        r.next();
        if (r.getLong(1) > 0) {
          return;
        }
      }
      try (PreparedStatement insert = c.prepareStatement("insert into person (name) values (?)")) {
        for (String name : NAMES) {
          insert.setString(1, name);
          insert.executeUpdate();
        }
      }
    }
  }

  /** Slow on purpose, so the page shows fetching and fast typing supersedes runs. */
  public List<String> search(String filter) throws InterruptedException, SQLException {
    searches.incrementAndGet();
    Thread.sleep(300);
    return names("select name from person where lower(name) like ? order by name",
      "%" + filter.toLowerCase(Locale.ROOT) + "%");
  }

  public List<String> all() throws SQLException {
    return names("select name from person order by name", null);
  }

  public long count() throws SQLException {
    try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
         ResultSet r = s.executeQuery("select count(*) from person")) {
      r.next();
      return r.getLong(1);
    }
  }

  public int searches() {
    return searches.get();
  }

  private List<String> names(String sql, String parameter) throws SQLException {
    try (Connection c = dataSource.getConnection(); PreparedStatement query = c.prepareStatement(sql)) {
      if (parameter != null) {
        query.setString(1, parameter);
      }
      List<String> names = new ArrayList<>();
      try (ResultSet r = query.executeQuery()) {
        while (r.next()) {
          names.add(r.getString(1));
        }
      }
      return names;
    }
  }
}
