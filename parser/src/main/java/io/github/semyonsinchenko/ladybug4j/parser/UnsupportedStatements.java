package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * The callable rejection path for statements outside the supported read-only Cypher subset.
 *
 * <p>Native counterpart: the unsupported surface of {@code src/parser} statement dispatch. The path
 * raises the stable unsupported-feature diagnostic before any parsing, binding, or execution work
 * happens, and never returns fabricated results. Broad GQL statements and individual unsupported
 * statements are distinguished only in the diagnostic detail, never by a second error type.
 */
public final class UnsupportedStatements {

  private UnsupportedStatements() {}

  /** Rejects a statement category outside the supported subset with its stable diagnostic. */
  public static void reject(StatementCategory category) {
    switch (category) {
      case SUPPORTED ->
          throw new IllegalStateException(
              "supported statements are not routed through UnsupportedStatements");
      case UNSUPPORTED_STATEMENT ->
          Placeholder.fail(
              ParserContracts.UNSUPPORTED_STATEMENTS, "category UNSUPPORTED_STATEMENT");
      case BROAD_GQL ->
          Placeholder.fail(ParserContracts.UNSUPPORTED_STATEMENTS, "category BROAD_GQL");
    }
  }
}
