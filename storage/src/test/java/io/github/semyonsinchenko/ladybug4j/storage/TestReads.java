package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.List;
import java.util.Map;

/**
 * Test-side read entry points: acquires a fresh read snapshot per call and opens node scans under
 * one generous shared governor and test-run scope. Tests that assert memory accounting or leak
 * reports pass their own governor and scope to the production API instead.
 */
final class TestReads {

  static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 34, new MemoryMetrics());

  static final MemoryScope SCOPE = MemoryScope.create("storage-test-reads", ScopeRole.QUERY);

  private TestReads() {}

  static ReadSnapshot snapshot(NodeTable table) {
    return table.file().acquireReadSnapshot();
  }

  static ReadSnapshot snapshot(RelTable table) {
    return table.file().acquireReadSnapshot();
  }

  static NodeTableScanState scan(NodeTable table, List<Integer> columnIds) {
    return table.scan(snapshot(table), columnIds, GOVERNOR, SCOPE);
  }

  static NodeTableScanState scan(
      NodeTable table,
      List<Integer> columnIds,
      Map<Integer, ColumnPredicateSet> predicates,
      SemiMask semiMask) {
    return table.scan(snapshot(table), columnIds, predicates, semiMask, null, GOVERNOR, SCOPE);
  }

  static NodeTableScanState scan(
      NodeTable table, List<Integer> columnIds, SemiMask semiMask, ScanRowFilter rowFilter) {
    return table.scan(snapshot(table), columnIds, Map.of(), semiMask, rowFilter, GOVERNOR, SCOPE);
  }
}
