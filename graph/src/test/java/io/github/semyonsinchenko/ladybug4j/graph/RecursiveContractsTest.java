package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.graph.FrontierRuntimeTest.graph;
import static io.github.semyonsinchenko.ladybug4j.graph.FrontierRuntimeTest.policy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.List;
import org.junit.jupiter.api.Test;

class RecursiveContractsTest {
  void rejects(String field, Runnable body) {
    assertTrue(
        assertThrows(IllegalArgumentException.class, body::run).getMessage().contains(field));
  }

  @Test
  void policiesValidateBeforeRuntimeAllocation() {
    rejects("maxLevel", () -> policy(Activation.WALK, false, -1, 1000));
    rejects("maxLevel", () -> policy(Activation.WALK, false, Integer.MAX_VALUE, 1000));
    rejects("sparseThreshold", () -> policy(Activation.WALK, false, 2, -1));
    var slot = new RecursiveRun.StateSlot(SlotSource.CARRY, SlotCombine.MIN, 0);
    rejects(
        "stateSlots", () -> policy(Activation.WALK, false, 2, 1000, slot, slot, slot, slot, slot));
    rejects(
        "edgeColumn", () -> new RecursiveRun.StateSlot(SlotSource.EDGE_COLUMN, SlotCombine.MIN, 0));
    rejects("maxOffset", () -> new RecursiveGraph.NodeExtent(0, -2));
    rejects("maxOffset", () -> new RecursiveGraph.NodeExtent(0, Long.MAX_VALUE));
    rejects("tableId", () -> new RecursiveGraph.NodeExtent(-1, 0));
  }

  @Test
  void graphValidatesStepIndexesAndProjection() {
    try (var tables = graph(2).build()) {
      var table = tables.relTable("E");
      var nodes = List.of(new RecursiveGraph.NodeExtent(0, 1));
      rejects(
          "sourceTable",
          () ->
              new RecursiveGraph(
                  nodes,
                  List.of(
                      new RecursiveGraph.RelStep(
                          table, List.of(RelDirection.FWD), 1, 0, List.of(0)))));
      rejects(
          "targetTable",
          () ->
              new RecursiveGraph(
                  nodes,
                  List.of(
                      new RecursiveGraph.RelStep(
                          table, List.of(RelDirection.FWD), 0, -1, List.of(0)))));
      rejects(
          "columns",
          () -> new RecursiveGraph.RelStep(table, List.of(RelDirection.FWD), 0, 0, List.of(2)));
      rejects(
          "columns",
          () -> new RecursiveGraph.RelStep(table, List.of(RelDirection.FWD), 0, 0, List.of(0, 0)));
      rejects(
          "columns",
          () -> new RecursiveGraph.RelStep(table, List.of(RelDirection.FWD), 0, 0, List.of(0, 99)));
      rejects("directions", () -> new RecursiveGraph.RelStep(table, List.of(), 0, 0, List.of(0)));
    }
  }
}
