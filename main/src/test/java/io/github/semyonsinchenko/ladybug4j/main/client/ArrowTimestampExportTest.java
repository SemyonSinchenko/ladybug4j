package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.TimeStampVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The five timestamp types export as native's Arrow timestamps of their unit, as views of the
 * result batch's own values, at the top level and as nested leaves; {@link ResultBatch} reads them
 * back as raw counts and as {@link LocalDateTime} or {@link Instant}.
 */
class ArrowTimestampExportTest {

  private static final List<String> NAMES = List.of("ts", "sec", "ms", "ns", "tz");
  private static final List<LogicalTypeId> TYPES =
      List.of(
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  /** Before the epoch, sub-unit remainders, each unit's INT64 extremes, and a null. */
  private static final Long[] VALUES = {-1L, -1_577_836_800L, Long.MIN_VALUE, Long.MAX_VALUE, null};

  private MemoryManager memory;
  private ResultHolder holder;
  private long exportAllocatorBaseline;

  @BeforeEach
  void openBudget() {
    memory = new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(5));
    holder =
        ResultHolder.create(
            MemoryGovernor.child(
                memory,
                MemoryPool.CLIENT_RESULTS,
                "timestamp test",
                1L << 30,
                0,
                new MemoryMetrics(),
                SegmentLifetimeMode.RESULT_STREAM_REGION,
                null),
            "timestamp test");
    exportAllocatorBaseline = ArrowCData.liveBlockBytes();
  }

  @AfterEach
  void everythingReturned() {
    if (!holder.isClosed()) {
      holder.release();
    }
    assertTrue(holder.isClosed(), "the export released its holder token");
    assertEquals(0, memory.releaseFailures(), "no release failed");
    assertEquals(
        exportAllocatorBaseline,
        ArrowCData.liveBlockBytes(),
        "the export allocator returned to its baseline");
    assertEquals(List.of(), memory.close(), "every holder returned its bytes");
  }

  private ResultStream stream(
      List<String> names, List<LogicalType> types, List<ResultBatch> batches) {
    Deque<ResultBatch> left = new ArrayDeque<>(batches);
    return ArrowExport.resultStream(
        names,
        types,
        left::pollFirst,
        () -> {
          for (ResultBatch batch : left) {
            batch.close();
          }
          left.clear();
        },
        holder,
        memory);
  }

  private static void export(ResultStream reader, ArrowArrayStream stream) {
    ArrowCData.exportStream(reader, ArrowCData.streamStruct(stream.memoryAddress()));
    reader.export().commit();
  }

  private static String format(ArrowType type) {
    ArrowType.Timestamp timestamp = (ArrowType.Timestamp) type;
    String unit =
        switch (timestamp.getUnit()) {
          case SECOND -> "s";
          case MILLISECOND -> "m";
          case MICROSECOND -> "u";
          case NANOSECOND -> "n";
        };
    return "ts" + unit + ":" + (timestamp.getTimezone() == null ? "" : timestamp.getTimezone());
  }

  @Test
  void theMappingsAreNativesTimestampFormatsWithoutACopy() {
    List<String> formats = new ArrayList<>();
    for (LogicalTypeId type : TYPES) {
      ArrowExport.Mapping mapping = ArrowExport.mapping(type);
      assertEquals(ArrowExport.Copy.ZERO_COPY, mapping.copy(), type.name());
      assertEquals(
          mapping.format(),
          format(
              (ArrowType.Timestamp)
                  ArrowStreams.arrowField(ArrowCData.Schema.of(mapping.format(), "t")).getType()),
          type.name());
      assertEquals(type.arrowFormat().format(), mapping.format(), "the contract's format");
      formats.add(mapping.format());
    }
    assertEquals(List.of("tsu:", "tss:", "tsm:", "tsn:", "tsu:UTC"), formats);
  }

