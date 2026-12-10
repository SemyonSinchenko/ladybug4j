package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Stable identifiers of syntax the pinned grammar accepts but this stage does not transform.
 *
 * <p>The transformer reports the first such construct in source order through {@link
 * UnsupportedSyntaxException}. Each identifier belongs to one {@link Category}, which selects the
 * support-registry placeholder entry in {@link ParserContracts}. Codes and names are stable.
 */
public enum UnsupportedSyntax implements StableCode {
  CREATE_TABLE(1, Category.STATEMENT),
  DROP(2, Category.STATEMENT),
  ALTER(3, Category.STATEMENT),
  ANALYZE(4, Category.STATEMENT),
  COPY_TO(5, Category.STATEMENT),
  COPY_FROM(6, Category.STATEMENT),
  STANDALONE_CALL(7, Category.STATEMENT),
  STANDALONE_CALL_FUNCTION(8, Category.STATEMENT),
  CREATE_MACRO(9, Category.STATEMENT),
  TRANSACTION(10, Category.STATEMENT),
  EXTENSION(11, Category.STATEMENT),
  EXPORT_DATABASE(12, Category.STATEMENT),
  IMPORT_DATABASE(13, Category.STATEMENT),
  ATTACH_DATABASE(14, Category.STATEMENT),
  DETACH_DATABASE(15, Category.STATEMENT),
  USE_DATABASE(16, Category.STATEMENT),
  CREATE_SEQUENCE(17, Category.STATEMENT),
  CREATE_INDEX(18, Category.STATEMENT),
  CREATE_TYPE(19, Category.STATEMENT),
  CREATE_GRAPH(20, Category.STATEMENT),
  USE_GRAPH(21, Category.STATEMENT),
  EXPLAIN(22, Category.STATEMENT),
  PROFILE(23, Category.STATEMENT),

  // Code 40 (UNION) is retired: change 154 transforms it.
  // Code 43 (UNWIND) is retired: change 153 transforms it.
  // Code 44 (IN_QUERY_CALL) is retired: change 157 transforms it.
  LOAD_FROM(45, Category.CLAUSE),
  CREATE_CLAUSE(46, Category.CLAUSE),
  MERGE_CLAUSE(47, Category.CLAUSE),
  SET_CLAUSE(48, Category.CLAUSE),
  DELETE_CLAUSE(49, Category.CLAUSE),
  JOIN_HINT(50, Category.CLAUSE),

  // Code 61 (RECURSIVE_RELATIONSHIP, the shortest-path kinds) is retired: change 152 transforms
  // them.

  /** Factorial; a unary minus is transformed into {@code NEGATE}. */
  UNARY_OPERATOR(81, Category.EXPRESSION),
  BITWISE_OPERATOR(82, Category.EXPRESSION),
  // Code 83 (REGEX_MATCH) is retired: change 156.1 transforms it.
  // Code 88 (CAST) is retired: change 121 transforms casts.
  STAR_PROPERTY_LOOKUP(95, Category.EXPRESSION),
  /**
   * A {@code \\u}/{@code \\U} string escape that is not a Unicode scalar value. Native emits CESU-8
   * bytes for surrogates, which a Java string cannot represent, and hits an internal assertion for
   * a short, non-hex, or beyond-U+10FFFF {@code \\U} escape.
   */
  INVALID_UNICODE_ESCAPE(96, Category.EXPRESSION);

  /** The support-registry grouping of an unsupported construct. */
  public enum Category {
    STATEMENT,
    CLAUSE,
    EXPRESSION
  }

  private final int stableCode;
  private final Category category;

  UnsupportedSyntax(int stableCode, Category category) {
    this.stableCode = stableCode;
    this.category = category;
  }

  public Category category() {
    return category;
  }

  /**
   * The stable rejection of this construct at {@code span}, for later stages that meet a statement
   * shape the parser itself would have rejected, such as a hand-built {@code WITH} part.
   */
  public UnsupportedSyntaxException at(SourceSpan span) {
    return new UnsupportedSyntaxException(this, span);
  }

  @Override
  public int stableCode() {
    return stableCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
