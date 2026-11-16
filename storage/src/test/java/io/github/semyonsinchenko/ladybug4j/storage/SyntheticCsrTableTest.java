package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The synthetic CSR builder must open through the production catalog/metadata/relationship readers
 * and reproduce the native fixture's column layout, stored directions, degrees, and adjacency.
 */
class SyntheticCsrTableTest {

  @Test
  void syntheticBulkGraphOpensWithNativeBulkrelFacts(@TempDir Path tempDir) {
    long[][] fwd = new long[NativeFormat.NODE_GROUP_SIZE + 8][];
    fwd[0] = new long[] {1};
    fwd[1023] = new long[] {2};
    fwd[NativeFormat.NODE_GROUP_SIZE] = new long[] {3};
    fwd[NativeFormat.NODE_GROUP_SIZE + 3] = new long[] {4};
    fwd[NativeFormat.NODE_GROUP_SIZE + 7] = new long[] {0};
    long[][] bwd = new long[NativeFormat.NODE_GROUP_SIZE + 8][];
    bwd[0] = new long[] {NativeFormat.NODE_GROUP_SIZE + 7};
    bwd[1] = new long[] {0};
    bwd[2] = new long[] {1023};
    bwd[3] = new long[] {NativeFormat.NODE_GROUP_SIZE};
    bwd[4] = new long[] {NativeFormat.NODE_GROUP_SIZE + 3};

    try (SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("bulkrel", 7, 2, 2)
                .direction(RelDirection.FWD, fwd)
                .direction(RelDirection.BWD, bwd)
                .int64Property("w")
                .nextRelOffset(5)
                .build(tempDir);
        CsrFixtures.Opened nativeOpened = CsrFixtures.open("csr-scan-db", "bulkrel")) {
      RelGroup group = built.open();
      RelTable table = group.tables().get(0);
      RelTable nativeTable = nativeOpened.table();

      assertEquals("bulkrel", table.tableName());
      assertEquals(nativeTable.columnCount(), table.columnCount());
      assertEquals(
          VectorLayout.internalId(), Column.layoutOf(table.columnType(0), "bulkrel", 0, "NBR_ID"));
      for (int column = 0; column < table.columnCount(); column++) {
        assertEquals(nativeTable.columnName(column), table.columnName(column));
        if (column > 0) {
          assertEquals(nativeTable.columnType(column), table.columnType(column));
        }
      }
      assertEquals(nativeTable.storedDirections(), table.storedDirections());

      for (long node :
          new long[] {
            0,
            1,
            2,
            3,
            4,
            1023,
            NativeFormat.NODE_GROUP_SIZE,
            NativeFormat.NODE_GROUP_SIZE + 3,
            NativeFormat.NODE_GROUP_SIZE + 7
          }) {
        assertEquals(
            nativeTable.degree(
                TestReads.snapshot(nativeTable), TestReads.GOVERNOR, RelDirection.FWD, node),
            table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, node));
        assertEquals(
            nativeTable.degree(
                TestReads.snapshot(nativeTable), TestReads.GOVERNOR, RelDirection.BWD, node),
            table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, node));
      }
      assertEquals(
          5,
          table.count(
              TestReads.snapshot(table),
              TestReads.GOVERNOR,
              RelDirection.FWD,
              0,
              NativeFormat.NODE_GROUP_SIZE + 8));
      assertEquals(
          5,
          table.count(
              TestReads.snapshot(table),
              TestReads.GOVERNOR,
              RelDirection.BWD,
              0,
              NativeFormat.NODE_GROUP_SIZE + 8));

