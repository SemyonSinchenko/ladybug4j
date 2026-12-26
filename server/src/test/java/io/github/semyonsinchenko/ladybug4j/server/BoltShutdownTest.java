package io.github.semyonsinchenko.ladybug4j.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.Database;
import java.net.ConnectException;
import java.net.Socket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Stopping the listener cancels a session that holds a half-read result and frees its slot. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      "ladybug4j.bolt.port=0",
      "ladybug4j.auth.mode=none",
      "ladybug4j.database.options.max_running_queries=1"
    })
@DirtiesContext
@Timeout(120)
class BoltShutdownTest {

  @Autowired BoltServer server;
  @Autowired Database database;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("ladybug4j.database.path", BoltServerTest::fixture);
  }

  @Test
  void stoppingCancelsOpenSessions() throws Exception {
    int port = server.port();
    Config config = Config.builder().withFetchSize(10).build();
    try (Driver driver =
            GraphDatabase.driver("bolt://localhost:" + port, AuthTokens.none(), config);
        Session session = driver.session()) {
      Result result = session.run("MATCH (a:Person), (b:Person), (c:Tag) RETURN a.ID, b.ID, c.ID");
      assertTrue(result.hasNext());
      result.next();
      assertEquals(1, server.openConnections());
      assertEquals(1, database.admissionStatus().running());

      server.stop();

      assertFalse(server.isRunning());
      assertEquals(0, server.openConnections());
      assertThrows(Neo4jException.class, () -> result.list());
      assertThrows(ConnectException.class, () -> new Socket("localhost", port).close());
      long deadline = System.nanoTime() + 10_000_000_000L;
      while (database.admissionStatus().running() != 0 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(0, database.admissionStatus().running());
    }
  }
}
