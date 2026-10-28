package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.util.List;

/** Vectors of native fixture values, given as {@code expression-cases.tsv} fields. */
final class FixtureVectors {

  private FixtureVectors() {}

  /** The column of the fixture's {@code row} records holding values of {@code type}. */
  static int column(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> 1;
      case DATE -> 2;
      case STRING -> 3;
      case BOOL -> 4;
      default -> throw new IllegalArgumentException(type.name());
    };
  }

  /** A vector of {@code type} holding the fields at row {@code i}, inserted into the chunk. */
  static int add(Batch batch, int chunk, LogicalTypeId type, List<String> fields) {
    var state = batch.chunk(chunk).state();
    ValueVector vector =
        switch (type) {
          case INT64 ->
              TestVectors.int64(
                  state,
                  batch.governor,
                  batch.scope,
                  fields.stream().map(ExpressionCases::int64).toArray(Long[]::new));
          case DATE ->
              TestVectors.int32(
                  state,
                  batch.governor,
                  batch.scope,
                  fields.stream().map(ExpressionCases::int32).toArray(Integer[]::new));
          case STRING ->
              TestVectors.utf8(
                  state,
                  batch.governor,
                  batch.scope,
                  fields.stream().map(ExpressionCases::bytes).toArray(byte[][]::new));
          case BOOL ->
              TestVectors.bools(
                  state,
                  batch.governor,
                  batch.scope,
                  fields.stream().map(ExpressionCases::truth).toArray(Boolean[]::new));
          default -> throw new IllegalArgumentException(type.name());
        };
    return batch.add(chunk, vector);
  }

  /** The Boolean result at {@code position}, or {@code null}. */
  static Boolean truth(ValueVector result, int position) {
    return result.isNull(position) ? null : result.getBoolean(position);
  }
}
