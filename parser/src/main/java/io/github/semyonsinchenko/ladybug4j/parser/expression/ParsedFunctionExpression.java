package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code ParsedFunctionExpression}. Scalar and aggregate calls are both {@code FUNCTION} at
 * parse time. The name is as written, except native's fixed names: {@code COUNT} for any count
 * call, {@code COUNT_STAR} for {@code COUNT(*)}, and {@code CONTAINS}/{@code STARTS_WITH}/{@code
 * ENDS_WITH} for the string operators.
 *
 * <p>Two native facts about named arguments are kept separately, because native uses them for
 * different purposes:
 *
 * <ul>
 *   <li>{@link #optionalArgumentNames()} is native's {@code optionalArguments}: the names appended
 *       by {@code addOptionalParams}, in source order. Native consumes it by child index, so {@code
 *       struct_pack(a := 1, 2)} tries to name child 0 {@code a} and fails on child 1 with {@code
 *       Cannot infer field name for 2.}. When a named argument follows an unnamed one the list is
 *       shorter than the children, and the trailing children have no name. Use {@link
 *       #optionalArgumentName(int)} to read it that way.
 *   <li>{@link #childAliases()} is native's per-child alias, set by {@code
 *       transformFunctionParameterExpression} on the child that carried {@code name :=}. Entry
 *       {@code i} is the alias of child {@code i}, or the empty string when the child has none;
 *       {@link #childAlias(int)} returns {@code null} for that case. {@code UNION_VALUE} takes its
 *       member name from it, and it is what renders {@code size(x := [1])} as {@code SIZE(x)}. A
 *       struct literal field does not set it, because native's struct transform uses {@code
 *       addOptionalParams} without an alias.
 * </ul>
 */
public record ParsedFunctionExpression(
    String functionName,
    boolean distinct,
    List<ParsedExpression> children,
    List<String> optionalArgumentNames,
    List<String> childAliases,
    String rawName,
    SourceSpan span)
    implements ParsedExpression {

  public ParsedFunctionExpression {
    Objects.requireNonNull(functionName, "functionName");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
    children = List.copyOf(children);
    optionalArgumentNames = List.copyOf(optionalArgumentNames);
    childAliases = List.copyOf(childAliases);
    if (optionalArgumentNames.size() > children.size()) {
      throw new IllegalArgumentException(
          "optional argument names "
              + optionalArgumentNames.size()
              + " exceed the "
              + children.size()
              + " children");
    }
    if (childAliases.size() != children.size()) {
      throw new IllegalArgumentException(
          "child aliases "
              + childAliases.size()
              + " must match the "
              + children.size()
              + " children one to one");
    }
  }

  /** A call whose arguments carry no names or aliases, the common case. */
  public ParsedFunctionExpression(
      String functionName,
      boolean distinct,
      List<ParsedExpression> children,
      String rawName,
      SourceSpan span) {
    this(functionName, distinct, children, List.of(), unnamed(children), rawName, span);
  }

  /** A call with native's index-based optional names and no per-child alias. */
  public ParsedFunctionExpression(
      String functionName,
      boolean distinct,
      List<ParsedExpression> children,
      List<String> optionalArgumentNames,
      String rawName,
      SourceSpan span) {
    this(functionName, distinct, children, optionalArgumentNames, unnamed(children), rawName, span);
  }

  /**
   * Native's optional-argument name of child {@code childIndex}, or {@code null} when that child
   * has none.
   */
  public String optionalArgumentName(int childIndex) {
    Objects.checkIndex(childIndex, children.size());
    return childIndex < optionalArgumentNames.size() ? optionalArgumentNames.get(childIndex) : null;
  }

  /**
   * The native alias of child {@code childIndex}, or {@code null} when that child carried no {@code
   * name :=}.
   */
  public String childAlias(int childIndex) {
    Objects.checkIndex(childIndex, children.size());
    String alias = childAliases.get(childIndex);
    return alias.isEmpty() ? null : alias;
  }

  private static List<String> unnamed(List<ParsedExpression> children) {
    return Collections.nCopies(children.size(), "");
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.FUNCTION;
  }
}
