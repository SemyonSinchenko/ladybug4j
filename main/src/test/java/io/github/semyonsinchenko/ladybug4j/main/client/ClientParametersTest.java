package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryParameters;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

/** Scenarios "Parameter sets" and "Closing a parameter set" over the benchmark fixture. */
@Timeout(60)
class ClientParametersTest {

  private static final String BY_ID = "MATCH (p:Person) WHERE p.ID = $id RETURN p.ID";

  private static Database benchmark() {
    return Database.open(
        NativeFixtures.benchmarkDatabase(),
        TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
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

  /**
   * Scenario "List parameter setter": a list in the pre-order node encoding binds a list parameter
   * typed as native types it, and a malformed or mixed list leaves the set unchanged.
   */
  @Test
  void listSetterBindsATypedList() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long parameters = session.createParameters();
      // [1, null, "é"]: STRING absorbs the integer, so the list is a STRING list.
      byte[] utf8 = "é".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      session.setListParameter(
          parameters,
          "p",
          new byte[] {5, 2, 0, 4},
          new int[] {3, 0, 0, 0},
          new long[] {0, 1, 0, 0},
          new double[4],
          utf8,
          new int[] {0, 0, 0, utf8.length});
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () ->
              session.setListParameter(
                  parameters,
                  "p",
                  new byte[] {5, 2, 1},
                  new int[] {2, 0, 0},
                  new long[] {0, 1, 1},
                  new double[3],
                  new byte[0],
                  new int[3]));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () ->
              session.setListParameter(
                  parameters,
                  "p",
                  new byte[] {2},
                  new int[1],
                  new long[1],
                  new double[1],
                  new byte[0],
                  new int[1]));
      ClientTable rows = result(session, session.prepare("UNWIND $p AS x RETURN x", parameters));
      assertEquals(3, rows.rowCount());
      assertEquals("1", rows.column("x").string(0));
      assertEquals("é", rows.column("x").string(2));
    }
  }

  /** Scenario "Integer-width setters": the columns keep the parameters' types and values. */
  @Test
  void integerWidthSettersKeepTheirTypes() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        org.apache.arrow.memory.BufferAllocator allocator =
            new org.apache.arrow.memory.RootAllocator();
        org.apache.arrow.c.ArrowArrayStream stream =
            org.apache.arrow.c.ArrowArrayStream.allocateNew(allocator)) {
      long parameters = session.createParameters();
      session.setInt8Parameter(parameters, "a", -5);
      session.setUInt16Parameter(parameters, "b", 65535);
      session.setUInt64Parameter(parameters, "c", -1L);
      long handle = session.prepare("RETURN $a, $b, $c", parameters);
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      try (org.apache.arrow.vector.ipc.ArrowReader reader =
          org.apache.arrow.c.Data.importArrayStream(allocator, stream)) {
        org.apache.arrow.vector.VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertTrue(reader.loadNextBatch());
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(8, true),
            root.getVector(0).getField().getType());
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(16, false),
            root.getVector(1).getField().getType());
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(64, false),
            root.getVector(2).getField().getType());
        assertEquals(-5, ((org.apache.arrow.vector.TinyIntVector) root.getVector(0)).get(0));
        assertEquals(65535, ((org.apache.arrow.vector.UInt2Vector) root.getVector(1)).get(0));
        assertEquals(
            "18446744073709551615",
            Long.toUnsignedString(
                ((org.apache.arrow.vector.UInt8Vector) root.getVector(2)).get(0)));
      } catch (java.io.IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
      session.closeResult(handle);
    }
  }

  /**
   * Contract-surface "Integer-width leaves in nested shapes": nested values with integer leaves
   * bind, execute and export with the leaves' Arrow integer types.
   */
  /** Scenario "Floating setters": DOUBLE and FLOAT values keep their exact bit patterns. */
  @Test
  void floatingSettersKeepTheirBits() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        org.apache.arrow.memory.BufferAllocator allocator =
            new org.apache.arrow.memory.RootAllocator();
        org.apache.arrow.c.ArrowArrayStream stream =
            org.apache.arrow.c.ArrowArrayStream.allocateNew(allocator)) {
      double nan = Double.longBitsToDouble(0xfff8000000000123L);
      long parameters = session.createParameters();
      session.setDoubleParameter(parameters, "d", -0.0);
      session.setDoubleParameter(parameters, "n", nan);
      session.setFloatParameter(parameters, "f", 0.1f);
      long handle = session.prepare("RETURN $d, $n, $f", parameters);
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      try (org.apache.arrow.vector.ipc.ArrowReader reader =
          org.apache.arrow.c.Data.importArrayStream(allocator, stream)) {
        org.apache.arrow.vector.VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertTrue(reader.loadNextBatch());
        org.apache.arrow.vector.Float8Vector d =
            (org.apache.arrow.vector.Float8Vector) root.getVector(0);
        org.apache.arrow.vector.Float8Vector n =
            (org.apache.arrow.vector.Float8Vector) root.getVector(1);
        org.apache.arrow.vector.Float4Vector f =
            (org.apache.arrow.vector.Float4Vector) root.getVector(2);
        assertEquals(0x8000000000000000L, d.getDataBuffer().getLong(0), "-0.0 keeps its sign bit");
        assertEquals(0xfff8000000000123L, n.getDataBuffer().getLong(0), "NaN keeps its payload");
        assertEquals(Float.floatToRawIntBits(0.1f), f.getDataBuffer().getInt(0));
      } catch (java.io.IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
      session.closeResult(handle);
    }
  }

  /**
   * Scenario "Exact numeric setters": an INT128 and a DECIMAL(5, 2) given as words keep their types
   * and exact values through the export.
   */
  @Test
  void exactNumericSettersKeepTheirTypes() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        org.apache.arrow.memory.BufferAllocator allocator =
            new org.apache.arrow.memory.RootAllocator();
        org.apache.arrow.c.ArrowArrayStream stream =
            org.apache.arrow.c.ArrowArrayStream.allocateNew(allocator)) {
      long parameters = session.createParameters();
      session.setInt128Parameter(parameters, "b", 0L, Long.MIN_VALUE);
      session.setDecimalParameter(parameters, "d", -12345L, -1L, 5, 2);
      long handle = session.prepare("RETURN $b, $d", parameters);
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      try (org.apache.arrow.vector.ipc.ArrowReader reader =
          org.apache.arrow.c.Data.importArrayStream(allocator, stream)) {
        org.apache.arrow.vector.VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertEquals(
            "Decimal(38, 0, 128)", root.getSchema().getFields().get(0).getType().toString());
        assertEquals(
            "Decimal(5, 2, 128)", root.getSchema().getFields().get(1).getType().toString());
        assertTrue(reader.loadNextBatch());
        assertEquals(
            new java.math.BigDecimal(java.math.BigInteger.ONE.shiftLeft(127).negate()),
            ((org.apache.arrow.vector.DecimalVector) root.getVector(0)).getObject(0));
        assertEquals(
            new java.math.BigDecimal("-123.45"),
            ((org.apache.arrow.vector.DecimalVector) root.getVector(1)).getObject(0));
      } catch (java.io.IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
      session.closeResult(handle);
    }
  }

  /** Scenario "Timestamp setters". */
  /** Scenario "Interval setter": each field at an extreme, read back exactly. */
  @Test
  void intervalSetterHoldsEveryFieldExactly() {
    try (Database database = benchmark();
        io.github.semyonsinchenko.ladybug4j.main.Connection connection = database.connect()) {
      for (int[] fields :
          new int[][] {{1, -2}, {Integer.MIN_VALUE, 0}, {Integer.MAX_VALUE, Integer.MIN_VALUE}}) {
        for (long micros : new long[] {3, Long.MIN_VALUE, Long.MAX_VALUE}) {
          QueryParameters parameters =
              QueryParameters.empty().withInterval("p", fields[0], fields[1], micros);
          try (QueryResults.Rows rows =
              QueryResults.materialize(connection.query("RETURN $p", parameters))) {
            assertEquals(LogicalTypeId.INTERVAL, rows.columnType(0));
            assertEquals(1, rows.rowCount());
            java.math.BigInteger words = rows.getBigInteger(0, 0);
            long word0 = words.longValue();
            assertEquals(
                List.of(fields[0], fields[1], micros),
                List.of(
                    io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath.months(
                        word0),
                    io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath.days(
                        word0),
                    words.shiftRight(64).longValue()));
          }
        }
      }
    }
  }

  /** Scenario "Interval setter" through the session, within the export's time range. */
  @Test
  void intervalSetterReachesAnExportedResult() throws java.io.IOException {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        org.apache.arrow.memory.BufferAllocator allocator =
            new org.apache.arrow.memory.RootAllocator();
        org.apache.arrow.c.ArrowArrayStream stream =
            org.apache.arrow.c.ArrowArrayStream.allocateNew(allocator)) {
      long parameters = session.createParameters();
      session.setIntervalParameter(parameters, "p", Integer.MIN_VALUE, Integer.MAX_VALUE, -3);
      long handle = session.prepare("RETURN $p", parameters);
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      try (org.apache.arrow.vector.ipc.ArrowReader reader =
          org.apache.arrow.c.Data.importArrayStream(allocator, stream)) {
        assertTrue(reader.loadNextBatch());
        org.apache.arrow.vector.IntervalMonthDayNanoVector values =
            (org.apache.arrow.vector.IntervalMonthDayNanoVector)
                reader.getVectorSchemaRoot().getVector(0);
        org.apache.arrow.vector.holders.NullableIntervalMonthDayNanoHolder holder =
            new org.apache.arrow.vector.holders.NullableIntervalMonthDayNanoHolder();
        values.get(0, holder);
        assertEquals(Integer.MIN_VALUE, holder.months);
        assertEquals(Integer.MAX_VALUE, holder.days);
        assertEquals(-3000, holder.nanoseconds);
      }
      session.closeResult(handle);
    }
  }

  /** Scenario "Interval parameter type": a new value, no change of the bound type. */
  @Test
  void anIntervalStatementTakesAnotherValueAtExecute() {
    try (Database database = benchmark();
        io.github.semyonsinchenko.ladybug4j.main.Connection connection = database.connect()) {
      io.github.semyonsinchenko.ladybug4j.main.PreparedStatement statement =
          connection.prepare("RETURN $p", QueryParameters.empty().withInterval("p", 1, 0, 0));
      for (int days : new int[] {0, 5, -7}) {
        try (QueryResults.Rows rows =
            QueryResults.materialize(
                connection.execute(
                    statement, QueryParameters.empty().withInterval("p", 0, days, 0)))) {
          assertEquals(LogicalTypeId.INTERVAL, rows.columnType(0));
          assertEquals(
              days,
              io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath.days(
                  rows.getBigInteger(0, 0).longValue()));
        }
      }
    }
  }

  @Test
  void timestampSettersKeepTheirTypes() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        org.apache.arrow.memory.BufferAllocator allocator =
            new org.apache.arrow.memory.RootAllocator();
        org.apache.arrow.c.ArrowArrayStream stream =
            org.apache.arrow.c.ArrowArrayStream.allocateNew(allocator)) {
      long parameters = session.createParameters();
      session.setTimestampParameter(parameters, "t", "TIMESTAMP", -1);
      session.setTimestampParameter(parameters, "n", "TIMESTAMP_NS", Long.MAX_VALUE);
      session.setTimestampParameter(parameters, "z", "TIMESTAMP_TZ", 0);
      session.setTimestampParameter(parameters, "s", "TIMESTAMP_SEC", Long.MIN_VALUE);
      session.setTimestampParameter(parameters, "m", "TIMESTAMP_MS", 1_577_836_800_123L);
      long handle = session.prepare("RETURN $t, $n, $z, $s, $m", parameters);
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      try (org.apache.arrow.vector.ipc.ArrowReader reader =
          org.apache.arrow.c.Data.importArrayStream(allocator, stream)) {
        org.apache.arrow.vector.VectorSchemaRoot root = reader.getVectorSchemaRoot();
        List<String> types = new java.util.ArrayList<>();
        for (org.apache.arrow.vector.types.pojo.Field field : root.getSchema().getFields()) {
          types.add(field.getType().toString());
        }
        assertEquals(
            List.of(
                "Timestamp(MICROSECOND, null)",
                "Timestamp(NANOSECOND, null)",
                "Timestamp(MICROSECOND, UTC)",
                "Timestamp(SECOND, null)",
                "Timestamp(MILLISECOND, null)"),
            types);
        assertTrue(reader.loadNextBatch());
        List<Long> values = new java.util.ArrayList<>();
        for (int c = 0; c < 5; c++) {
          values.add(((org.apache.arrow.vector.TimeStampVector) root.getVector(c)).get(0));
        }
        assertEquals(List.of(-1L, Long.MAX_VALUE, 0L, Long.MIN_VALUE, 1_577_836_800_123L), values);
      } catch (java.io.IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
      session.closeResult(handle);
    }
  }

  @Test
  void nestedIntegerLeavesExportWithTheirTypes() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        org.apache.arrow.memory.BufferAllocator allocator =
            new org.apache.arrow.memory.RootAllocator();
        org.apache.arrow.c.ArrowArrayStream stream =
            org.apache.arrow.c.ArrowArrayStream.allocateNew(allocator)) {
      long handle =
          session.prepare(
              "RETURN [CAST(1 AS UINT8)] AS l, array_value(CAST(1 AS INT16), CAST(2 AS INT16)) AS"
                  + " a, {a: CAST(2 AS INT32), b: to_uint64(18446744073709551615)} AS s,"
                  + " map([CAST(3 AS UINT32)], [CAST(-4 AS INT8)]) AS m",
              0);
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      try (org.apache.arrow.vector.ipc.ArrowReader reader =
          org.apache.arrow.c.Data.importArrayStream(allocator, stream)) {
        org.apache.arrow.vector.VectorSchemaRoot root = reader.getVectorSchemaRoot();
        assertTrue(reader.loadNextBatch());
        var fields = root.getSchema().getFields();
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(8, false),
            fields.get(0).getChildren().getFirst().getType());
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(16, true),
            fields.get(1).getChildren().getFirst().getType());
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(32, true),
            fields.get(2).getChildren().get(0).getType());
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(64, false),
            fields.get(2).getChildren().get(1).getType());
        var entries = fields.get(3).getChildren().getFirst().getChildren();
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(32, false),
            entries.get(0).getType());
        assertEquals(
            new org.apache.arrow.vector.types.pojo.ArrowType.Int(8, true),
            entries.get(1).getType());
        var list = (org.apache.arrow.vector.complex.ListVector) root.getVector(0);
        assertEquals(1, ((org.apache.arrow.vector.UInt1Vector) list.getDataVector()).get(0));
      } catch (java.io.IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
      session.closeResult(handle);
    }
  }

  /** Scenario "Invalid setter arguments": an out-of-range value leaves the set unchanged. */
  @Test
  void outOfRangeIntegerSettersLeaveTheSetUnchanged() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long parameters = session.createParameters();
      session.setInt8Parameter(parameters, "a", 7);
      fails(
          ClientErrorCodes.INVALID_ARGUMENT, () -> session.setInt8Parameter(parameters, "a", 128));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT, () -> session.setUInt8Parameter(parameters, "a", -1));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () -> session.setUInt32Parameter(parameters, "a", 1L << 32));
      // Precision 39, scale above the precision, and 10^5 at precision 5.
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () -> session.setDecimalParameter(parameters, "a", 1, 0, 39, 0));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () -> session.setDecimalParameter(parameters, "a", 1, 0, 5, 6));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () -> session.setDecimalParameter(parameters, "a", 100_000, 0, 5, 0));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () -> session.setDecimalParameter(parameters, "a", -100_000, -1, 5, 0));
      ClientTable rows =
          result(session, session.prepare("RETURN CAST($a AS INT64) AS a", parameters));
      assertEquals(7, rows.column("a").int64(0), "the set kept its value");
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
      for (String typeName : java.util.Arrays.asList("DATE", "TIMESTAMPTZ", "timestamp", null)) {
        fails(
            ClientErrorCodes.INVALID_ARGUMENT,
            () -> session.setTimestampParameter(parameters, "s", typeName, 0));
      }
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
      fails(
          ClientErrorCodes.INVALID_HANDLE,
          () -> session.setTimestampParameter(handle, "x", "TIMESTAMP", 1));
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
