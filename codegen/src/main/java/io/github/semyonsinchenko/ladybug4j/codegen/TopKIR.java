package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.OrderKeySchema;
import java.util.List;

/**
 * The generated pre-filter and encode of one top-k sink (change 136): its order keys with their
 * forms, signedness, directions and record offsets, the record size and whether the first key is
 * pre-filtered, all part of the generated code and so of the cache key.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
record TopKIR(List<OrderKeySchema.OrderKey> keys, int recordBytes, boolean prefilter)
    implements OperatorIR {

  TopKIR {
    keys = List.copyOf(keys);
    if (keys.isEmpty()) {
      throw new IllegalArgumentException("a top-k has at least one order key");
    }
  }

  /** The IR of {@code schema}. */
  static TopKIR of(OrderKeySchema schema) {
    return new TopKIR(schema.keys(), schema.recordBytes(), schema.prefilter());
  }

  /** Why {@code schema} has no generated stage, or {@code null}: every order-key form has one. */
  static String unsupported(OrderKeySchema schema) {
    for (OrderKeySchema.OrderKey key : schema.keys()) {
      boolean encoded =
          switch (key.form()) {
            case BOOLEAN, FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16, UTF8 -> true;
            case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> false;
          };
      if (!encoded) {
        return "no generated order key for " + key.form();
      }
    }
    return null;
  }

  @Override
  public String canonical() {
    StringBuilder text =
        new StringBuilder("operator TOP_K record=")
            .append(recordBytes)
            .append(prefilter ? " prefilter" : "");
    for (OrderKeySchema.OrderKey key : keys) {
      text.append(' ')
          .append(key.form())
          .append(key.unsigned() ? ":unsigned" : "")
          .append(key.floating() ? ":floating" : "")
          .append(key.interval() ? ":interval" : "")
          .append(key.descending() ? ":desc" : ":asc")
          .append('@')
          .append(key.offset());
    }
    return text.append('\n').toString();
  }

  /** Whether {@code form} is pre-filtered as one word: the 8-, 4-, 2- and 1-byte forms. */
  static boolean wordForm(ValueForm form) {
    return switch (form) {
      case FIXED_8, FIXED_4, FIXED_2, FIXED_1 -> true;
      case FIXED_16, BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> false;
    };
  }
}
