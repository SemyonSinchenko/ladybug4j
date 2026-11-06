package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.Determinism;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.SideEffect;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLambdaExpression;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A bound, typed, catalog-resolved expression mirroring the native {@code binder::Expression}
 * hierarchy of Ladybug {@code v0.22.1}.
 *
 * <p>Every expression carries its native unique name, logical type, nullability, and the source
 * span of the parsed construct it came from. Equality and hashing follow the unique name, as native
 * {@code ExpressionEquality} does, so two references to {@code c.ID} in one statement are equal.
 * {@link #render()} is native {@code Expression::toString}: the alias when one is set, otherwise
 * the expression's own rendering; renderings feed column names and diagnostics only.
 *
 * <p>Nullability is a Ladybug4j analysis fact and never changes native typing or naming.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}); safe to share between threads.
 */
public sealed interface BoundExpression {

  /**
   * The native {@code RECURSIVE_REL} type every path value carries. It is a bind-time marker only:
   * path values are a placeholder until change 114, so no plan produces a vector of this type and
   * its struct fields stay empty.
   */
  LogicalType RECURSIVE_REL =
      LogicalType.withExtraTypeInfo(
          LogicalTypeId.RECURSIVE_REL, new LogicalType.StructTypeInfo(List.of()));

  /** Native {@code Expression::getUniqueName}. */
  String uniqueName();

  /** Native {@code ExpressionType}. */
  ExpressionType expressionType();

  /** The native logical type. */
  LogicalType type();

  /** Whether evaluation can produce null. */
  boolean nullable();

  /** The span of the originating parsed construct on the query text. */
  SourceSpan span();

  /**
   * {@link SourceSpan#startOffset()} of {@link #span()}, for layers that may not depend on the
   * parser.
   */
  default int spanStartOffset() {
    return span().startOffset();
  }

  /** {@link SourceSpan#endOffset()} of {@link #span()}. */
  default int spanEndOffset() {
    return span().endOffset();
  }

  /** {@link SourceSpan#line()} of {@link #span()}. */
  default int spanLine() {
    return span().line();
  }

  /** {@link SourceSpan#column()} of {@link #span()}. */
  default int spanColumn() {
    return span().column();
  }

  /** The alias, or {@code null} when the expression has none. */
  String alias();

  /** Child expressions in native order. */
  List<BoundExpression> children();

  /** This expression with {@code alias} set, as native {@code Expression::setAlias}. */
  BoundExpression withAlias(String alias);

  /** Native {@code Expression::toString}: the alias, or the expression's own rendering. */
  default String render() {
    return alias() != null && !alias().isEmpty() ? alias() : renderInternal();
  }

  /** Native {@code toStringInternal}. */
  String renderInternal();

