package j2act.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import j2act.cluster.Node;
import j2act.cluster.SharedLeases;
import java.time.Duration;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** ADR 0037: the cluster's servers, secret and leases in the app's database, on H2 and SQLite. */
class ClusterTablesTest {

  private static DataSource h2(String name) throws Exception {
    DataSource ds = JdbcRetainedStateStorageTest.dataSource("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1", true);
    JdbcRetainedStateStorageTest.schema(ds, "h2");
    return ds;
  }

  private static DataSource sqlite(String name) throws Exception {
    java.io.File file = java.io.File.createTempFile(name, ".db");
    file.deleteOnExit();
    DataSource ds = JdbcRetainedStateStorageTest.dataSource("jdbc:sqlite:" + file.getPath(), true);
    JdbcRetainedStateStorageTest.schema(ds, "sqlite");
    return ds;
  }

  @Test void serversFindEachOtherAndShareOneSecretOnH2() throws Exception {
    servers(h2("discovery"));
  }

  @Test void serversFindEachOtherAndShareOneSecretOnSqlite() throws Exception {
    servers(sqlite("discovery"));
  }

  private static void servers(DataSource ds) {
    DatabaseDiscovery a = DatabaseDiscovery.of(ds);
    DatabaseDiscovery b = DatabaseDiscovery.of(ds);
    a.register(new Node("a1", "http://a"));
    b.register(new Node("b1", "http://b"));
    Set<Node> seen = a.discoverPeers();
    assertTrue(seen.contains(Node.at("http://a")) && seen.contains(Node.at("http://b")), seen.toString());
    String secret = a.secret();
    assertTrue(secret.length() >= 32);
    assertEquals(secret, b.secret(), "one secret for the cluster");
    b.unregister(new Node("b1", "http://b"));
    assertFalse(a.discoverPeers().contains(Node.at("http://b")));
  }

  @Test void anInsertThatFailsForAnotherReasonSaysWhyOnH2() throws Exception {
    insertFails(h2("failing"), "ALTER TABLE j2act_shared_lease ADD COLUMN extra VARCHAR(10) NOT NULL");
  }

  @Test void anInsertThatFailsForAnotherReasonSaysWhyOnSqlite() throws Exception {
    // A constraint error that is no other server's row: SQLite reports RAISE(ABORT) as one.
    insertFails(sqlite("failing"), "CREATE TRIGGER refuse BEFORE INSERT ON j2act_shared_lease"
      + " BEGIN SELECT RAISE(ABORT, 'refused by the schema'); END");
  }

  /**
   * Only another server's row first is passed over: an INSERT that fails for any other reason, even a constraint the
   * schema has, is reported as the database said it, not as a lease that changed hands.
   */
  private static void insertFails(DataSource ds, String breaking) throws Exception {
    try (java.sql.Connection c = ds.getConnection(); java.sql.Statement s = c.createStatement()) {
      s.execute(breaking);
    }
    IllegalStateException failed = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
      () -> DatabaseLeases.of(ds).acquire("com.example.Room|\"lobby\"", new Node("a1", "http://a"),
        Duration.ofSeconds(5)));
    assertFalse(failed.getMessage().contains("changed hands"), failed.getMessage());
  }

  @Test void oneHolderAtATimeAndAHolderThatLostItCannotRenewOnH2() throws Exception {
    leases(h2("leases"));
  }

  @Test void oneHolderAtATimeAndAHolderThatLostItCannotRenewOnSqlite() throws Exception {
    leases(sqlite("leases"));
  }

  private static void leases(DataSource ds) throws Exception {
    DatabaseLeases leases = DatabaseLeases.of(ds);
    Node a = new Node("a1", "http://a");
    Node b = new Node("b1", "http://b");
    String store = "com.example.Room|\"lobby\"";
    SharedLeases.Lease first = leases.acquire(store, a, Duration.ofMillis(200));
    assertEquals(a, first.holder);
    assertEquals(a, leases.acquire(store, b, Duration.ofMillis(200)).holder, "A holds it while its term runs");
    Thread.sleep(300);
    // Lapsed, it is not A's to renew even before anyone takes it: B may be taking it now.
    assertFalse(leases.renew(first, Duration.ofSeconds(5)), "a lapsed lease is not renewed");
    SharedLeases.Lease second = leases.acquire(store, b, Duration.ofSeconds(5));
    assertEquals(b, second.holder, "B takes the lapsed lease");
    assertEquals(first.epoch + 1, second.epoch, "with a higher epoch");
    assertFalse(leases.renew(first, Duration.ofSeconds(5)), "A lost it and cannot renew it");
    assertTrue(leases.renew(second, Duration.ofSeconds(5)));
    leases.release(second);
    SharedLeases.Lease third = leases.acquire(store, a, Duration.ofSeconds(5));
    assertEquals(a, third.holder, "a released lease is free");

    // A stops and hands the store to B, which holds it at once, with a higher epoch.
    SharedLeases.Lease handed = leases.handOver(third, b, Duration.ofSeconds(5));
    assertEquals(b, handed.holder);
    assertEquals(third.epoch + 1, handed.epoch);
    assertEquals(b, leases.acquire(store, a, Duration.ofSeconds(5)).holder, "B holds it now");
    assertFalse(leases.renew(third, Duration.ofSeconds(5)), "A gave it away");
    assertNull(leases.handOver(third, a, Duration.ofSeconds(5)), "nor can it give it again");
  }
}
