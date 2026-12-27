package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;

/**
 * Native {@code parser::ParsedExpression}: an immutable, unbound expression tree.
 *
 * <p>{@link #rawName()} is the name the native transformer derives for the expression, which later
 * becomes the default result column name; it is built by the native rules (token text including
 * whitespace and comments for some forms), never by normalizing text. Native {@code toString()}
 * returns the raw name. Unlike native, the projection alias lives on {@code ProjectionItem} so
 * expressions stay immutable and shareable. Child lists are unmodifiable.
 */
public sealed interface ParsedExpression
    permits ParsedOperatorExpression,
        ParsedLiteralExpression,
        ParsedVariableExpression,
        ParsedPropertyExpression,
        ParsedFunctionExpression,
        ParsedLambdaExpression,
        ParsedSubqueryExpression,
        ParsedCaseExpression,
        ParsedParameterExpression {

  ExpressionType type();

  String rawName();

  List<ParsedExpression> children();

  SourceSpan span();
}
