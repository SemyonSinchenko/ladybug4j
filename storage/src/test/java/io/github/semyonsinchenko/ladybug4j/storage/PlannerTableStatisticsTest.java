package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Node-table planner statistics of the optimizer fixture: cardinalities and HyperLogLog
 * distinct-value estimates equal the native oracle's, malformed statistics fail naming the table
 * and column, and primary-key availability is reported without loading or rebuilding an index.
 */
class PlannerTableStatisticsTest {

  private MemoryScope scope;
  private MemoryGovernor governor;
  private OptimizerFixtures.Opened opened;

  @BeforeEach
  void open() {
    scope = MemoryScope.create("planner-statistics", ScopeRole.QUERY);
    governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    opened = OptimizerFixtures.open(governor, scope, IndexCapabilities.defaults());
  }

  @AfterEach
  void close() {
    opened.close();
    scope.close();
  }

  @SuppressWarnings("unchecked")
  @Test
  void cardinalitiesAndDistinctValuesMatchTheNativeOracle() {
    Map<String, Object> nodeTables =
        OptimizerFixtures.object(OptimizerFixtures.manifest(), "database", "nodeTables");
    assertEquals(nodeTables.keySet(), opened.nodeTables().keySet());
    for (Map.Entry<String, NodeTable> entry : opened.nodeTables().entrySet()) {
      Map<String, Object> expected = (Map<String, Object>) nodeTables.get(entry.getKey());
      NodeTable table = entry.getValue();
      PlannerTableStatistics.NodeStatistics stats =
          PlannerTableStatistics.node(table, opened.nodeStorage().get(entry.getKey()));
      assertEquals(OptimizerFixtures.longValue(expected, "rows"), stats.cardinality());
      assertEquals(table.cardinality(), stats.cardinality());
      Map<String, Object> distinct = (Map<String, Object>) expected.get("distinctValues");
      assertEquals(distinct.size(), stats.distinctValues().size(), entry.getKey());
      for (int columnId = 0; columnId < table.columnCount(); columnId++) {
        String column = table.columnName(columnId);
        assertEquals(
            OptionalLong.of(OptimizerFixtures.longValue(distinct, column)),
            stats.distinctValues().get(columnId),
            entry.getKey() + "." + column);
      }
    }
  }

  @Test
  void aColumnWithoutHyperLogLogReportsNoEstimate() {
    StorageMetadata.NodeTableStorage storage = opened.nodeStorage().get("Tag");
    List<byte[]> registers = new ArrayList<>(storage.stats().hyperLogLogs());
    registers.set(1, null);
    PlannerTableStatistics.NodeStatistics stats =
        PlannerTableStatistics.node(
            opened.nodeTables().get("Tag"), withRegisters(storage, registers));
    assertEquals(OptionalLong.empty(), stats.distinctValues().get(1));
    assertTrue(stats.distinctValues().get(0).isPresent());
  }

  @Test
  void corruptRegistersFailNamingTheTableAndColumn() {
    StorageMetadata.NodeTableStorage storage = opened.nodeStorage().get("Person");
    NodeTable person = opened.nodeTables().get("Person");

    List<byte[]> shortArray = new ArrayList<>(storage.stats().hyperLogLogs());
    shortArray.set(2, new byte[HyperLogLog.REGISTER_COUNT - 1]);
    FormatException length =
        assertThrows(
            FormatException.class,
            () -> PlannerTableStatistics.node(person, withRegisters(storage, shortArray)));
    assertTrue(length.getMessage().contains("Person." + person.columnName(2)), length.getMessage());

    List<byte[]> outOfRange = new ArrayList<>(storage.stats().hyperLogLogs());
    byte[] registers = outOfRange.get(1).clone();
    registers[7] = (byte) (HyperLogLog.Q + 2);
    outOfRange.set(1, registers);
    FormatException range =
        assertThrows(
            FormatException.class,
            () -> PlannerTableStatistics.node(person, withRegisters(storage, outOfRange)));
    assertTrue(range.getMessage().contains("Person." + person.columnName(1)), range.getMessage());
    assertTrue(range.getMessage().contains("register 7"), range.getMessage());

    List<byte[]> missingColumn = new ArrayList<>(storage.stats().hyperLogLogs());
    missingColumn.removeLast();
    FormatException columns =
        assertThrows(
            FormatException.class,
            () -> PlannerTableStatistics.node(person, withRegisters(storage, missingColumn)));
    assertEquals(
        storage.stats().sourceLocation()
            + ": Person: statistics declare "
            + (person.columnCount() - 1)
            + " columns, the table stores "
            + person.columnCount()
            + "; column "
            + person.columnName(person.columnCount() - 1)
            + " has no statistics",
        columns.getMessage());

    List<byte[]> extraColumn = new ArrayList<>(storage.stats().hyperLogLogs());
    extraColumn.add(extraColumn.getLast());
    FormatException extra =
        assertThrows(
            FormatException.class,
            () -> PlannerTableStatistics.node(person, withRegisters(storage, extraColumn)));
    assertTrue(
        extra
            .getMessage()
            .endsWith("statistics column " + person.columnCount() + " has no stored column"),
        extra.getMessage());
  }

