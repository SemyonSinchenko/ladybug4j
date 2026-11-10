package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.main.QueryParameters;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/**
 * The query file's parameter values as engine parameter values: a JSON integer is an {@code INT64},
 * a string a {@code STRING}, a Boolean a {@code BOOL}, {@code null} an untyped null, and an object
 * {@code {"date": "YYYY-MM-DD"}} a {@code DATE}. The controller maps every entry before any fork,
 * so a worker maps only values that map.
 */
final class BenchmarkParameters {

  private BenchmarkParameters() {}

  /** The mapped values, or the first value that maps to no supported type. */
  record Mapped(QueryParameters values, String unmappable) {}

  /** Maps {@code json}, a parameter object as {@link MiniJson} reads it. */
  static Mapped map(Map<String, Object> json) {
    QueryParameters values = QueryParameters.empty();
    for (Map.Entry<String, Object> entry : json.entrySet()) {
      String name = entry.getKey();
      Object value = entry.getValue();
      try {
        values =
            switch (value) {
              case null -> values.withNull(name);
              case Long integer -> values.withInt64(name, integer);
              case Boolean bool -> values.withBool(name, bool);
              case String text -> values.withString(name, text);
              case Map<?, ?> object when isDate(object) ->
                  values.withDate(name, LocalDate.parse((String) object.get("date")));
              default -> null;
            };
      } catch (IllegalArgumentException | DateTimeParseException invalid) {
        values = null;
      }
      if (values == null) {
        return new Mapped(
            null,
            "parameter "
                + name
                + " has the value "
                + describe(value)
                + ", which maps to no supported parameter type");
      }
    }
    return new Mapped(values, null);
  }

  /** The values of {@code json}, which {@link #map} accepted. */
  static QueryParameters values(Map<String, Object> json) {
    Mapped mapped = map(json);
    if (mapped.unmappable() != null) {
      throw new IllegalArgumentException(mapped.unmappable());
    }
    return mapped.values();
  }

  private static boolean isDate(Map<?, ?> object) {
    return object.size() == 1 && object.get("date") instanceof String;
  }

  private static String describe(Object value) {
    return switch (value) {
      case Double number -> "the fractional number " + number;
      case List<?> array -> "an array";
      case Map<?, ?> object when isDate(object) -> "the invalid date " + object.get("date");
      case Map<?, ?> object -> "an object other than {\"date\": \"YYYY-MM-DD\"}";
      case String text -> "a string that is not valid UTF-16";
      default -> String.valueOf(value);
    };
  }
}
