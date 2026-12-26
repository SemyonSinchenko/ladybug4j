package io.github.semyonsinchenko.ladybug4j.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.exceptions.AuthenticationException;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.types.Node;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The server end to end over loopback: the official Neo4j Java driver against the {@code
 * benchmark-small} fixture, plus raw sockets for the connection limit and the idle timeout.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "ladybug4j.bolt.port=0",
      "ladybug4j.bolt.max-connections=4",
      "ladybug4j.bolt.idle-timeout=2s",
      "ladybug4j.auth.users.reader=secret",
      "ladybug4j.database.options.threads=2",
      "ladybug4j.database.options.memory_budget_bytes=1073741824"
    })
@Timeout(120)
class BoltServerTest {

  @Autowired BoltServer server;

  @LocalServerPort int httpPort;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("ladybug4j.database.path", BoltServerTest::fixture);
  }

  static String fixture() {
    String root = System.getProperty("ladybug4j.rootDir");
    Path base = root == null ? Path.of("..").toAbsolutePath().normalize() : Path.of(root);
    return base.resolve("fixtures/native-v49/optimizer/benchmark-small-db").toString();
  }

  private Driver driver(String password) {
    return GraphDatabase.driver(
        "bolt://localhost:" + server.port(), AuthTokens.basic("reader", password));
  }

  @Test
  void theOfficialDriverQueriesTheDatabase() {
    try (Driver driver = driver("secret");
        Session session = driver.session()) {
      driver.verifyConnectivity();
      List<Record> rows =
          session
              .run(
                  "MATCH (p:Person) WHERE p.ID < $limit RETURN p.ID AS id, p ORDER BY p.ID",
                  Map.of("limit", 1_000_003L))
              .list();
      assertEquals(3, rows.size());
      assertEquals(1_000_000L, rows.get(0).get("id").asLong());
      Node person = rows.get(0).get("p").asNode();
      assertTrue(person.hasLabel("Person"));
      assertEquals(1_000_000L, person.get("ID").asLong());

      long count = session.run("MATCH (a:Person), (b:Person) RETURN a.ID").list().size();
      assertEquals(250L * 250L, count);

      assertThrows(ClientException.class, () -> session.run("MATCH (p:Nope) RETURN p").consume());
      assertEquals(1L, session.run("RETURN 1 AS one").single().get("one").asLong());

      long inTransaction =
          session
              .executeRead(tx -> tx.run("MATCH (t:Tag) RETURN count(*) AS n").single())
              .get("n")
              .asLong();
      assertEquals(120L, inTransaction);
    }
  }

  @Test
  void wrongCredentialsAreRefused() {
    try (Driver driver = driver("wrong")) {
      assertThrows(AuthenticationException.class, driver::verifyConnectivity);
    }
  }

  @Test
  void connectionsBeyondTheLimitAreClosed() throws Exception {
    Socket[] open = new Socket[4];
    try {
      for (int i = 0; i < open.length; i++) {
        open[i] = handshake();
      }
      waitFor(() -> server.openConnections() == 4);
      long refusedBefore = server.refusedConnections();
      try (Socket extra = new Socket("localhost", server.port())) {
        extra.setSoTimeout(5_000);
        assertEquals(-1, extra.getInputStream().read());
      }
      assertEquals(refusedBefore + 1, server.refusedConnections());
    } finally {
      for (Socket socket : open) {
        if (socket != null) {
          socket.close();
        }
      }
    }
    waitFor(() -> server.openConnections() == 0);
  }

  @Test
  void anIdleConnectionIsClosed() throws Exception {
    try (Socket socket = handshake()) {
      socket.setSoTimeout(10_000);
      long started = System.nanoTime();
      assertEquals(-1, socket.getInputStream().read());
      assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() >= 1_000);
    }
  }

  @Test
  void healthReportsTheListenerAndTheDatabase() throws Exception {
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    HttpResponse<String> health =
        client.send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + httpPort + "/actuator/health"))
                .timeout(Duration.ofSeconds(10))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, health.statusCode());
    assertTrue(health.body().contains("\"ladybug4j\""), health.body());
    assertTrue(health.body().contains("\"boltPort\":" + server.port()), health.body());
    HttpResponse<String> metric =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:"
                            + httpPort
                            + "/actuator/metrics/ladybug4j.bolt.connections.accepted"))
                .timeout(Duration.ofSeconds(10))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, metric.statusCode(), metric.body());
  }

  /** A raw socket that completed the Bolt 5.4 handshake. */
  private Socket handshake() throws Exception {
    Socket socket = new Socket("localhost", server.port());
    socket.setSoTimeout(10_000);
    OutputStream out = socket.getOutputStream();
    out.write(
        new byte[] {0x60, 0x60, (byte) 0xB0, 0x17, 0, 0, 4, 5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
    out.flush();
    InputStream in = socket.getInputStream();
    byte[] version = in.readNBytes(4);
    assertEquals(5, version[3]);
    return socket;
  }

  private static void waitFor(java.util.function.BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not reached within 10 s");
      }
      Thread.sleep(20);
    }
  }
}
