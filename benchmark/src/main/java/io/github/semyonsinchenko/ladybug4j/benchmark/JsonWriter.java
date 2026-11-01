package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Writes the values {@link MiniJson} reads (maps with string keys in insertion order, lists,
 * strings, numbers, booleans, null) as indented JSON; no JSON library is pinned. A non-finite
 * double is written as {@code null}.
 */
final class JsonWriter {

  private JsonWriter() {}

  static String write(Object value) {
    StringBuilder json = new StringBuilder();
    append(json, value, 0);
    return json.append('\n').toString();
  }

  /**
   * Writes {@code value} to a temporary file next to {@code target} and moves it into place
   * atomically, so {@code target} never holds a partial document.
   */
  static void writeAtomically(Path target, Object value) throws IOException {
    Path directory = target.toAbsolutePath().getParent();
    Files.createDirectories(directory);
    Path temporary = Files.createTempFile(directory, "." + target.getFileName(), ".tmp");
    try {
      Files.writeString(temporary, write(value), StandardCharsets.UTF_8);
      Files.move(
          temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static void append(StringBuilder json, Object value, int depth) {
    switch (value) {
      case null -> json.append("null");
      case String text -> quote(json, text);
      case Boolean flag -> json.append(flag);
      case Double number -> json.append(number.isNaN() || number.isInfinite() ? "null" : number);
      case Float number -> append(json, number.doubleValue(), depth);
      case Number number -> json.append(number.longValue());
      case Map<?, ?> map -> {
        if (map.isEmpty()) {
          json.append("{}");
          return;
        }
        json.append("{\n");
        int i = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          indent(json, depth + 1);
          quote(json, (String) entry.getKey());
          json.append(": ");
          append(json, entry.getValue(), depth + 1);
          json.append(++i < map.size() ? ",\n" : "\n");
        }
        indent(json, depth);
        json.append('}');
      }
      case List<?> list -> {
        if (list.isEmpty()) {
          json.append("[]");
          return;
        }
        json.append("[\n");
        for (int i = 0; i < list.size(); i++) {
          indent(json, depth + 1);
          append(json, list.get(i), depth + 1);
          json.append(i + 1 < list.size() ? ",\n" : "\n");
        }
        indent(json, depth);
        json.append(']');
      }
      default -> throw new IllegalArgumentException("not a JSON value: " + value.getClass());
    }
  }

  private static void indent(StringBuilder json, int depth) {
    json.repeat("  ", depth);
  }

  private static void quote(StringBuilder json, String value) {
    json.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> json.append("\\\"");
        case '\\' -> json.append("\\\\");
        case '\n' -> json.append("\\n");
        case '\r' -> json.append("\\r");
        case '\t' -> json.append("\\t");
        default -> {
          if (c < 0x20) {
            json.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            json.append(c);
          }
        }
      }
    }
    json.append('"');
  }
}