  /** Native {@code ExpressionUtil::toString}: child renderings joined by commas. */
  static String renderAll(List<BoundExpression> expressions) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < expressions.size(); i++) {
      out.append(i == 0 ? "" : ",").append(expressions.get(i).render());
    }
    return out.toString();
  }

  /** Native {@code ExpressionUtil::getUniqueName}: child unique names joined by commas. */
  static String uniqueNames(List<BoundExpression> expressions) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < expressions.size(); i++) {
      out.append(i == 0 ? "" : ",").append(expressions.get(i).uniqueName());
    }
    return out.toString();
  }

  /** The complete native value type of a node: {@code _ID}, {@code _LABEL}, then properties. */
  static LogicalType nodeValueType(List<PropertyExpression> properties) {
    List<LogicalType.StructField> fields = new ArrayList<>(properties.size() + 2);
    fields.add(new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID));
    fields.add(new LogicalType.StructField("_LABEL", LogicalType.STRING));
    for (PropertyExpression property : properties) {
      fields.add(new LogicalType.StructField(property.propertyName(), property.type()));
    }
    return LogicalType.node(fields);
  }

  /**
   * The complete native value type of a relationship: {@code _SRC}, {@code _DST}, {@code _LABEL},
   * {@code _ID}, then the other properties in their union order.
   */
  static LogicalType relValueType(
      List<PropertyExpression> properties, PropertyExpression internalId) {
    List<LogicalType.StructField> fields = new ArrayList<>(properties.size() + 3);
    fields.add(new LogicalType.StructField("_SRC", LogicalType.INTERNAL_ID));
    fields.add(new LogicalType.StructField("_DST", LogicalType.INTERNAL_ID));
    fields.add(new LogicalType.StructField("_LABEL", LogicalType.STRING));
    fields.add(new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID));
    for (PropertyExpression property : properties) {
      if (property != internalId && !property.isInternalId()) {
        fields.add(new LogicalType.StructField(property.propertyName(), property.type()));
      }
    }
    return LogicalType.rel(fields);
  }

  /**
   * A node pattern ({@code PATTERN} of type {@code NODE}): bound table entries sorted by table ID,
   * every property the entries define, the internal-ID property {@code _ID}, and the complete
   * native value type built once for the snapshot.
   */
  record NodeExpression(
      String uniqueName,
      String variableName,
      List<CatalogEntry> entries,
      List<PropertyExpression> properties,
      PropertyExpression internalId,
      LogicalType nodeType,
      BoundExpression label,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    public NodeExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(variableName, "variableName");
      entries = List.copyOf(entries);
      properties = List.copyOf(properties);
      Objects.requireNonNull(internalId, "internalId");
      Objects.requireNonNull(nodeType, "nodeType");
      Objects.requireNonNull(label, "label");
      Objects.requireNonNull(span, "span");
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.PATTERN;
    }

    @Override
    public LogicalType type() {
      return nodeType;
    }

    @Override
    public boolean nullable() {
      return false;
    }

    @Override
    public List<BoundExpression> children() {
      return List.of();
    }

    @Override
    public NodeExpression withAlias(String alias) {
      return new NodeExpression(
          uniqueName, variableName, entries, properties, internalId, nodeType, label, alias, span);
    }

    @Override
    public String renderInternal() {
      return variableName;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName.equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName.hashCode();
    }
  }

  /**
   * A relationship pattern: rel-group entries sorted by table ID, source and destination node
   * unique names after arrow normalization, the left and right node unique names as written, the
   * direction type, the undirected {@code _DIRECTION} variable's unique name, and every property
   * including {@code _ID}. A variable-length pattern additionally carries {@link RecursiveInfo} and
   * has native type {@code RECURSIVE_REL}; it is a bind-time marker and never a vector type here.
   */
  record RelExpression(
      String uniqueName,
      String variableName,
      List<CatalogEntry> entries,
      String srcNodeName,
      String dstNodeName,
      String leftNodeName,
      String rightNodeName,
      boolean undirected,
      String directionVariableName,
      List<PropertyExpression> properties,
      PropertyExpression internalId,
      LogicalType relType,
      BoundExpression label,
      Optional<RecursiveInfo> recursive,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    public RelExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(variableName, "variableName");
      entries = List.copyOf(entries);
      Objects.requireNonNull(srcNodeName, "srcNodeName");
      Objects.requireNonNull(dstNodeName, "dstNodeName");
      Objects.requireNonNull(leftNodeName, "leftNodeName");
      Objects.requireNonNull(rightNodeName, "rightNodeName");
      if (undirected != (directionVariableName != null)) {
        throw new IllegalArgumentException("only undirected rels carry a direction variable");
      }
      properties = List.copyOf(properties);
      Objects.requireNonNull(internalId, "internalId");
      Objects.requireNonNull(relType, "relType");
      Objects.requireNonNull(label, "label");
      Objects.requireNonNull(recursive, "recursive");
      Objects.requireNonNull(span, "span");
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.PATTERN;
    }

    @Override
    public LogicalType type() {
      return recursive.isPresent() ? RECURSIVE_REL : relType;
    }

    /** Whether this is a variable-length pattern. */
    public boolean isRecursive() {
      return recursive.isPresent();
    }

    @Override
    public boolean nullable() {
      return false;
    }

    @Override
    public List<BoundExpression> children() {
      return List.of();
    }

    @Override
    public RelExpression withAlias(String alias) {
      return new RelExpression(
          uniqueName,
          variableName,
          entries,
          srcNodeName,
          dstNodeName,
          leftNodeName,
          rightNodeName,
          undirected,
          directionVariableName,
          properties,
          internalId,
          relType,
          label,
          recursive,
          alias,
          span);
    }

    @Override
    public String renderInternal() {
      return variableName;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName.equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName.hashCode();
    }
  }

  /**
   * Native {@code PathExpression}: a named path over the pattern element's nodes and relationships,
   * in pattern order. Type {@code RECURSIVE_REL}; a path value is a placeholder until change 114,
   * so only {@code length} rewrites it.
   */
  record PathExpression(
      String uniqueName,
      String variableName,
      List<BoundExpression> elements,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    public PathExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(variableName, "variableName");
      elements = List.copyOf(elements);
      Objects.requireNonNull(span, "span");
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.PATH;
    }

    @Override
    public LogicalType type() {
      return RECURSIVE_REL;
    }

    @Override
    public boolean nullable() {
      return false;
    }

    @Override
    public List<BoundExpression> children() {
      return elements;
    }

    @Override
    public PathExpression withAlias(String alias) {
      return new PathExpression(uniqueName, variableName, elements, alias, span);
    }

    /** Native {@code PathExpression::toStringInternal}: the path variable name. */
    @Override
    public String renderInternal() {
      return variableName;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName.equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName.hashCode();
    }
  }

  /** The per-table facts of one property: whether the table defines it, and as which column. */
  record PropertyInfo(long tableId, boolean exists, boolean primaryKey, int propertyId) {}

  /**
   * A node or relationship property: unique name {@code <variableUniqueName>.<propertyName>}, the
   * catalog spelling of the property, and one {@link PropertyInfo} per bound table in table-ID
   * order. A table without the property reads it as null.
   */
  record PropertyExpression(
      String propertyName,
      String variableUniqueName,
      String rawVariableName,
      LogicalType type,
      List<PropertyInfo> infos,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    /** Native {@code InternalKeyword::ID}. */
    public static final String INTERNAL_ID = "_ID";

    public PropertyExpression {
      Objects.requireNonNull(propertyName, "propertyName");
      Objects.requireNonNull(variableUniqueName, "variableUniqueName");
      Objects.requireNonNull(rawVariableName, "rawVariableName");
      Objects.requireNonNull(type, "type");
      infos = List.copyOf(infos);
      Objects.requireNonNull(span, "span");
    }

    @Override
    public String uniqueName() {
      return variableUniqueName + "." + propertyName;
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.PROPERTY;
    }

    /** Whether this is the internal-ID property, which is never null. */
    public boolean isInternalId() {
      return propertyName.equals(INTERNAL_ID);
    }

    @Override
    public boolean nullable() {
      return !isInternalId();
    }

    @Override
    public List<BoundExpression> children() {
      return List.of();
    }

    @Override
    public PropertyExpression withAlias(String alias) {
      return new PropertyExpression(
          propertyName, variableUniqueName, rawVariableName, type, infos, alias, span);
    }

    /** The same property bound at another source location. */
    public PropertyExpression at(SourceSpan newSpan) {
      return new PropertyExpression(
          propertyName, variableUniqueName, rawVariableName, type, infos, alias, newSpan);
    }

    @Override
    public String renderInternal() {
      return rawVariableName + "." + propertyName;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName().equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName().hashCode();
    }
  }

  /** A typed constant. A null literal of type {@code ANY} may take any type statically. */
  record LiteralExpression(
      String uniqueName, BoundValue value, LogicalType type, String alias, SourceSpan span)
      implements BoundExpression {

    public LiteralExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(value, "value");
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(span, "span");
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.LITERAL;
    }

    /** Whether this is a null literal. */
    public boolean isNull() {
      return value instanceof BoundValue.NullValue;
    }

    @Override
    public boolean nullable() {
      return isNull();
    }

    @Override
    public List<BoundExpression> children() {
      return List.of();
    }

    @Override
    public LiteralExpression withAlias(String alias) {
      return new LiteralExpression(uniqueName, value, type, alias, span);
    }

    /** Native {@code LiteralExpression::cast} of a type-changeable (null) literal. */
    public LiteralExpression withType(LogicalType newType) {
      return new LiteralExpression(uniqueName, value, newType, alias, span);
    }

    @Override
    public String renderInternal() {
      return value.render();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName.equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName.hashCode();
    }
  }

  /**
   * A scalar function or operator: comparisons, {@code AND}, {@code IS_NOT_NULL} (each with its
   * native expression type), and named functions ({@code FUNCTION}). The native function name is
   * the resolved overload's, so {@code DATE(...)} renders as {@code TO_DATE(...)}.
   */
  record ScalarFunctionExpression(
      ExpressionType expressionType,
      FunctionOverload overload,
      List<BoundExpression> children,
      LogicalType type,
      boolean nullable,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    public ScalarFunctionExpression {
      Objects.requireNonNull(expressionType, "expressionType");
      Objects.requireNonNull(overload, "overload");
      children = List.copyOf(children);
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(span, "span");
    }

    /** Native {@code ScalarFunctionExpression::getUniqueName}. */
    @Override
    public String uniqueName() {
      return overload.name() + "(" + BoundExpression.uniqueNames(children) + ")";
    }

    /** The resolved overload's determinism, for folding and optimizer legality. */
    public Determinism determinism() {
      return overload.determinism();
    }

    /** The resolved overload's side effects, for folding and optimizer legality. */
    public SideEffect sideEffect() {
      return overload.sideEffect();
    }

    @Override
    public ScalarFunctionExpression withAlias(String alias) {
      return new ScalarFunctionExpression(
          expressionType, overload, children, type, nullable, alias, span);
    }

    @Override
    public String renderInternal() {
      return overload.name() + "(" + BoundExpression.renderAll(children) + ")";
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName().equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName().hashCode();
    }
  }

  /**
   * An aggregate function. A zero-argument aggregate ({@code COUNT_STAR}) carries a
   * counter-prefixed unique name; others are named by their children, so equal aggregates are equal
   * expressions.
   */
  record AggregateFunctionExpression(
      String uniqueName,
      FunctionOverload overload,
      List<BoundExpression> children,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    public AggregateFunctionExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(overload, "overload");
      children = List.copyOf(children);
      Objects.requireNonNull(span, "span");
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.AGGREGATE_FUNCTION;
    }

    @Override
    public LogicalType type() {
      return LogicalType.of(overload.returnType());
    }

    /**
     * {@code COUNT} and {@code COUNT_STAR} never return null; every other aggregate returns null
     * when it saw no non-null argument.
     */
    @Override
    public boolean nullable() {
      return !overload.name().equals("COUNT") && !overload.name().equals("COUNT_STAR");
    }

    /** Whether the aggregate consumes distinct input values only. */
    public boolean distinct() {
      return overload.distinct();
    }

    /** The resolved overload's determinism. */
    public Determinism determinism() {
      return overload.determinism();
    }

    /** The resolved overload's side effects. */
    public SideEffect sideEffect() {
      return overload.sideEffect();
    }

    @Override
    public AggregateFunctionExpression withAlias(String alias) {
      return new AggregateFunctionExpression(uniqueName, overload, children, alias, span);
    }

    @Override
    public String renderInternal() {
      return overload.name()
          + "("
          + (overload.distinct() ? "DISTINCT " : "")
          + BoundExpression.renderAll(children)
          + ")";
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName.equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName.hashCode();
    }
  }

  /**
   * A list lambda's variable, native {@code VariableExpression} from {@code
   * Binder::createVariable}: it denotes the current element of the list the lambda runs over, so it
   * has the list's complete child type and is valid only inside the lambda body. Its alias is the
   * variable name.
   */
  record VariableExpression(
      String uniqueName, String variableName, LogicalType type, String alias, SourceSpan span)
      implements BoundExpression {

    public VariableExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(variableName, "variableName");
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(span, "span");
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.VARIABLE;
    }

    /** A list element may be null. */
    @Override
    public boolean nullable() {
      return true;
    }

    @Override
    public List<BoundExpression> children() {
      return List.of();
    }

    @Override
    public VariableExpression withAlias(String alias) {
      return new VariableExpression(uniqueName, variableName, type, alias, span);
    }

    @Override
    public String renderInternal() {
      return variableName;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName.equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName.hashCode();
    }
  }

  /**
   * A lambda argument, native {@code LambdaExpression}: named by its parsed text, typed by its body
   * once the list lambda function binds it. An unbound lambda (no body yet) has type {@code ANY}.
   * Its only child is the body, so expression walkers see the parent-row values the body captures;
   * the variables appear only inside it.
   */
  record LambdaExpression(
      String uniqueName,
      String rawName,
      ParsedLambdaExpression parsed,
      List<VariableExpression> variables,
      BoundExpression body,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    /**
     * {@code parsed} is the parser node of an unbound lambda, which its list lambda function binds;
     * a bound lambda drops it, so no parser AST stays reachable from a bound statement.
     */
    public LambdaExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(rawName, "rawName");
      variables = List.copyOf(variables);
      Objects.requireNonNull(span, "span");
      if ((parsed == null) == (body == null)) {
        throw new IllegalArgumentException("a lambda has either its parser node or its body");
      }
    }

    /** Whether the body has been bound. */
    public boolean isBound() {
      return body != null;
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.LAMBDA;
    }

    @Override
    public LogicalType type() {
      return body == null ? LogicalType.ANY : body.type();
    }

    @Override
    public boolean nullable() {
      return body == null || body.nullable();
    }

    @Override
    public List<BoundExpression> children() {
      return body == null ? List.of() : List.of(body);
    }

    @Override
    public LambdaExpression withAlias(String alias) {
      return new LambdaExpression(uniqueName, rawName, parsed, variables, body, alias, span);
    }

    /** This lambda with its bound variables and body. */
    public LambdaExpression bound(
        List<VariableExpression> boundVariables, BoundExpression boundBody) {
      return new LambdaExpression(
          uniqueName, rawName, null, boundVariables, boundBody, alias, span);
    }

    @Override
    public String renderInternal() {
      return rawName;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BoundExpression that && uniqueName.equals(that.uniqueName());
    }

    @Override
    public int hashCode() {
      return uniqueName.hashCode();
    }
  }
}
