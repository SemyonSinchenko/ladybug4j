package io.github.semyonsinchenko.ladybug4j.parser;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code parser} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class ParserContracts {

  /** Root contract of every parsed statement. */
  public static final SupportEntry CYPHER_STATEMENT =
      placeholder(
          "parser",
          "CypherStatement",
          "LBJ-parser-cypher-statement",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Explicit statement categories with stable codes. */
  public static final SupportEntry STATEMENT_CATEGORY =
      implemented(
          "parser",
          "StatementCategory",
          "LBJ-parser-statement-category",
          java.util.Set.of(),
          "explicit stable codes 1-3; no native numeric encoding claimed");

  /** Callable rejection path for statements outside the supported subset. */
  public static final SupportEntry UNSUPPORTED_STATEMENTS =
      placeholder("parser", "UnsupportedStatements", "LBJ-parser-unsupported-statements");

  private ParserContracts() {}

  /** Every {@code parser} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(CYPHER_STATEMENT, STATEMENT_CATEGORY, UNSUPPORTED_STATEMENTS);
  }
}
