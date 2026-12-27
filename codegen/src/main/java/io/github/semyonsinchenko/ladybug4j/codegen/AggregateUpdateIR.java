package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateStep;
import java.util.List;

/**
 * The generated update of one aggregate sink: its aggregates in order, with their state offsets,
 * which are part of the generated code and so of the cache key. {@code DISTINCT} aggregates are
 * listed and skipped. Built only for a schema whose every other aggregate has a generated form
 * ({@link #unsupported}).
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 *
 * @param steps the sink's aggregates in order
 */
record AggregateUpdateIR(List<AggregateStep> steps) implements OperatorIR {

  AggregateUpdateIR {
    steps = List.copyOf(steps);
    String reason = unsupported(steps);
    if (reason != null) {
      throw new IllegalArgumentException(reason);
    }
  }

  /** Why a plugin aggregate is never fused: its definitions are method handles, not emitted. */
  static final String PLUGIN_REFUSED = "a plugin aggregate keeps the interpreted update";

  /**
   * Why {@code steps} have no generated update, or {@code null}: {@code MIN} and {@code MAX} over
   * {@code BOOL}, {@code INTERVAL} and {@code STRING} and {@code COLLECT} keep the interpreted
   * update, and a sink with no aggregate besides {@code DISTINCT} ones has nothing to update.
   */
  static String unsupported(List<AggregateStep> steps) {
    boolean any = false;
    for (AggregateStep step : steps) {
      if (step.distinct()) {
        continue;
      }
      any = true;
      boolean extreme =
          switch (step.kind()) {
            case MIN, MAX -> true;
            case COUNT_STAR, COUNT, SUM, AVG -> false;
            case PLUGIN, COLLECT -> false;
          };
      if (step.kind() == AggregateKind.PLUGIN) {
        return PLUGIN_REFUSED;
      }
      if (step.kind() == AggregateKind.COLLECT) {
        return "COLLECT keeps the interpreted update";
      }
      if (extreme) {
        switch (step.valueType()) {
          case BOOL, INTERVAL, STRING, INTERNAL_ID -> {
            return step.kind() + " over " + step.valueType() + " keeps the interpreted update";
          }
          case INT8, INT16, INT32, INT64, UINT8, UINT16, UINT32, UINT64 -> {}
          case INT128, UINT128, FLOAT, DOUBLE -> {}
        }
      }
    }
    return any ? null : "no aggregate to update";
  }

  @Override
  public String canonical() {
    StringBuilder text = new StringBuilder("operator AGGREGATE_UPDATE");
    for (AggregateStep step : steps) {
      text.append(' ')
          .append(step.kind())
          .append('(')
          .append(step.valueType())
          .append(")@")
          .append(step.first())
          .append(',')
          .append(step.second())
          .append(step.distinct() ? ":distinct" : "");
    }
    return text.append('\n').toString();
  }
}
