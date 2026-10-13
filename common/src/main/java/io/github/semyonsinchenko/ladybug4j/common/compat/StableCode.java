package io.github.semyonsinchenko.ladybug4j.common.compat;

/**
 * Explicit stable identity for enum constants whose values cross process, storage, or diagnostic
 * boundaries. Constant identity comes from {@link #stableCode()} and {@link #stableName()}, which
 * are declared literal values, never {@link Enum#ordinal()} and never an Arrow type ordinal. Native
 * numeric encodings, once fixture-established in later stages, live in this package and are
 * recorded constants; unknown native values are rejected, never guessed.
 */
public interface StableCode {
  /** The explicit stable numeric identity of this constant. */
  int stableCode();

  /** The explicit stable name of this constant. */
  String stableName();
}
