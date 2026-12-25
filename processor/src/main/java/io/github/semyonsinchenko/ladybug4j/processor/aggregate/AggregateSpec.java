package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import java.util.Arrays;

/**
 * One aggregate of an aggregate operator, fixed at mapping: native {@code AggregateInfo} ({@code
 * src/processor/map/map_aggregate.cpp}) with its function. The multiplicity chunks are the unflat
 * input chunks that are neither a key chunk nor the argument's chunk; a {@code DISTINCT} aggregate
 * ignores them.
 *
 * <p>Lifetime: immutable plan configuration ({@code IMMUTABLE_PLAN}).
 *
 * @param name the rendered aggregate expression, for explain
 * @param function the kind, argument type, and state columns of the aggregate
 * @param distinct whether the aggregate consumes each distinct argument value once
 * @param argumentType the argument's complete logical type, or {@code null} for {@code COUNT_STAR}
 * @param argument the argument's data position in the sink's input, or {@code null}
 * @param multiplicityChunks the chunk positions whose selected sizes weigh each input tuple
 * @param resultType the result's logical type
 */
public record AggregateSpec(
    String name,
    AggregateFunction function,
    boolean distinct,
    LogicalType argumentType,
    DataPos argument,
    int[] multiplicityChunks,
    LogicalTypeId resultType) {

  public AggregateSpec {
    multiplicityChunks = multiplicityChunks.clone();
  }

  AggregateKind kind() {
    return function.kind();
  }

  @Override
  public int[] multiplicityChunks() {
    return multiplicityChunks.clone();
  }

  /** {@code name}, with the argument's position and the multiplicity chunks, for explain. */
  String describe() {
    StringBuilder out = new StringBuilder(name);
    if (argument != null) {
      out.append(" at ")
          .append(argument.chunkPosition())
          .append(':')
          .append(argument.vectorPosition());
    }
    if (!distinct && multiplicityChunks.length > 0) {
      out.append(" x").append(Arrays.toString(multiplicityChunks));
    }
    return out.toString();
  }
}
