package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.planner.plan.FactorizationGroup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * The data positions of one pipeline, fixed at mapping time: native {@code DataPos} taken from the
 * pipeline sink's input schema, chunk = group position and vector = position within the group. The
 * one-row result of a projection computed only from flat inputs is moved to an operator-owned chunk
 * after the schema's groups, because its vector carries its own single-value state.
 *
 * <p>Lifetime: mapping-time builder; frozen into the pipeline's {@link ResultSetDescriptor}.
 */
final class PipelineLayout {

  private final Schema schema;
  private final Map<String, DataPos> positions = new HashMap<>();
  private final List<ResultSetDescriptor.ChunkDescriptor> ownedChunks = new ArrayList<>();

  PipelineLayout(Schema schema) {
    this.schema = schema;
    for (int group = 0; group < schema.groups().size(); group++) {
      List<BoundExpression> expressions = schema.group(group).expressions();
      for (int slot = 0; slot < expressions.size(); slot++) {
        positions.putIfAbsent(expressions.get(slot).uniqueName(), new DataPos(group, slot));
      }
    }
  }

  /** The number of factorization groups, which are the first chunks. */
  int groupCount() {
    return schema.groups().size();
  }

  /** The position of {@code expression}. */
  DataPos position(BoundExpression expression) {
    DataPos position = positions.get(expression.uniqueName());
    if (position == null) {
      throw new PlannerInvariantException(
          "expression " + expression.render() + " has no data position in its pipeline");
    }
    return position;
  }

  /**
   * Moves {@code expression} to a new operator-owned single-value chunk and returns its position.
   */
  DataPos moveToOwnedChunk(BoundExpression expression) {
    DataPos position = new DataPos(schema.groups().size() + ownedChunks.size(), 0);
    ownedChunks.add(
        new ResultSetDescriptor.ChunkDescriptor(
            true, true, List.of(expression.uniqueName()), List.of(expression.type().id()), true));
    positions.put(expression.uniqueName(), position);
    return position;
  }

  /**
   * The input resolver of an operator whose input schema is {@code input}: native {@code
   * ExpressionMapper(inSchema)} resolves only expressions in scope there.
   */
  Function<String, Optional<DataPos>> inputs(Schema input) {
    return name ->
        input.groupPos(name) >= 0 ? Optional.ofNullable(positions.get(name)) : Optional.empty();
  }

  /**
   * The chunk positions whose rows are flat for an operator whose input schema is {@code input}:
   * its flat and single-state groups and every operator-owned chunk created so far.
   */
  Set<Integer> flatChunks(Schema input) {
    Set<Integer> flat = new TreeSet<>();
    for (int group = 0; group < input.groups().size(); group++) {
      FactorizationGroup factorization = input.group(group);
      if (factorization.flat() || factorization.singleState()) {
        flat.add(group);
      }
    }
    for (int owned = 0; owned < ownedChunks.size(); owned++) {
      flat.add(schema.groups().size() + owned);
    }
    return flat;
  }

  /** The chunk positions of the groups in scope of {@code input}, ascending. */
  static int[] groupsInScope(Schema input) {
    return input.groupsInScope().stream().mapToInt(Integer::intValue).toArray();
  }

  ResultSetDescriptor descriptor() {
    List<ResultSetDescriptor.ChunkDescriptor> chunks = new ArrayList<>();
    for (FactorizationGroup group : schema.groups()) {
      List<String> names = new ArrayList<>();
      List<LogicalTypeId> types = new ArrayList<>();
      for (BoundExpression expression : group.expressions()) {
        names.add(expression.uniqueName());
        types.add(expression.type().id());
      }
      chunks.add(
          new ResultSetDescriptor.ChunkDescriptor(
              group.singleState(), group.flat(), names, types, false));
    }
    chunks.addAll(ownedChunks);
    return new ResultSetDescriptor(chunks);
  }
}
