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

  UNION(40, Category.CLAUSE),
  WITH(41, Category.CLAUSE),
  OPTIONAL_MATCH(42, Category.CLAUSE),
  UNWIND(43, Category.CLAUSE),
  IN_QUERY_CALL(44, Category.CLAUSE),
  LOAD_FROM(45, Category.CLAUSE),
  CREATE_CLAUSE(46, Category.CLAUSE),
  MERGE_CLAUSE(47, Category.CLAUSE),
  SET_CLAUSE(48, Category.CLAUSE),
  DELETE_CLAUSE(49, Category.CLAUSE),
  JOIN_HINT(50, Category.CLAUSE),
  STAR_PROJECTION(51, Category.CLAUSE),

  NAMED_PATH(60, Category.PATTERN),
  RECURSIVE_RELATIONSHIP(61, Category.PATTERN),

  ARITHMETIC_OPERATOR(80, Category.EXPRESSION),
  UNARY_OPERATOR(81, Category.EXPRESSION),
  BITWISE_OPERATOR(82, Category.EXPRESSION),
  REGEX_MATCH(83, Category.EXPRESSION),
  LIST_OPERATOR(84, Category.EXPRESSION),
  LIST_LITERAL(85, Category.EXPRESSION),
  STRUCT_LITERAL(86, Category.EXPRESSION),
  CASE_EXPRESSION(87, Category.EXPRESSION),
  CAST(88, Category.EXPRESSION),
  PARAMETER(89, Category.EXPRESSION),
  SUBQUERY(90, Category.EXPRESSION),
  PATTERN_EXPRESSION(91, Category.EXPRESSION),
  QUANTIFIER(92, Category.EXPRESSION),
  LAMBDA(93, Category.EXPRESSION),
  NAMED_ARGUMENT(94, Category.EXPRESSION),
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
    PATTERN,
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
