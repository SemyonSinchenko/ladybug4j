package io.github.semyonsinchenko.ladybug4j.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.Database;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.exceptions.TransientException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Admission under a server's settings: one running query, one waiting, and a third client refused
 * at once with a transient error a driver may retry.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      "ladybug4j.bolt.port=0",
      "ladybug4j.auth.mode=none",
      "ladybug4j.database.options.max_running_queries=1",
      "ladybug4j.database.options.max_queued_queries=1",
      "ladybug4j.database.options.memory_wait_timeout_ms=20000"
    })
@Timeout(120)
class BoltAdmissionTest {

  private static final String LARGE =
      "MATCH (a:Person), (b:Person), (c:Tag) RETURN a.ID, b.ID, c.ID";

  @Autowired BoltServer server;
  @Autowired Database database;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("ladybug4j.database.path", BoltServerTest::fixture);
  }

  @Test
  void aFullQueueRefusesAtOnce() throws Exception {
    Config config = Config.builder().withFetchSize(10).build();
    try (Driver driver =
            GraphDatabase.driver("bolt://localhost:" + server.port(), AuthTokens.none(), config);
        Session running = driver.session();
        Session waiting = driver.session();
        Session refused = driver.session()) {
      Result first = running.run(LARGE);
      first.next();
      assertEquals(1, database.admissionStatus().running());

      CompletableFuture<Long> queued =
          CompletableFuture.supplyAsync(
              () -> waiting.run("MATCH (t:Tag) RETURN count(*) AS n").single().get("n").asLong());
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (database.admissionStatus().queued() != 1 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(1, database.admissionStatus().queued());

      long start = System.nanoTime();
      TransientException failure =
          assertThrows(TransientException.class, () -> refused.run("RETURN 1").consume());
      assertEquals("Neo.TransientError.Request.NoThreadsAvailable", failure.code());
      assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 10);
      assertEquals(1, database.admissionStatus().rejected());

      first.consume();
      assertEquals(120L, queued.get(30, TimeUnit.SECONDS));
    }
  }
}