  @Test
  void hyperLogLogEdgeCases() {
    assertEquals(0, HyperLogLog.estimate(new byte[HyperLogLog.REGISTER_COUNT], "T", "c"));
    byte[] saturated = new byte[HyperLogLog.REGISTER_COUNT];
    java.util.Arrays.fill(saturated, (byte) (HyperLogLog.Q + 1));
    assertEquals(Long.MAX_VALUE, HyperLogLog.estimate(saturated, "T", "c"));
    FormatException missing =
        assertThrows(FormatException.class, () -> HyperLogLog.estimate(null, "T", "c"));
    assertTrue(missing.getMessage().startsWith("T.c:"), missing.getMessage());
  }

  @Test
  void primaryKeyAvailabilityNeverLoadsAnIndex() {
    for (NodeTable table : opened.nodeTables().values()) {
      PlannerTableStatistics.PrimaryKeyAvailability availability =
          PlannerTableStatistics.primaryKey(table);
      assertEquals(IndexAccessMode.NATIVE, availability.mode(), table.tableName());
      for (IndexDescriptor descriptor : table.indexDescriptors()) {
        assertEquals(IndexAccessMode.SCAN, descriptor.effectiveMode(), "not loaded yet");
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void aRebuildableUnbuiltIndexReportsRebuiltWithoutReservingMemory() {
    MemoryGovernor rebuildGovernor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope rebuildScope = MemoryScope.create("rebuild-gate", ScopeRole.QUERY);
        OptimizerFixtures.Opened gated =
            OptimizerFixtures.open(
                rebuildGovernor, rebuildScope, new IndexCapabilities(false, false))) {
      NodeTable person = gated.nodeTables().get("Person");
      PlannerTableStatistics.PrimaryKeyAvailability availability =
          PlannerTableStatistics.primaryKey(person);
      assertEquals(IndexAccessMode.REBUILT, availability.mode());
      assertFalse(availability.reason().isEmpty());
      assertEquals(0, rebuildGovernor.outstandingBytes());
      assertEquals(IndexAccessMode.SCAN, person.indexDescriptors().getFirst().effectiveMode());
    }
  }

  @Test
  void aTableWithoutIndexDescriptorsReportsScanWithAReason() {
    NodeTable bare =
        NodeTable.open(
            opened.catalog().tableByName("Tag"), opened.nodeStorage().get("Tag"), opened.cache());
    PlannerTableStatistics.PrimaryKeyAvailability availability =
        PlannerTableStatistics.primaryKey(bare);
    assertEquals(IndexAccessMode.SCAN, availability.mode());
    assertTrue(availability.reason().contains("Tag"), availability.reason());
  }

  private static StorageMetadata.NodeTableStorage withRegisters(
      StorageMetadata.NodeTableStorage storage, List<byte[]> registers) {
    StorageMetadata.TableStatsMetadata stats = storage.stats();
    // One range per register slot: a dropped column drops its range too.
    List<StorageMetadata.ColumnRange> ranges =
        new ArrayList<>(stats.ranges().subList(0, Math.min(registers.size(), stats.columnCount())));
    while (ranges.size() < registers.size()) {
      ranges.add(null);
    }
    return new StorageMetadata.NodeTableStorage(
        storage.tableId(),
        storage.nodeGroups(),
        new StorageMetadata.TableStatsMetadata(
            stats.cardinality(), registers, ranges, stats.sourceLocation()),
        storage.indexes(),
        storage.sourceLocation());
  }
}