      assertEquals(
          neighbors(expand(nativeTable, RelDirection.FWD, NativeFormat.NODE_GROUP_SIZE + 7)),
          neighbors(expand(table, RelDirection.FWD, NativeFormat.NODE_GROUP_SIZE + 7)));
      assertEquals(
          relationships(expand(nativeTable, RelDirection.FWD, NativeFormat.NODE_GROUP_SIZE + 7)),
          relationships(expand(table, RelDirection.FWD, NativeFormat.NODE_GROUP_SIZE + 7)));
      assertEquals(
          neighbors(expand(nativeTable, RelDirection.BWD, 0)),
          neighbors(expand(table, RelDirection.BWD, 0)));
    }
  }

  @Test
  void emptyGroupsAndGapRowsYieldZeroChildren(@TempDir Path tempDir) {
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("emptyrel", 9, 2, 2)
            .rows(4, 4)
            .direction(RelDirection.FWD, new long[4][])
            .gaps(RelDirection.FWD, 3)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      for (int node = 0; node < 4; node++) {
        assertEquals(
            0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, node));
      }
      assertEquals(
          0, table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0, 4));
      assertEquals(0, expand(table, RelDirection.FWD, 0).size());
    }
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("no-checkpoint", 10, 2, 2)
            .rows(4, 4)
            .direction(RelDirection.FWD, new long[4][])
            .emptyGroups()
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      assertEquals(
          0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertEquals(0, expand(table, RelDirection.FWD, 0).size());
    }
  }

  @Test
  void zeroRelationshipRowsYieldZeroDegreeAndNoChildren(@TempDir Path tempDir) {
    long[][] fwd = new long[4][];
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("zero-rows", 19, 2, 2)
            .rows(4, 4)
            .direction(RelDirection.FWD, fwd)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      assertEquals(
          0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertEquals(
          0, table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0, 4));
      assertEquals(0, expand(table, RelDirection.FWD, 0).size());
    }
  }

  @Test
  void declaredStatisticsDoNotOverrideHeaderGeometry(@TempDir Path tempDir) {
    long[][] fwd = new long[2][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("stats-lie", 20, 2, 2)
            .rows(2, 2)
            .direction(RelDirection.FWD, fwd)
            .statsCardinality(99)
            .nextRelOffset(2)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertEquals(
          1, table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0, 2));
      assertEquals(1, expand(table, RelDirection.FWD, 0).size());
    }
  }

  @Test
  void persistedDirectionVariantsAreHonored(@TempDir Path tempDir) {
    long[][] fwd = new long[2][];
    fwd[0] = new long[] {1};
    long[][] bwd = new long[2][];
    bwd[1] = new long[] {0};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("fwd_only", 11, 2, 2)
            .direction(RelDirection.FWD, fwd)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      assertEquals(List.of(RelDirection.FWD), table.storedDirections());
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertThrows(
          UnsupportedFeatureException.class,
          () ->
              table.scan(
                  TestReads.snapshot(table),
                  RelDirection.BWD,
                  List.of(0, 1),
                  null,
                  null,
                  null,
                  null));
    }
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("bwd_only", 12, 2, 2)
            .direction(RelDirection.BWD, bwd)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      assertEquals(List.of(RelDirection.BWD), table.storedDirections());
      assertEquals(
          1, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.BWD, 1));
      assertThrows(
          UnsupportedFeatureException.class,
          () ->
              table.scan(
                  TestReads.snapshot(table),
                  RelDirection.FWD,
                  List.of(0, 1),
                  null,
                  null,
                  null,
                  null));
    }
  }

  @Test
  void versionRecordsHideDataRowsButKeepTheListOrder(@TempDir Path tempDir) {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1, 2, 3};
    try (MemoryScope scope = MemoryScope.create("synthetic-csr-versions", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("hidden", 13, 2, 2)
                .direction(RelDirection.FWD, fwd)
                .hideRows(RelDirection.FWD, 1)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      assertEquals(
          2, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      List<long[]> children = expand(table, RelDirection.FWD, 0, governor, scope);
      assertEquals(2, children.size());
      assertEquals(1, children.get(0)[0]);
      assertEquals(3, children.get(1)[0]);
    }
  }

  @Test
  void supportedHeaderAndDataCodecsDecode(@TempDir Path tempDir) {
    long[][] fwd = new long[2][];
    fwd[0] = new long[] {1, 2};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("bitpacked", 14, 2, 2)
            .direction(RelDirection.FWD, fwd)
            .headerCodec(SyntheticCsrTable.CodecKind.INTEGER_BITPACKING)
            .dataCodec(SyntheticCsrTable.CodecKind.INTEGER_BITPACKING)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      assertEquals(
          2, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertEquals(
          0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 1));
      assertEquals(2, expand(table, RelDirection.FWD, 0).size());
    }
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("constant", 15, 2, 2)
            .direction(RelDirection.FWD, new long[2][])
            .headerCodec(SyntheticCsrTable.CodecKind.CONSTANT)
            .build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      assertEquals(
          0, table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertEquals(0, expand(table, RelDirection.FWD, 0).size());
    }
  }

  @Test
  void rangeCountMatchesExpandedChildrenWithAndWithoutMask(@TempDir Path tempDir) {
    long[][] fwd = new long[4][];
    fwd[0] = new long[] {1, 2};
    fwd[1] = new long[] {3};
    fwd[2] = new long[0];
    fwd[3] = new long[] {0, 1};
    try (MemoryScope scope = MemoryScope.create("synthetic-count", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("count", 16, 2, 4)
                .rows(4, 4)
                .direction(RelDirection.FWD, fwd)
                .nextRelOffset(5)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      long expanded = 0;
      for (int node = 0; node < 4; node++) {
        expanded += expand(table, RelDirection.FWD, node, governor, scope).size();
      }
      assertEquals(
          expanded,
          table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0, 4));

      SemiMask mask = TestSemiMasks.create(4);
      mask.mask(1);
      mask.enable();
      long masked = 0;
      for (int node = 0; node < 4; node++) {
        masked += expand(table, RelDirection.FWD, node, governor, scope, mask).size();
      }
      assertEquals(
          masked,
          table.count(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0, 4, mask));
    }
  }

  @Test
  void nullRelationshipPropertyIsPreserved(@TempDir Path tempDir) {
    long[][] fwd = new long[2][];
    fwd[0] = new long[] {1};
    fwd[1] = new long[] {2};
    try (MemoryScope scope = MemoryScope.create("synthetic-null-property", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("null-property", 17, 2, 3)
                .rows(2, 3)
                .direction(RelDirection.FWD, fwd)
                .property("note", SyntheticScanTable.INT64_TYPE)
                .propertyNull(0)
                .nextRelOffset(2)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(1);
        ids.setId(0, new InternalId(table.srcTableId(), 0));
        out.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            2,
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, true), out.capacity(), out.state(), governor, scope));
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1, 2), governor, scope)) {
          scan.init(ids);
          assertEquals(1, scan.next(out));
          assertTrue(out.vector(2).isNull(0));
        }
      } finally {
        bound.close();
        out.close();
      }
    }
  }

  @Test
  void booleanRelationshipPropertyDecodes(@TempDir Path tempDir) {
    long[][] fwd = new long[2][];
    fwd[0] = new long[] {1};
    fwd[1] = new long[] {2};
    try (MemoryScope scope = MemoryScope.create("synthetic-boolean-property", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("boolean-property", 21, 2, 3)
                .rows(2, 3)
                .direction(RelDirection.FWD, fwd)
                .property("flag", SyntheticScanTable.BOOL_TYPE)
                .nextRelOffset(2)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(2);
        ids.setId(0, new InternalId(table.srcTableId(), 0));
        ids.setId(1, new InternalId(table.srcTableId(), 1));
        out.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            2,
            ValueVector.allocate(
                VectorLayout.booleanLayout(true), out.capacity(), out.state(), governor, scope));
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1, 2), governor, scope)) {
          scan.init(ids);
          assertEquals(2, scan.next(out));
          assertFalse(out.vector(2).getBoolean(0));
          assertTrue(out.vector(2).getBoolean(1));
        }
      } finally {
        bound.close();
        out.close();
      }
    }
  }

  @Test
  void nullStringPropertyIsPreservedWithoutDictionaryLookup(@TempDir Path tempDir) {
    long[][] fwd = new long[2][];
    fwd[0] = new long[] {1};
    fwd[1] = new long[] {2};
    try (MemoryScope scope = MemoryScope.create("synthetic-null-string", ScopeRole.QUERY);
        SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("null-string", 18, 2, 3)
                .rows(2, 3)
                .direction(RelDirection.FWD, fwd)
                .property("note", SyntheticScanTable.STRING_TYPE)
                .propertyNull(0)
                .nextRelOffset(2)
                .build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(2);
        ids.setId(0, new InternalId(table.srcTableId(), 0));
        ids.setId(1, new InternalId(table.srcTableId(), 1));
        out.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            2,
            ValueVector.allocate(
                VectorLayout.utf8(true), out.capacity(), out.state(), governor, scope));
        try (RelTableScanState scan =
            table.scan(
                TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1, 2), governor, scope)) {
          scan.init(ids);
          assertEquals(2, scan.next(out));
          assertTrue(out.vector(2).isNull(0));
          assertEquals(0, out.vector(2).utf8Length(0));
          assertFalse(out.vector(2).isNull(1));
          assertEquals(
              "s1",
              new String(
                  out.vector(2).utf8Bytes(1).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE),
                  java.nio.charset.StandardCharsets.UTF_8));
        }
      } finally {
        bound.close();
        out.close();
      }
    }
  }

  private static List<long[]> expand(RelTable table, RelDirection direction, long node) {
    try (MemoryScope scope = MemoryScope.create("synthetic-expand", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      return expand(table, direction, node, governor, scope);
    }
  }

  private static List<long[]> expand(
      RelTable table,
      RelDirection direction,
      long node,
      MemoryGovernor governor,
      MemoryScope scope) {
    return expand(table, direction, node, governor, scope, null);
  }

  private static List<long[]> expand(
      RelTable table,
      RelDirection direction,
      long node,
      MemoryGovernor governor,
      MemoryScope scope,
      SemiMask mask) {
    DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    try {
      ValueVector ids =
          ValueVector.allocate(
              VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
      bound.setVector(0, ids);
      bound.reset(1);
      ids.setId(0, new InternalId(table.srcTableId(), node));
      out.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
      out.setVector(
          1,
          ValueVector.allocate(
              VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
      try (RelTableScanState scan =
          table.scan(
              TestReads.snapshot(table), direction, List.of(0, 1), mask, null, governor, scope)) {
        scan.init(ids);
        List<long[]> children = new ArrayList<>();
        while (true) {
          int count = scan.next(out);
          if (count < 0) {
            break;
          }
          for (int row = 0; row < count; row++) {
            InternalId neighbor = out.vector(0).getId(row);
            InternalId relationship = out.vector(1).getId(row);
            long neighborTableId =
                direction == RelDirection.FWD ? table.dstTableId() : table.srcTableId();
            assertEquals(neighborTableId, neighbor.tableId());
            assertEquals(table.relTableId(), relationship.tableId());
            children.add(new long[] {neighbor.offset(), relationship.offset()});
          }
        }
        return children;
      }
    } finally {
      bound.close();
      out.close();
    }
  }

  private static List<Long> neighbors(List<long[]> children) {
    List<Long> out = new ArrayList<>();
    for (long[] child : children) {
      out.add(child[0]);
    }
    return out;
  }

  private static List<Long> relationships(List<long[]> children) {
    List<Long> out = new ArrayList<>();
    for (long[] child : children) {
      out.add(child[1]);
    }
    return out;
  }
}
