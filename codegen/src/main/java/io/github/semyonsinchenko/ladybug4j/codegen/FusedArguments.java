package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.KeyHashSchema;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The fused arguments of one region and the aggregate sink it feeds: the sink's update, and per
 * aggregate the region node whose value is its argument, which the update evaluates per row instead
 * of the region writing it. The region's partition leaves the fused nodes out of its runs and the
 * fused writes unwritten.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 *
 * @param sinkId the aggregate sink's operator ID
 * @param update the sink's update, over every aggregate
 * @param roots per aggregate, the node its argument is, or -1 for a materialized argument
 * @param closures per aggregate, the fused nodes its argument evaluates in node order, empty for a
 *     materialized one
 * @param nodes every fused node
 * @param outputs the output indices of the fused writes
 */
record FusedArguments(
    int sinkId,
    AggregateUpdateIR update,
    List<Integer> roots,
    List<List<Integer>> closures,
    Set<Integer> nodes,
    Set<Integer> outputs) {

  FusedArguments {
    roots = List.copyOf(roots);
    closures = List.copyOf(closures);
    nodes = Set.copyOf(nodes);
    outputs = Set.copyOf(outputs);
  }

  /** The text the region's cache key appends: the update and the fused roots. */
  String canonical() {
    return "fused " + update.canonical() + "roots=" + roots + "\n";
  }

  /**
   * The fused arguments of {@code region}, lowered to {@code ir}, when it is the region directly
   * before an aggregate sink of {@code pipeline} with at least one argument to fuse; else {@code
   * null}. An argument is fused when the sink allows it ({@link KeyHashSchema#fusable}), the region
   * writes its position with an unflat node and refines no selection after that write, and its
   * nodes - the unflat calls and {@code CASE}s it reads, stopping at leaves, flat nodes and nodes
   * another write stores - are read by nothing but each other and the fused writes.
   */
  static FusedArguments analyze(Pipeline pipeline, ExpressionStageRegion region, StageIR ir) {
    if (pipeline == null || ir == null) {
      return null;
    }
    List<PhysicalOperator> operators = pipeline.operators();
    if (operators.size() < 2
        || operators.get(operators.size() - 2).id() != region.operatorIds().getLast()) {
      return null;
    }
    KeyHashSchema schema = KeyHashSchema.of(operators.getLast());
    if (schema == null
        || schema.kind() != KeyHashSchema.Kind.GROUP_KEYS
        || AggregateUpdateIR.unsupported(schema.aggregates()) != null) {
      return null;
    }
    Map<DataPos, StageIR.WriteColumn> writes = new HashMap<>();
    for (StageIR.WriteColumn write : ir.writes()) {
      writes.put(write.target(), write);
    }
    int lastRefine = -1;
    Map<Integer, Integer> writeEvent = new HashMap<>();
    for (StageIR.Event event : ir.events()) {
      if (event.action() instanceof StageIR.RefineSelection) {
        lastRefine = event.index();
      } else if (event.action() instanceof StageIR.WriteColumn write) {
        writeEvent.put(write.output(), event.index());
      }
    }
    int aggregates = schema.aggregates().size();
    int[] roots = new int[aggregates];
    int[] rootOutput = new int[aggregates];
    Arrays.fill(roots, -1);
    for (int a = 0; a < aggregates; a++) {
      DataPos position = schema.fusable().get(a);
      StageIR.WriteColumn write = position == null ? null : writes.get(position);
      // A string write's node computes a constant's code, not the value the aggregate reads.
      if (write == null
          || write.flat()
          || write.strings()
          || writeEvent.get(write.output()) < lastRefine) {
        continue;
      }
      StageIR.Node node = ir.nodes().get(write.node());
      if (node.leaf() || node.domain() == StageIR.FLAT) {
        continue;
      }
      roots[a] = node.id();
      rootOutput[a] = write.output();
    }
    // Drop arguments whose nodes something else reads until the rest is closed.
    while (true) {
      Set<Integer> fusedOutputs = new TreeSet<>();
      Set<Integer> fused = new TreeSet<>();
      for (int a = 0; a < aggregates; a++) {
        if (roots[a] >= 0) {
          fusedOutputs.add(rootOutput[a]);
          fused.addAll(closure(ir, roots[a], fusedOutputs));
        }
      }
      boolean dropped = false;
      for (int a = 0; a < aggregates; a++) {
        if (roots[a] >= 0
            && !closed(ir, closure(ir, roots[a], fusedOutputs), fused, fusedOutputs)) {
          roots[a] = -1;
          dropped = true;
        }
      }
      if (dropped) {
        continue;
      }
      if (fused.isEmpty()) {
        return null;
      }
      List<Integer> rootList = new ArrayList<>();
      List<List<Integer>> closures = new ArrayList<>();
      for (int a = 0; a < aggregates; a++) {
        rootList.add(roots[a]);
        closures.add(roots[a] < 0 ? List.of() : closure(ir, roots[a], fusedOutputs));
      }
      return new FusedArguments(
          schema.operatorId(),
          new AggregateUpdateIR(schema.aggregates()),
          rootList,
          closures,
          fused,
          fusedOutputs);
    }
  }

  /**
   * The nodes argument {@code root} evaluates, ascending: {@code root} and the unflat non-leaf
   * nodes it reads through such nodes, except nodes a write other than {@code fusedOutputs} stores.
   */
  private static List<Integer> closure(StageIR ir, int root, Set<Integer> fusedOutputs) {
    Set<Integer> stored = new java.util.HashSet<>();
    for (StageIR.WriteColumn write : ir.writes()) {
      if (!fusedOutputs.contains(write.output())) {
        stored.add(write.node());
      }
    }
    TreeSet<Integer> members = new TreeSet<>();
    ArrayDeque<Integer> pending = new ArrayDeque<>();
    pending.push(root);
    while (!pending.isEmpty()) {
      int id = pending.pop();
      StageIR.Node node = ir.nodes().get(id);
      if (node.leaf()
          || node.domain() == StageIR.FLAT
          || (id != root && stored.contains(id))
          || !members.add(id)) {
        continue;
      }
      for (int input : node.inputs()) {
        pending.push(input);
      }
    }
    return List.copyOf(members);
  }

  /**
   * Whether every reader of {@code members} is a fused node or a fused write, and every unflat
   * non-leaf node they read is fused or stored by a region write, so the update can read it.
   */
  private static boolean closed(
      StageIR ir, List<Integer> members, Set<Integer> fused, Set<Integer> fusedOutputs) {
    Set<Integer> stored = new java.util.HashSet<>();
    for (StageIR.WriteColumn write : ir.writes()) {
      if (!fusedOutputs.contains(write.output())) {
        stored.add(write.node());
      }
    }
    Set<Integer> memberSet = Set.copyOf(members);
    for (StageIR.Event event : ir.events()) {
      switch (event.action()) {
        case null -> {
          StageIR.Node reader = ir.nodes().get(event.node());
          for (int input : reader.inputs()) {
            if (memberSet.contains(input) && !fused.contains(reader.id())) {
              return false;
            }
          }
          if (memberSet.contains(reader.id())) {
            for (int input : reader.inputs()) {
              StageIR.Node read = ir.nodes().get(input);
              if (!read.leaf()
                  && read.domain() != StageIR.FLAT
                  && !fused.contains(input)
                  && !stored.contains(input)) {
                return false;
              }
            }
          }
        }
        case StageIR.RefineSelection refine -> {
          if (memberSet.contains(refine.node())) {
            return false;
          }
        }
        case StageIR.WriteColumn write -> {
          if (memberSet.contains(write.node()) && !fusedOutputs.contains(write.output())) {
            return false;
          }
        }
      }
    }
    return true;
  }
}
