package io.github.semyonsinchenko.ladybug4j.codegen;

/**
 * A verification-mode mismatch: a generated stage and the scalar evaluators of its region disagreed
 * on one batch. The message starts with {@link #DIAGNOSTIC} and names the region's operators and
 * the first differing row; the query fails with it as the cause.
 *
 * <p>Lifetime: an immutable diagnostic.
 */
public final class CodegenVerificationException extends RuntimeException {

  /** The stable diagnostic identifier. */
  public static final String DIAGNOSTIC = "LBJ-codegen-verification-mismatch";

  CodegenVerificationException(String detail) {
    super(DIAGNOSTIC + ": " + detail);
  }
}
