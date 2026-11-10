package io.github.semyonsinchenko.ladybug4j.parser;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The {@code parser} contract catalog: one support entry for every public contract type of the
 * {@code parser}, {@code parser.query}, and {@code parser.expression} packages, plus one
 * placeholder entry per {@link UnsupportedSyntax.Category}.
 */
public final class ParserContracts {

  private static final String AREA = "parser";
  private static final String BENCHMARK_AST =
      "Ladybug v0.22.1 parser AST shape for the read-only MATCH/WHERE/RETURN benchmark subset";
  private static final String NATIVE_CODES = "Ladybug v0.22.1 native enum codes";

  public static final SupportEntry PARSER =
      partial(
          AREA,
          "Parser",
          "LBJ-parser-parser",
          Set.of(),
          "Ladybug v0.22.1 grammar and diagnostics; transforms the read-only MATCH/WHERE/RETURN"
              + " subset of the 30 benchmark queries plus list literals, IN, list indexing and"
              + " slices, lambda arguments, struct literals and named arguments, and the"
              + " quantifiers ALL, ANY, NONE and SINGLE as functions over a list and a lambda,"
              + " WITH query parts, OPTIONAL MATCH clauses, and EXISTS and COUNT subqueries and"
              + " pattern expressions; other accepted syntax fails as"
              + " UnsupportedSyntax");
  public static final SupportEntry PARSER_EXCEPTION =
      implemented(
          AREA,
          "ParserException",
          "LBJ-parser-parser-exception",
          Set.of(),
          "Ladybug v0.22.1 parser diagnostic text and positions, oracle-verified");
  public static final SupportEntry CONVERSION_EXCEPTION =
      implemented(
          AREA,
          "ConversionException",
          "LBJ-parser-conversion-exception",
          Set.of(),
          "Ladybug v0.22.1 integer-literal cast failure text");
  public static final SupportEntry SOURCE_SPAN =
      implemented(
          AREA,
          "SourceSpan",
          "LBJ-parser-source-span",
          Set.of(),
          "JVM-specific code-point spans on the original query text");
  public static final SupportEntry COMPLETIONS =
      partial(
          AREA,
          "Completions",
          "LBJ-parser-completions",
          Set.of(),
          "keywords and node-label, relationship-type, or property identifier position that the"
              + " Ladybug v0.22.1 grammar ATN accepts after the text before the cursor word;"
              + " predicates taken as true");
  public static final SupportEntry STATEMENT =
      implemented(
          AREA,
          "Statement",
          "LBJ-parser-statement",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          BENCHMARK_AST);
  public static final SupportEntry STATEMENT_TYPE =
      implemented(AREA, "StatementType", "LBJ-parser-statement-type", Set.of(), NATIVE_CODES);
  public static final SupportEntry UNSUPPORTED_SYNTAX =
      implemented(
          AREA,
          "UnsupportedSyntax",
          "LBJ-parser-unsupported-syntax",
          Set.of(),
          "JVM-specific stable identifiers of unsupported parsed syntax");
  public static final SupportEntry UNSUPPORTED_SYNTAX_EXCEPTION =
      implemented(
          AREA,
          "UnsupportedSyntaxException",
          "LBJ-parser-unsupported-syntax-exception",
          Set.of(),
          "JVM-specific source-located unsupported-syntax diagnostic");

  public static final SupportEntry UNSUPPORTED_STATEMENTS =
      placeholder(AREA, "UnsupportedStatements", "LBJ-parser-unsupported-statements");
  public static final SupportEntry UNSUPPORTED_CLAUSES =
      placeholder(AREA, "UnsupportedClauses", "LBJ-parser-unsupported-clauses");
  public static final SupportEntry UNSUPPORTED_PATTERNS =
      placeholder(AREA, "UnsupportedPatterns", "LBJ-parser-unsupported-patterns");
  public static final SupportEntry UNSUPPORTED_EXPRESSIONS =
      placeholder(AREA, "UnsupportedExpressions", "LBJ-parser-unsupported-expressions");

