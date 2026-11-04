package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionConversionException;
import java.lang.foreign.MemorySegment;

/** The per-value string-to-date definition and its failure method. */
public final class DateDefinitions {

  private DateDefinitions() {}

  public static int toDate(MemorySegment data, long offset, int length, ErrorSink errors) {
    int days = DateParser.tryParse(data, offset, length);
    if (days == DateParser.INVALID) {
      errors.fail();
    }
    return days;
  }

  public static FunctionConversionException toDateFailure(
      MemorySegment data, long offset, int length) {
    return DateParser.conversionFailure(data, offset, length);
  }
}
