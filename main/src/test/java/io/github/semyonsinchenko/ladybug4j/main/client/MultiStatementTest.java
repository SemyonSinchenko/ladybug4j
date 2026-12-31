package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Input holding several statements fails with the stable {@code LBJ-main-multi-statement}
 * diagnostic, on a connection and through the client facade, instead of an internal error; one
 * statement with a trailing semicolon still prepares.
 */
@Timeout(120)
class MultiStatementTest {

  private static Database open() {
    return Database.open(
        NativeFixtures.benchmarkDatabase(),
        TestDatabases.options(1, 1L << 30, Duration.ofSeconds(20)));
  }

  @Test
  void aConnectionRejectsSeveralStatements() {
    try (Database database = open();
        Connection connection = database.connect()) {
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class, () -> connection.prepare("RETURN 1; RETURN 2;"));
      assertEquals("LBJ-main-multi-statement", failure.diagnosticId());
      PreparedStatement statement = connection.prepare("RETURN 1;");
      assertEquals("RETURN 1;", statement.query());
    }
  }

  @Test
  void theClientFacadeReportsTheStableDiagnostic() {
    try (Database database = open();
        ClientSession session = ClientSession.over(database)) {
      ClientException failure =
          assertThrows(ClientException.class, () -> session.prepare("RETURN 1; RETURN 2", 0));
      assertEquals("LBJ-main-multi-statement", failure.code(), failure.getMessage());
    }
  }
}
