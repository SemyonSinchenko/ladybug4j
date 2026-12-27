package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedCaseExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLambdaExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedOperatorExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedParameterExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedSubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.NodePattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElement;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElementChain;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionBody;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.PropertyEntry;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReadingClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.RecursiveRelPatternInfo;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.RelPattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SortItem;
import java.util.List;
import java.util.Optional;

/**
 * Test-only deterministic rendering of a parsed AST: one node per line as an indented S-expression
 * with every field, raw name, and span ({@code @start..end line:column}).
 */
final class AstRenderer {

  private final StringBuilder out = new StringBuilder();
  private int depth;

  private AstRenderer() {}

  static String render(List<Statement> statements) {
    AstRenderer renderer = new AstRenderer();
    for (Statement statement : statements) {
      renderer.statement(statement);
    }
    return renderer.out.toString();
  }

  static String render(ParsedExpression expression) {
    AstRenderer renderer = new AstRenderer();
    renderer.expression(expression);
    return renderer.out.toString();
  }

  private void statement(Statement statement) {
    RegularQuery query = (RegularQuery) statement;
    open(
        "RegularQuery type=" + query.statementType() + " unionAll=" + query.isUnionAll(),
        query.span());
    for (SingleQuery single : query.singleQueries()) {
      open("SingleQuery queryParts=" + single.queryParts().size(), single.span());
      for (QueryPart part : single.queryParts()) {
        open("QueryPart", part.span());
        readingClauses(part.readingClauses());
        open("WithClause", part.withProjection().span());
        projection(part.withProjection());
        close();
        optionalChild("where", part.withWhere());
        close();
      }
      readingClauses(single.readingClauses());
      open("ReturnClause", single.returnClause().span());
      projection(single.returnClause().projectionBody());
      close();
      close();
    }
    close();
  }

  private void node(NodePattern node) {
    open(
        "NodePattern variable="
            + optional(node.variable())
            + " tables="
            + quoted(node.tableNames()),
        node.span());
    properties(node.properties());
    close();
  }

  private void rel(RelPattern rel) {
    open(
        "RelPattern variable="
            + optional(rel.variable())
            + " tables="
            + quoted(rel.tableNames())
            + " direction="
            + rel.direction()
            + " relType="
            + rel.relType(),
        rel.span());
    properties(rel.properties());
    rel.recursive().ifPresent(info -> recursive(info, rel.span()));
    close();
  }

  private void recursive(RecursiveRelPatternInfo recursive, SourceSpan fallbackSpan) {
    open(
        "Recursive bounds="
            + quote(recursive.lowerBound())
            + ".."
            + quote(recursive.upperBound())
            + " rel="
            + optional(recursive.relName())
            + " node="
            + optional(recursive.nodeName())
            + " projections="
            + recursive.hasProjectionLists(),
        recursive.comprehensionSpan().orElse(fallbackSpan));
    optionalChild("where", recursive.where());
    for (var expression : recursive.relProjections()) {
      line("relProjection:");
      depth++;
      expression(expression);
      depth--;
    }
    for (var expression : recursive.nodeProjections()) {
      line("nodeProjection:");
      depth++;
      expression(expression);
      depth--;
    }
    close();
  }

  private void properties(List<PropertyEntry> properties) {
    for (PropertyEntry property : properties) {
      line("property " + quote(property.key()) + ":");
      depth++;
      expression(property.value());
      depth--;
    }
  }

  private void readingClauses(List<ReadingClause> clauses) {
    for (ReadingClause clause : clauses) {
      MatchClause match = (MatchClause) clause;
      open("MatchClause type=" + match.matchClauseType(), match.span());
      patternElements(match.patternElements());
      optionalChild("where", match.where());
      close();
    }
  }

  private void patternElements(List<PatternElement> elements) {
    for (PatternElement element : elements) {
      open("PatternElement path=" + optional(element.pathName()), element.span());
      node(element.firstNode());
      for (PatternElementChain chain : element.chains()) {
        open("Chain", chain.span());
        rel(chain.relationship());
        node(chain.node());
        close();
      }
      close();
    }
  }

