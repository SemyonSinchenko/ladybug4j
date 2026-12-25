package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import java.util.ArrayList;
import java.util.List;

/**
 * The order-key schema of one top-k sink, read after physical mapping by a code generation backend
 * that lowers a {@link TopKStage} for it. A full sort has none: it is not a top-k and keeps its
 * interpreted encoding.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 *
 * @param operatorId the sink's operator ID, the key of its binding in {@link StageBindings}
 * @param keys the order keys in key order
 * @param recordBytes the bytes of one record: every key, then the row number
 * @param prefilter whether the sink pre-filters its first key against the boundary
 */
public record OrderKeySchema(
    int operatorId, List<OrderKey> keys, int recordBytes, boolean prefilter) {

  /**
   * One order key as the encoder sees it.
   *
   * @param form the key's value form
   * @param unsigned whether it orders as unsigned values
   * @param floating whether it is a {@code DOUBLE} or {@code FLOAT} key
   * @param interval whether it is an {@code INTERVAL} key, encoded by its normalized key
   * @param descending whether it sorts descending
   * @param offset its byte offset in a record
   */
  public record OrderKey(
      ValueForm form,
      boolean unsigned,
      boolean floating,
      boolean interval,
      boolean descending,
      int offset) {}

  public OrderKeySchema {
    keys = List.copyOf(keys);
  }

  /**
   * The order-key schema of {@code operator}, or {@code null} unless it is a top-k sink marked by
   * the opt-in rule {@code GeneratedTopK}.
   */
  public static OrderKeySchema of(PhysicalOperator operator) {
    if (!(operator instanceof OrderBySink sink)
        || sink.type() != PhysicalOperatorType.TOP_K
        || !sink.generatedStage()) {
      return null;
    }
    OrderKeys keys = sink.keys();
    List<OrderKey> list = new ArrayList<>();
    for (int k = 0; k < keys.keyCount(); k++) {
      list.add(
          new OrderKey(
              keys.form(k),
              keys.unsigned(k),
              keys.floating(k),
              keys.interval(k),
              keys.descending(k),
              keys.offset(k)));
    }
    return new OrderKeySchema(sink.id(), list, keys.recordBytes(), sink.prefiltersFirstKey());
  }
}
