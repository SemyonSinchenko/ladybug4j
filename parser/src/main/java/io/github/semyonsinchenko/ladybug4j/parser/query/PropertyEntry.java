package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import java.util.Objects;

/** One {@code key: expression} entry of an inline pattern property map, in source order. */
public record PropertyEntry(String key, ParsedExpression value) {

  public PropertyEntry {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");
  }
}
