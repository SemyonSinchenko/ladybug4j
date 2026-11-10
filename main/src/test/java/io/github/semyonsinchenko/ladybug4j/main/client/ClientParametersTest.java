package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import java.time.Duration;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

/** Change 120 "Parameter sets" and "Closing a parameter set" over the benchmark fixture. */
@Timeout(60)
class ClientParametersTest {

  private static final String BY_ID = "MATCH (p:Person) WHERE p.ID = $id RETURN p.ID";

  private static Database benchmark() {
    return Database.open(
        TestDatabases.benchmark(), TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
  }

  private static ClientException fails(String code, Executable call) {
    ClientException failure = assertThrows(ClientException.class, call);
    assertEquals(code, failure.code(), failure.getMessage());
    return failure;
  }

  /** Runs {@code handle} and reads its whole result. */
  private static ClientTable result(ClientSession session, long handle) {
    session.run(handle);
    ClientTable table = ArrowStreams.table(address -> session.exportStream(handle, address));
    session.closeResult(handle);
    return table;
  }

  private static long firstId(ClientSession session) {
    ClientTable ids =
        result(session, session.prepare("MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 1", 0));
    return ids.column("p.ID").int64(0);
  }

  @Test
  void prepareWithAParameterSet() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long id = firstId(session);
      long parameters = session.createParameters();
      session.setInt64Parameter(parameters, "id", id);
      long handle = session.prepare(BY_ID, parameters);
      ClientTable rows = result(session, handle);
      assertEquals(1, rows.rowCount());
      assertEquals(id, rows.column("p.ID").int64(0));
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.setInt64Parameter(parameters, "id", 1));
      assertEquals(0, session.openParameterSetCount());
    }
  }

  @Test
  void everyValueTypeRoundTrips() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long parameters = session.createParameters();
      session.setBoolParameter(parameters, "b", true);
      session.setInt64Parameter(parameters, "i", -7);
      session.setStringParameter(parameters, "s", "Grüße");
      session.setDateParameter(parameters, "d", (int) LocalDate.of(2011, 1, 1).toEpochDay());
      session.setNullParameter(parameters, "n");
      session.setInt64Parameter(parameters, "i", -8);
      ClientTable rows =
          result(
              session,
              session.prepare("RETURN $b, $i, $s, $d = DATE('2011-01-01') AS d, $n", parameters));
      assertEquals(-8, rows.column("$i").int64(0), "setting a name again replaces its value");
      assertEquals("Grüße", rows.column("$s").string(0));
      assertTrue(rows.column("d").bool(0));
      assertTrue(rows.column("$b").bool(0));
      assertEquals(1, rows.rowCount());
    }
  }

  @Test
  void failedPrepareConsumesTheSet() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long parameters = session.createParameters();
      session.setInt64Parameter(parameters, "id", 1);
      fails(ClientErrorCodes.PARSER, () -> session.prepare("MATCH (p:Person RETURN p", parameters));
      assertEquals(0, session.openHandleCount(), "no result handle");
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.closeParameters(parameters));
      long typed = session.createParameters();
      session.setBoolParameter(typed, "id", true);
      fails(ClientErrorCodes.BINDER, () -> session.prepare(BY_ID, typed));
      assertEquals(0, session.openParameterSetCount());
    }
  }

  @Test
  void zeroMeansNoParameters() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      session.closeResult(session.prepare("MATCH (p:Person) RETURN p.ID", 0));
      long deferred = session.prepare(BY_ID, 0);
      ClientException missing = fails(ClientErrorCodes.BINDER, () -> session.run(deferred));
      assertTrue(missing.getMessage().contains("Parameter id not found."), missing.getMessage());
      session.closeResult(deferred);
    }
  }

  @Test
  void invalidSetterArgumentsLeaveTheSetUnchanged() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long parameters = session.createParameters();
      session.setStringParameter(parameters, "s", "kept");
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> session.setInt64Parameter(parameters, "", 1));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT, () -> session.setInt64Parameter(parameters, null, 1));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () -> session.setStringParameter(parameters, "s", "bad\uDC00"));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () -> session.setStringParameter(parameters, "s", null));
      ClientTable rows = result(session, session.prepare("RETURN $s", parameters));
      assertEquals("kept", rows.column("$s").string(0));
    }
  }

  @Test
  void wrongHandleKind() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long parameters = session.createParameters();
      long handle = session.prepare("RETURN 1", 0);
      fails(ClientErrorCodes.INVALID_HANDLE, () -> session.run(parameters));
      fails(ClientErrorCodes.INVALID_HANDLE, () -> session.closeResult(parameters));
      fails(ClientErrorCodes.INVALID_HANDLE, () -> session.setInt64Parameter(handle, "x", 1));
      fails(ClientErrorCodes.INVALID_HANDLE, () -> session.prepare("RETURN 1", handle));
      assertEquals(1, session.openParameterSetCount(), "neither handle changed");
      assertEquals(1, session.openHandleCount());
      session.closeParameters(parameters);
      session.closeResult(handle);
    }
  }

  @Test
  void closeAnUnusedSet() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long parameters = session.createParameters();
      session.setInt64Parameter(parameters, "x", 1);
      session.closeParameters(parameters);
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.setInt64Parameter(parameters, "x", 2));
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.prepare("RETURN $x", parameters));
      assertEquals(0, session.openParameterSetCount());
    }
  }

  @Test
  void sessionCloseDropsOpenSets() {
    try (Database database = benchmark()) {
      ClientSession session = ClientSession.over(database);
      session.createParameters();
      session.createParameters();
      assertEquals(2, session.openParameterSetCount());
      session.close();
      assertEquals(0, session.openParameterSetCount());
      fails(ClientErrorCodes.SESSION_CLOSED, session::createParameters);
    }
  }
}
