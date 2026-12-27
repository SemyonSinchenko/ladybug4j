package io.github.semyonsinchenko.ladybug4j.graph;

import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.List;
import java.util.Objects;

/**
 * Immutable topology metadata ({@code IMMUTABLE_PLAN}). Table sources are borrowed for the
 * execution; scans belong to the runtime.
 */
public record RecursiveGraph(List<NodeExtent> nodes, List<RelStep> steps) {
  public RecursiveGraph {
    nodes = List.copyOf(nodes);
    steps = List.copyOf(steps);
    for (int i = 0; i < nodes.size(); i++) {
      for (int j = 0; j < i; j++) {
        if (nodes.get(i).tableId() == nodes.get(j).tableId())
          throw new IllegalArgumentException("nodes: duplicate tableId");
      }
    }
    for (RelStep step : steps) {
      if (step.sourceTable() < 0 || step.sourceTable() >= nodes.size())
        throw new IllegalArgumentException("sourceTable");
      if (step.targetTable() < 0 || step.targetTable() >= nodes.size())
        throw new IllegalArgumentException("targetTable");
      if (nodes.get(step.sourceTable()).tableId() != step.table().srcTableId())
        throw new IllegalArgumentException("sourceTable: tableId mismatch");
      if (nodes.get(step.targetTable()).tableId() != step.table().dstTableId())
        throw new IllegalArgumentException("targetTable: tableId mismatch");
    }
  }

  /**
   * Immutable extent; -1 is an empty node table. Offsets are dense address space, not a visibility
   * claim.
   */
  public record NodeExtent(long tableId, long maxOffset) {
    public NodeExtent {
      if (tableId < 0) throw new IllegalArgumentException("tableId");
      if (maxOffset < -1 || maxOffset == Long.MAX_VALUE)
        throw new IllegalArgumentException("maxOffset");
      try {
        Math.multiplyExact(maxOffset + 1, Long.BYTES);
      } catch (ArithmeticException overflow) {
        throw new IllegalArgumentException("maxOffset: extent bytes overflow", overflow);
      }
    }
  }

  /**
   * Immutable scan description. Source and target indexes name the table's forward endpoints;
   * directions may include both. Column 0 is placed first; other projected columns retain their
   * order.
   */
  public record RelStep(
      RelTableSource table,
      List<RelDirection> directions,
      int sourceTable,
      int targetTable,
      List<Integer> columns) {
    public RelStep {
      Objects.requireNonNull(table, "table");
      directions = List.copyOf(directions);
      columns = List.copyOf(columns);
      if (directions.isEmpty()
          || directions.size() > 2
          || (directions.size() == 2 && directions.get(0) == directions.get(1)))
        throw new IllegalArgumentException("directions");
      if (!columns.contains(0))
        throw new IllegalArgumentException("columns: column 0 must be present");
      for (int i = 0; i < columns.size(); i++) {
        if (columns.get(i) < 0 || columns.get(i) >= table.columnCount())
          throw new IllegalArgumentException("columns");
        for (int j = 0; j < i; j++)
          if (columns.get(i).equals(columns.get(j)))
            throw new IllegalArgumentException("columns: duplicate");
      }
      if (columns.getFirst() != 0) {
        java.util.ArrayList<Integer> ordered = new java.util.ArrayList<>(columns.size());
        ordered.add(0);
        for (int column : columns) if (column != 0) ordered.add(column);
        columns = List.copyOf(ordered);
      }
    }

    /** The gathered parent-state column following this step's projected columns. */
    public int stateColumn(int slot) {
      if (slot < 0 || slot >= 4) throw new IllegalArgumentException("slot");
      return columns.size() + slot;
    }
  }
}