  private static final List<SupportEntry> QUERY_AST =
      List.of(
          ast("RegularQuery", "LBJ-parser-regular-query"),
          ast("SingleQuery", "LBJ-parser-single-query"),
          implemented(
              AREA,
              "QueryPart",
              "LBJ-parser-query-part",
              Set.of(),
              "one part per WITH in source order: its reading clauses, its WITH projection body,"
                  + " and its optional WHERE"),
          ast("ReadingClause", "LBJ-parser-reading-clause"),
          ast("MatchClause", "LBJ-parser-match-clause"),
          ast("PatternElement", "LBJ-parser-pattern-element"),
          ast("PatternElementChain", "LBJ-parser-pattern-element-chain"),
          ast("NodePattern", "LBJ-parser-node-pattern"),
          ast("RelPattern", "LBJ-parser-rel-pattern"),
          ast("RecursiveRelPatternInfo", "LBJ-parser-recursive-rel-pattern-info"),
          ast("PropertyEntry", "LBJ-parser-property-entry"),
          ast("ReturnClause", "LBJ-parser-return-clause"),
          implemented(
              AREA,
              "ProjectionBody",
              "LBJ-parser-projection-body",
              Set.of(),
              "RETURN and WITH projection bodies: DISTINCT, items, ORDER BY with its span, SKIP and"
                  + " LIMIT expressions"),
          implemented(
              AREA,
              "ProjectionItem",
              "LBJ-parser-projection-item",
              Set.of(),
              "an expression with its optional alias, or the star item of RETURN * and WITH *;"
                  + " a.* fails with the unsupported-expressions diagnostic"),
          ast("SortItem", "LBJ-parser-sort-item"),
          implemented(
              AREA, "MatchClauseType", "LBJ-parser-match-clause-type", Set.of(), NATIVE_CODES),
          implemented(AREA, "ArrowDirection", "LBJ-parser-arrow-direction", Set.of(), NATIVE_CODES),
          implemented(AREA, "QueryRelType", "LBJ-parser-query-rel-type", Set.of(), NATIVE_CODES));

  private static final List<SupportEntry> EXPRESSION_AST =
      List.of(
          implemented(
              AREA,
              "ParsedExpression",
              "LBJ-parser-parsed-expression",
              Set.of(StateOwnership.IMMUTABLE_PLAN),
              BENCHMARK_AST),
          ast("ParsedOperatorExpression", "LBJ-parser-parsed-operator-expression"),
          ast("ParsedLiteralExpression", "LBJ-parser-parsed-literal-expression"),
          ast("ParsedVariableExpression", "LBJ-parser-parsed-variable-expression"),
          ast("ParsedPropertyExpression", "LBJ-parser-parsed-property-expression"),
          ast("ParsedFunctionExpression", "LBJ-parser-parsed-function-expression"),
          ast("ParsedLambdaExpression", "LBJ-parser-parsed-lambda-expression"),
          ast("ParsedSubqueryExpression", "LBJ-parser-parsed-subquery-expression"),
          ast("ParsedCaseExpression", "LBJ-parser-parsed-case-expression"),
          ast("ParsedParameterExpression", "LBJ-parser-parsed-parameter-expression"),
          implemented(AREA, "SubqueryType", "LBJ-parser-subquery-type", Set.of(), NATIVE_CODES),
          implemented(AREA, "ExpressionType", "LBJ-parser-expression-type", Set.of(), NATIVE_CODES),
          implemented(
              AREA,
              "LiteralValue",
              "LBJ-parser-literal-value",
              Set.of(),
              "Ladybug v0.22.1 literal typing: NULL, BOOL, INT64, INT128, UINT128, DOUBLE,"
                  + " STRING, and the INT32 default slice endpoints"));

  private ParserContracts() {}

  private static SupportEntry ast(String contract, String diagnosticId) {
    return implemented(AREA, contract, diagnosticId, Set.of(), BENCHMARK_AST);
  }

  /** The placeholder entry reported for unsupported syntax of {@code category}. */
  public static SupportEntry unsupported(UnsupportedSyntax.Category category) {
    return switch (category) {
      case STATEMENT -> UNSUPPORTED_STATEMENTS;
      case CLAUSE -> UNSUPPORTED_CLAUSES;
      case PATTERN -> UNSUPPORTED_PATTERNS;
      case EXPRESSION -> UNSUPPORTED_EXPRESSIONS;
    };
  }

  /** One entry per public contract type of the parser packages, in catalog order. */
  public static List<SupportEntry> contracts() {
    List<SupportEntry> entries = new ArrayList<>();
    entries.addAll(
        List.of(
            PARSER,
            PARSER_EXCEPTION,
            CONVERSION_EXCEPTION,
            SOURCE_SPAN,
            COMPLETIONS,
            STATEMENT,
            STATEMENT_TYPE,
            UNSUPPORTED_SYNTAX,
            UNSUPPORTED_SYNTAX_EXCEPTION));
    entries.addAll(QUERY_AST);
    entries.addAll(EXPRESSION_AST);
    return List.copyOf(entries);
  }

  /** Every {@code parser} support entry: the contracts, then the unsupported-syntax categories. */
  public static List<SupportEntry> all() {
    List<SupportEntry> entries = new ArrayList<>(contracts());
    entries.addAll(
        List.of(
            UNSUPPORTED_STATEMENTS,
            UNSUPPORTED_CLAUSES,
            UNSUPPORTED_PATTERNS,
            UNSUPPORTED_EXPRESSIONS));
    return List.copyOf(entries);
  }
}
