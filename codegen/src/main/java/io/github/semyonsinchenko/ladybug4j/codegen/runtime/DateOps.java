package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionConversionException;
import java.lang.foreign.MemorySegment;

/**
 * The string-to-date conversion of generated stages: the scalar engine's {@code DateCastKernel}
 * semantics through {@link DateParser}. The failure path raises exactly the scalar exception: the
 * native message, the node's source reference from its constant slot, and the failing position.
 * Nothing is allocated unless the conversion fails.
 *
 * <p>Lifetime: stateless.
 */
public final class DateOps {

  private DateOps() {}

  /**
   * The day count of the {@code length} UTF-8 bytes of {@code bytes} at {@code start}.
   *
   * @param position the result position reported on failure
   * @throws ExpressionEvaluationException for an unparsable value
   */
  public static int parse(
      MemorySegment bytes,
      long start,
      int length,
      int position,
      StageConstants constants,
      int sourceSlot) {
    try {
      return DateParser.parse(bytes, start, length);
    } catch (FunctionConversionException failure) {
      throw new ExpressionEvaluationException(constants.source(sourceSlot), position, failure);
    }
  }
}
