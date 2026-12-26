package io.github.semyonsinchenko.ladybug4j.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Bolt over TLS from a Spring Boot SSL bundle. The test key store is a committed self-signed {@code
 * CN=localhost} EC certificate (password {@code test-only}, valid for 100 years), made with {@code
 * keytool -genkeypair}; it protects nothing.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
      "ladybug4j.bolt.port=0",
      "ladybug4j.bolt.ssl-bundle=bolt",
      "ladybug4j.auth.mode=none",
      "spring.ssl.bundle.jks.bolt.keystore.location=classpath:bolt-test-keystore.p12",
      "spring.ssl.bundle.jks.bolt.keystore.password=test-only",
      "spring.ssl.bundle.jks.bolt.keystore.type=PKCS12"
    })
@Timeout(120)
class BoltTlsTest {

  @Autowired BoltServer server;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("ladybug4j.database.path", BoltServerTest::fixture);
  }

  @Test
  void driversConnectOverTlsAndPlainConnectionsFail() {
    try (Driver driver =
            GraphDatabase.driver("bolt+ssc://localhost:" + server.port(), AuthTokens.none());
        Session session = driver.session()) {
      assertEquals(
          250L, session.run("MATCH (p:Person) RETURN count(*) AS n").single().get("n").asLong());
    }
    try (Driver plain =
        GraphDatabase.driver("bolt://localhost:" + server.port(), AuthTokens.none())) {
      assertThrows(Neo4jException.class, plain::verifyConnectivity);
    }
  }
}