  /** Delta scenario "Timestamps without a copy". */
  @Test
  void timestampsExportAsViewsOfTheBatchValues() throws IOException {
    List<Object[]> columns = new ArrayList<>();
    for (int c = 0; c < TYPES.size(); c++) {
      columns.add(VALUES.clone());
    }
    List<ResultBatch> batches = ResultBatches.of(NAMES, TYPES, List.of(columns), holder);
    ResultBatch.Published published = batches.getFirst().publish();
    long[] addresses = new long[TYPES.size()];
    for (int c = 0; c < addresses.length; c++) {
      addresses[c] = published.columns().get(c).values().segment().address();
    }
    for (PublicationRetain retain : published.retains()) {
      retain.close();
    }
    long copiesBefore = holder.governor().metrics().snapshot().totalCopiedBytes();
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(NAMES, ArrowExportTest.complete(TYPES), batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        List<String> formats = new ArrayList<>();
        for (Field field : root.getSchema().getFields()) {
          formats.add(format(field.getType()));
        }
        assertEquals(List.of("tsu:", "tss:", "tsm:", "tsn:", "tsu:UTC"), formats);
        assertEquals(NAMES, root.getSchema().getFields().stream().map(Field::getName).toList());
        assertTrue(reader.loadNextBatch());
        for (int c = 0; c < TYPES.size(); c++) {
          TimeStampVector vector = (TimeStampVector) root.getVector(c);
          assertEquals(addresses[c], vector.getDataBuffer().memoryAddress(), NAMES.get(c));
          assertEquals(VALUES.length, vector.getValueCount());
          for (int i = 0; i < VALUES.length; i++) {
            if (VALUES[i] == null) {
              assertTrue(vector.isNull(i), NAMES.get(c) + " row " + i);
            } else {
              assertEquals((long) VALUES[i], vector.get(i), NAMES.get(c) + " row " + i);
            }
          }
        }
        assertFalse(reader.loadNextBatch());
      }
    }
    assertEquals(0, memory.status().exportCopiedBytes());
    assertEquals(copiesBefore, holder.governor().metrics().snapshot().totalCopiedBytes());
  }

  @Test
  void aBatchReadsTimestampsBackAsCountsAndJavaTime() {
    List<Object[]> columns =
        List.of(
            new Long[] {-1L, Long.MIN_VALUE},
            new Long[] {1_577_836_800L, Long.MAX_VALUE},
            new Long[] {-1L, 1_577_836_800_123L},
            new Long[] {-1L, Long.MIN_VALUE},
            new Long[] {0L, -1L});
    List<ResultBatch> batches = ResultBatches.of(NAMES, TYPES, List.of(columns), holder);
    try (ResultBatch batch = batches.getFirst()) {
      assertEquals(Long.MAX_VALUE, batch.getLong(1, 1));
      assertEquals(LocalDateTime.parse("1969-12-31T23:59:59.999999"), batch.getLocalDateTime(0, 0));
      assertEquals(
          LocalDateTime.parse("-290308-12-21T19:59:05.224192"), batch.getLocalDateTime(1, 0));
      assertEquals(LocalDateTime.parse("2020-01-01T00:00:00"), batch.getLocalDateTime(0, 1));
      assertThrows(DateTimeException.class, () -> batch.getLocalDateTime(1, 1));
      assertEquals(LocalDateTime.parse("1969-12-31T23:59:59.999"), batch.getLocalDateTime(0, 2));
      assertEquals(LocalDateTime.parse("2020-01-01T00:00:00.123"), batch.getLocalDateTime(1, 2));
      assertEquals(
          LocalDateTime.parse("1969-12-31T23:59:59.999999999"), batch.getLocalDateTime(0, 3));
      assertEquals(
          LocalDateTime.parse("1677-09-21T00:12:43.145224192"), batch.getLocalDateTime(1, 3));
      assertEquals(Instant.EPOCH, batch.getInstant(0, 4));
      assertEquals(Instant.parse("1969-12-31T23:59:59.999999Z"), batch.getInstant(1, 4));
      assertThrows(IllegalStateException.class, () -> batch.getInstant(0, 0));
      assertThrows(IllegalStateException.class, () -> batch.getLocalDateTime(0, 4));
    } finally {
      holder.release();
    }
  }

  /** Contract-surface delta scenario "Timestamp leaves in nested shapes", export part. */
  @Test
  void nestedTimestampLeavesExportWithTheirUnitsWithoutACopy() throws IOException {
    List<String> names = List.of("list", "array", "struct", "map");
    List<LogicalType> types =
        List.of(
            LogicalType.list(LogicalType.of(LogicalTypeId.TIMESTAMP)),
            LogicalType.array(LogicalType.of(LogicalTypeId.TIMESTAMP_NS), 2),
            LogicalType.struct(
                List.of(
                    new StructField("a", LogicalType.of(LogicalTypeId.TIMESTAMP_TZ)),
                    new StructField("b", LogicalType.of(LogicalTypeId.TIMESTAMP_SEC)))),
            LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.TIMESTAMP_MS)));
    List<Object[]> columns =
        List.of(
            new Object[] {
              NestedTestValues.list(-1L, null, Long.MAX_VALUE), null, NestedTestValues.list()
            },
            new Object[] {
              NestedTestValues.list(Long.MIN_VALUE, 1500L), NestedTestValues.list(null, 0L), null
            },
            new Object[] {
              NestedTestValues.struct(0L, -1L), null, NestedTestValues.struct(null, Long.MIN_VALUE)
            },
            new Object[] {
              NestedTestValues.list(NestedTestValues.struct("k", 1_577_836_800_123L)),
              Arrays.asList(new Object[] {NestedTestValues.struct("n", null)}),
              null
            });
    List<ResultBatch> batches = ResultBatches.ofTypes(names, types, List.of(columns), holder);
    try (BufferAllocator consumer = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      export(stream(names, types, batches), stream);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        List<Field> fields = root.getSchema().getFields();
        assertEquals("tsu:", format(fields.get(0).getChildren().getFirst().getType()));
        assertEquals("tsn:", format(fields.get(1).getChildren().getFirst().getType()));
        assertEquals("tsu:UTC", format(fields.get(2).getChildren().get(0).getType()));
        assertEquals("tss:", format(fields.get(2).getChildren().get(1).getType()));
        Field entries = fields.get(3).getChildren().getFirst();
        assertEquals("tsm:", format(entries.getChildren().get(1).getType()));
        assertTrue(reader.loadNextBatch());

        ListVector list = (ListVector) root.getVector(0);
        assertEquals(Arrays.asList(-1L, null, Long.MAX_VALUE), counts(list.getDataVector(), 0, 3));
        assertTrue(list.isNull(1));
        assertEquals(List.of(), counts(list.getDataVector(), 3, 3));

        FixedSizeListVector array = (FixedSizeListVector) root.getVector(1);
        assertEquals(
            Arrays.asList(Long.MIN_VALUE, 1500L, null, 0L), counts(array.getDataVector(), 0, 4));
        assertTrue(array.isNull(2));

        StructVector struct = (StructVector) root.getVector(2);
        assertEquals(Arrays.asList(0L, null, null), counts(struct.getChild("a"), 0, 3));
        assertEquals(Arrays.asList(-1L, null, Long.MIN_VALUE), counts(struct.getChild("b"), 0, 3));
        assertTrue(struct.isNull(1));

        MapVector map = (MapVector) root.getVector(3);
        StructVector entryValues = (StructVector) map.getDataVector();
        assertEquals(
            Arrays.asList(1_577_836_800_123L, null), counts(entryValues.getChild("VALUE"), 0, 2));
        assertTrue(map.isNull(2));
        assertFalse(reader.loadNextBatch());
      }
    }
    assertEquals(0, memory.status().exportCopiedBytes(), "nested timestamps cross without a copy");
  }

  /** The raw counts of {@code vector}'s rows {@code [from, to)}, null for a null value. */
  private static List<Long> counts(FieldVector vector, int from, int to) {
    List<Long> out = new ArrayList<>();
    for (int i = from; i < to; i++) {
      out.add(vector.isNull(i) ? null : ((TimeStampVector) vector).get(i));
    }
    return out;
  }
}
