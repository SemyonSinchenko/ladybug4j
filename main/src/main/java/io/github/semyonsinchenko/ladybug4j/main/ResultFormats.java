package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.main.client.ArrowExport;
import io.github.semyonsinchenko.ladybug4j.processor.result.ArrowResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import java.util.ArrayList;
import java.util.List;

/**
 * A database's registered result formats in registration order: the built-in Arrow format first,
 * then the formats the options add. Names are unique and case-sensitive.
 *
 * <p>Lifetime: immutable, owned by the database's options.
 */
public final class ResultFormats {

  // The registered Arrow format rejects at prepare every column the client export cannot carry.
  private static final ResultFormats BUILT_IN =
      new ResultFormats(List.of(ArrowResultFormat.checkedBy(ArrowExport::requireExportable)));

  private final List<ResultFormat> formats;

  private ResultFormats(List<ResultFormat> formats) {
    this.formats = formats;
  }

  /** The built-in formats only. */
  public static ResultFormats builtIn() {
    return BUILT_IN;
  }

  /**
   * These formats and then {@code format}.
   *
   * @throws IllegalArgumentException if a registered format has the same name, or the name is blank
   * @throws NullPointerException if {@code format} or its name is null
   */
  public ResultFormats with(ResultFormat format) {
    String name = format.name();
    if (name.isBlank()) {
      throw new IllegalArgumentException("result format name is blank");
    }
    if (find(name) != null) {
      throw new IllegalArgumentException("result format '" + name + "' is registered twice");
    }
    List<ResultFormat> next = new ArrayList<>(formats);
    next.add(format);
    return new ResultFormats(List.copyOf(next));
  }

  /**
   * The format named {@code name}.
   *
   * @throws IllegalArgumentException if no format has that name
   */
  public ResultFormat named(String name) {
    ResultFormat format = find(name);
    if (format == null) {
      throw new IllegalArgumentException(
          "result format "
              + (name == null ? "null" : "'" + name + "'")
              + " is not one of "
              + names());
    }
    return format;
  }

  /** The registered names in registration order. */
  public List<String> names() {
    List<String> names = new ArrayList<>(formats.size());
    for (ResultFormat format : formats) {
      names.add(format.name());
    }
    return names;
  }

  private ResultFormat find(String name) {
    for (ResultFormat format : formats) {
      if (format.name().equals(name)) {
        return format;
      }
    }
    return null;
  }
}