  private void projection(ProjectionBody body) {
    open("ProjectionBody distinct=" + body.distinct(), body.span());
    for (ProjectionItem item : body.items()) {
      switch (item.kind()) {
        case EXPRESSION -> {
          open("ProjectionItem alias=" + optional(item.alias()), item.span());
          expression(item.requireExpression());
          close();
        }
        case STAR -> {
          open("ProjectionItem star", item.span());
          close();
        }
      }
    }
    for (SortItem sortItem : body.orderBy()) {
      open("SortItem ascending=" + sortItem.ascending(), sortItem.span());
      expression(sortItem.expression());
      close();
    }
    optionalChild("skip", body.skip());
    optionalChild("limit", body.limit());
    close();
  }

  private void optionalChild(String label, Optional<ParsedExpression> expression) {
    if (expression.isPresent()) {
      line(label + ":");
      depth++;
      expression(expression.get());
      depth--;
    }
  }

  private void expression(ParsedExpression expression) {
    String head =
        switch (expression) {
          case ParsedOperatorExpression operator -> "Operator " + operator.type();
          case ParsedLiteralExpression literal -> "Literal " + literal(literal.value());
          case ParsedVariableExpression variable ->
              "Variable name=" + quote(variable.variableName());
          case ParsedPropertyExpression property ->
              "Property name=" + quote(property.propertyName());
          case ParsedFunctionExpression function ->
              "Function name="
                  + quote(function.functionName())
                  + " distinct="
                  + function.distinct();
          case ParsedLambdaExpression lambda ->
              "Lambda variables=" + quote(String.join(",", lambda.variableNames()));
          case ParsedSubqueryExpression subquery -> "Subquery type=" + subquery.subqueryType();
          case ParsedParameterExpression parameter -> "Parameter name=" + quote(parameter.name());
          case ParsedCaseExpression caseExpression ->
              "Case operand="
                  + caseExpression.caseOperand().isPresent()
                  + " alternatives="
                  + caseExpression.alternatives().size()
                  + " else="
                  + caseExpression.elseExpression().isPresent();
        };
    open(head + " raw=" + quote(expression.rawName()), expression.span());
    for (ParsedExpression child : expression.children()) {
      expression(child);
    }
    if (expression instanceof ParsedLambdaExpression lambda) {
      expression(lambda.body());
    }
    if (expression instanceof ParsedSubqueryExpression subquery) {
      patternElements(subquery.patternElements());
      optionalChild("where", subquery.where());
    }
    close();
  }

  private static String literal(LiteralValue value) {
    return switch (value) {
      case LiteralValue.NullValue ignored -> "NULL";
      case LiteralValue.BooleanValue bool -> "BOOL " + bool.value();
      case LiteralValue.Int32Value int32 -> "INT32 " + int32.value();
      case LiteralValue.Int64Value int64 -> "INT64 " + int64.value();
      case LiteralValue.Int128Value int128 -> "INT128 " + int128.value();
      case LiteralValue.Uint128Value uint128 -> "UINT128 " + uint128.value();
      case LiteralValue.DoubleValue real -> "DOUBLE " + real.value();
      case LiteralValue.StringValue string -> "STRING " + quote(string.value());
    };
  }

  private void open(String head, SourceSpan span) {
    line(
        "("
            + head
            + " @"
            + span.startOffset()
            + ".."
            + span.endOffset()
            + " "
            + span.line()
            + ":"
            + span.column());
    depth++;
  }

  private void close() {
    depth--;
    out.setLength(out.length() - 1);
    out.append(")\n");
  }

  private void line(String text) {
    out.repeat("  ", depth).append(text).append('\n');
  }

  private static String optional(Optional<String> value) {
    return value.map(AstRenderer::quote).orElse("-");
  }

  private static String quoted(List<String> values) {
    return values.stream().map(AstRenderer::quote).toList().toString();
  }

  /** JSON-style quoting so control characters and quotes stay visible and line-safe. */
  static String quote(String value) {
    StringBuilder quoted = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> quoted.append("\\\"");
        case '\\' -> quoted.append("\\\\");
        case '\n' -> quoted.append("\\n");
        case '\r' -> quoted.append("\\r");
        case '\t' -> quoted.append("\\t");
        default -> {
          if (c < 0x20) {
            quoted.append(String.format("\\u%04x", (int) c));
          } else {
            quoted.append(c);
          }
        }
      }
    }
    return quoted.append('"').toString();
  }
}
