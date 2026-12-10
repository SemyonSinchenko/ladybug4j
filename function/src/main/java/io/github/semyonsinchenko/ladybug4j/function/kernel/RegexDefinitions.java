package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.string.RegexFunctions;
import java.lang.foreign.MemorySegment;

/**
 * The per-value definitions of native's regex functions (change 156.1) through {@link
 * RegexFunctions}. Each reads its pattern through the evaluator's {@link RegexCache}; a string
 * result is appended to the batch's {@link ValueWriter}, a list result to its {@link ListWriter}.
 * The {@code Raw} replacements compile a pattern that is not a {@code STRING} literal as given, as
 * native does; the four-argument replacements take the option the binder checked and ignore it.
 */
public final class RegexDefinitions {

  private RegexDefinitions() {}

  public static boolean fullMatch(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache) {
    return RegexFunctions.fullMatch(
        data, start, length, pattern, patternStart, patternLength, cache);
  }

  public static boolean matches(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache) {
    return RegexFunctions.partialMatch(
        data, start, length, pattern, patternStart, patternLength, cache);
  }

  public static boolean replace(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      MemorySegment rewrite,
      long rewriteStart,
      int rewriteLength,
      RegexCache cache,
      ValueWriter out,
      int position) {
    return RegexFunctions.replace(
        data,
        start,
        length,
        pattern,
        patternStart,
        patternLength,
        rewrite,
        rewriteStart,
        rewriteLength,
        true,
        false,
        cache,
        out,
        position);
  }

  public static boolean replaceGlobal(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      MemorySegment rewrite,
      long rewriteStart,
      int rewriteLength,
      MemorySegment option,
      long optionStart,
      int optionLength,
      RegexCache cache,
      ValueWriter out,
      int position) {
    return RegexFunctions.replace(
        data,
        start,
        length,
        pattern,
        patternStart,
        patternLength,
        rewrite,
        rewriteStart,
        rewriteLength,
        true,
        true,
        cache,
        out,
        position);
  }

  public static boolean replaceRaw(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      MemorySegment rewrite,
      long rewriteStart,
      int rewriteLength,
      RegexCache cache,
      ValueWriter out,
      int position) {
    return RegexFunctions.replace(
        data,
        start,
        length,
        pattern,
        patternStart,
        patternLength,
        rewrite,
        rewriteStart,
        rewriteLength,
        false,
        false,
        cache,
        out,
        position);
  }

  public static boolean replaceRawGlobal(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      MemorySegment rewrite,
      long rewriteStart,
      int rewriteLength,
      MemorySegment option,
      long optionStart,
      int optionLength,
      RegexCache cache,
      ValueWriter out,
      int position) {
    return RegexFunctions.replace(
        data,
        start,
        length,
        pattern,
        patternStart,
        patternLength,
        rewrite,
        rewriteStart,
        rewriteLength,
        false,
        true,
        cache,
        out,
        position);
  }

  public static boolean extract(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return RegexFunctions.extract(
        data,
        start,
        length,
        pattern,
        patternStart,
        patternLength,
        0L,
        cache,
        out,
        position,
        errors);
  }

  public static FunctionValueException extractFailure(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache,
      ValueWriter out,
      int position) {
    return RegexFunctions.groupFailure();
  }

  public static boolean extractGroup(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long group,
      RegexCache cache,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return RegexFunctions.extract(
        data,
        start,
        length,
        pattern,
        patternStart,
        patternLength,
        group,
        cache,
        out,
        position,
        errors);
  }

  public static FunctionValueException extractGroupFailure(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long group,
      RegexCache cache,
      ValueWriter out,
      int position) {
    return RegexFunctions.groupFailure();
  }

  public static boolean extractAll(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache,
      ListWriter out,
      int position,
      ErrorSink errors) {
    return RegexFunctions.extractAll(
        data,
        start,
        length,
        pattern,
        patternStart,
        patternLength,
        0L,
        cache,
        out,
        position,
        errors);
  }

  public static FunctionValueException extractAllFailure(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache,
      ListWriter out,
      int position) {
    return RegexFunctions.groupFailure();
  }

  public static boolean extractAllGroup(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long group,
      RegexCache cache,
      ListWriter out,
      int position,
      ErrorSink errors) {
    return RegexFunctions.extractAll(
        data,
        start,
        length,
        pattern,
        patternStart,
        patternLength,
        group,
        cache,
        out,
        position,
        errors);
  }

  public static FunctionValueException extractAllGroupFailure(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long group,
      RegexCache cache,
      ListWriter out,
      int position) {
    return RegexFunctions.groupFailure();
  }

  public static boolean splitToArray(
      MemorySegment data,
      long start,
      int length,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      RegexCache cache,
      ListWriter out,
      int position) {
    return RegexFunctions.split(
        data, start, length, pattern, patternStart, patternLength, cache, out, position);
  }
}
