package io.github.semyonsinchenko.ladybug4j.bolt;

import io.github.semyonsinchenko.ladybug4j.api.QueryParameters;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Bolt {@code RUN} parameters as query parameters: Integer, Float, Boolean, String, null, Bytes,
 * List, Date, LocalDateTime, DateTime (UTC seconds) and Duration. Maps, nodes, relationships,
 * paths, points and times of day have no query parameter form and fail the request.
 */
final class BoltParameters {

  private BoltParameters() {}

  static QueryParameters of(Map<String, Object> values) {
    QueryParameters parameters = QueryParameters.empty();
    for (Map.Entry<String, Object> entry : values.entrySet()) {
      parameters = with(parameters, entry.getKey(), entry.getValue());
    }
    return parameters;
  }

  private static QueryParameters with(QueryParameters parameters, String name, Object value) {
    return switch (value) {
      case null -> parameters.withNull(name);
      case Boolean b -> parameters.withBool(name, b);
      case Long l -> parameters.withInt64(name, l);
      case Double d -> parameters.withDouble(name, d);
      case String s -> parameters.withString(name, s);
      case byte[] bytes -> parameters.withBlob(name, bytes);
      case List<?> list -> {
        requireListElements(name, list);
        yield parameters.withList(name, list);
      }
      case PackStreamReader.Structure structure -> structure(parameters, name, structure);
      case Map<?, ?> map ->
          throw new BoltFailure(
              BoltErrors.UNSUPPORTED, "parameter $" + name + " is a map, which is not supported");
      default -> throw new IllegalStateException("unexpected PackStream value " + value);
    };
  }

  private static void requireListElements(String name, List<?> list) {
    for (Object element : list) {
      switch (element) {
        case null -> {}
        case Boolean b -> {}
        case Long l -> {}
        case Double d -> {}
        case String s -> {}
        case List<?> nested -> requireListElements(name, nested);
        default ->
            throw new BoltFailure(
                BoltErrors.UNSUPPORTED,
                "parameter $"
                    + name
                    + " is a list holding values other than booleans, numbers, strings and lists");
      }
    }
  }

  private static QueryParameters structure(
      QueryParameters parameters, String name, PackStreamReader.Structure structure) {
    List<Object> fields = structure.fields();
    return switch (structure.tag()) {
      case 0x44 -> parameters.withDate(name, LocalDate.ofEpochDay(integer(fields, 0, 1)));
      case 0x64 ->
          parameters.withTimestamp(
              name,
              LocalDateTime.ofEpochSecond(
                  integer(fields, 0, 2), nanos(integer(fields, 1, 2)), ZoneOffset.UTC));
      case 0x49 ->
          parameters.withTimestampTz(
              name, Instant.ofEpochSecond(integer(fields, 0, 3), integer(fields, 1, 3)));
      case 0x45 -> {
        long months = integer(fields, 0, 4);
        long days = integer(fields, 1, 4);
        long micros =
            Math.addExact(
                Math.multiplyExact(integer(fields, 2, 4), 1_000_000L),
                integer(fields, 3, 4) / 1_000);
        yield parameters.withInterval(name, Math.toIntExact(months), Math.toIntExact(days), micros);
      }
      default ->
          throw new BoltFailure(
              BoltErrors.UNSUPPORTED,
              "parameter $"
                  + name
                  + " is a structure 0x"
                  + Integer.toHexString(structure.tag())
                  + ", which is not supported");
    };
  }

  private static long integer(List<Object> fields, int index, int count) {
    if (fields.size() != count || !(fields.get(index) instanceof Long value)) {
      throw new BoltProtocolException("a temporal parameter structure is malformed");
    }
    return value;
  }

  private static int nanos(long value) {
    if (value < 0 || value >= 1_000_000_000L) {
      throw new BoltProtocolException("nanoseconds out of range: " + value);
    }
    return (int) value;
  }
}
