package io.github.semyonsinchenko.ladybug4j.binder.bound;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.model.Determinism;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.model.SubqueryType;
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

  /**
   * The element type of a {@code RECURSIVE_REL} path's field {@code field}: 0 for {@code _NODES}, 1
   * for {@code _RELS}.
   */
  static LogicalType pathElementType(LogicalType path, int field) {
    LogicalType list =
        ((LogicalType.StructTypeInfo) path.extraTypeInfo()).fields().get(field).type();
    return ((LogicalType.ListTypeInfo) list.extraTypeInfo()).child();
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
   * native value type built once for the snapshot. {@code optional} marks a node first bound by an
   * {@code OPTIONAL MATCH}: it, its value and its internal ID may be null. Native tracks no binder
   * nullability, so the flag changes no type.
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
      SourceSpan span,
      boolean optional)
      implements BoundExpression {

    /** A node bound by a plain {@code MATCH}. */
    public NodeExpression(
        String uniqueName,
        String variableName,
        List<CatalogEntry> entries,
        List<PropertyExpression> properties,
        PropertyExpression internalId,
        LogicalType nodeType,
        BoundExpression label,
        String alias,
        SourceSpan span) {
      this(
          uniqueName,
          variableName,
          entries,
          properties,
          internalId,
          nodeType,
          label,
          alias,
          span,
          false);
    }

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
      return optional;
    }

    @Override
    public List<BoundExpression> children() {
      return List.of();
    }

    @Override
    public NodeExpression withAlias(String alias) {
      return new NodeExpression(
          uniqueName,
          variableName,
          entries,
          properties,
          internalId,
          nodeType,
          label,
          alias,
          span,
          optional);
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
   * has its native {@code RECURSIVE_REL} value type, {@link RecursiveInfo#valueType()}. {@code
   * optional} marks a relationship first bound by an {@code OPTIONAL MATCH}, as for {@link
   * NodeExpression}.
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
      SourceSpan span,
      boolean optional)
      implements BoundExpression {

    /** A relationship bound by a plain {@code MATCH}. */
    public RelExpression(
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
        SourceSpan span) {
      this(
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
          span,
          false);
    }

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
      return recursive.isPresent() ? recursive.get().valueType() : relType;
    }

    /** Whether this is a variable-length pattern. */
    public boolean isRecursive() {
      return recursive.isPresent();
    }

    /**
     * Native {@code RelExpression::getDirectionExpr} of an undirected relationship, modelled as a
     * {@code BOOL} pseudo-property {@code _DIRECTION} that no table stores, so it travels through
     * projections, joins and aggregates as the relationship's properties do: true where the edge
     * read is stored from this pattern's destination to its source, so the value's {@code
     * _SRC}/{@code _DST} swap. The extend that binds the relationship writes it.
     */
    public PropertyExpression direction() {
      if (!undirected || isRecursive()) {
        throw new IllegalStateException(
            "only a non-recursive undirected relationship has a direction: " + uniqueName);
      }
      List<PropertyInfo> infos = new ArrayList<>(entries.size());
      for (CatalogEntry entry : entries) {
        infos.add(new PropertyInfo(entry.oid().value(), false, false, -1));
      }
      return new PropertyExpression(
          PropertyExpression.DIRECTION,
          uniqueName,
          variableName,
          LogicalType.BOOL,
          infos,
          null,
          span,
          optional);
    }

    @Override
    public boolean nullable() {
      return optional;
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
          span,
          optional);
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
   * in pattern order, with the native {@code RECURSIVE_REL} type {@code createPath} builds: node
   * fields are the union by exact name, in first-seen order, of every node value's fields and every
   * recursive relationship's intermediate node fields; relationship fields likewise over fixed
   * relationship values and recursive relationships. {@code conflict} names a field two segments
   * declare with different types, which native leaves undefined; it is {@code null} when there is
   * none, and a value use of the path fails on it.
   */
  record PathExpression(
      String uniqueName,
      String variableName,
      List<BoundExpression> elements,
      LogicalType type,
      String conflict,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    public PathExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(variableName, "variableName");
      elements = List.copyOf(elements);
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(span, "span");
    }

    /** The path over {@code elements}, with its field union computed once. */
    public static PathExpression of(
        String uniqueName,
        String variableName,
        List<BoundExpression> elements,
        String alias,
        SourceSpan span) {
      List<LogicalType.StructField> nodeFields = new ArrayList<>();
      List<LogicalType.StructField> relFields = new ArrayList<>();
      StringBuilder conflict = new StringBuilder();
      for (BoundExpression element : elements) {
        if (element instanceof NodeExpression node) {
          union(nodeFields, node.type(), variableName, conflict);
        } else if (element instanceof RelExpression rel && rel.recursive().isPresent()) {
          union(nodeFields, rel.recursive().get().nodeValueType(), variableName, conflict);
          union(relFields, rel.recursive().get().relValueType(), variableName, conflict);
        } else if (element instanceof RelExpression rel) {
          union(relFields, rel.type(), variableName, conflict);
        } else {
          throw new IllegalArgumentException("a path element is a node or relationship pattern");
        }
      }
      if (relFields.isEmpty()) {
        // A node-only path: its _RELS list is always empty, and its element type takes the base
        // relationship fields so the path is a complete value that path functions accept.
        relFields.add(
            new LogicalType.StructField("_SRC", LogicalType.of(LogicalTypeId.INTERNAL_ID)));
        relFields.add(
            new LogicalType.StructField("_DST", LogicalType.of(LogicalTypeId.INTERNAL_ID)));
        relFields.add(new LogicalType.StructField("_LABEL", LogicalType.STRING));
        relFields.add(
            new LogicalType.StructField("_ID", LogicalType.of(LogicalTypeId.INTERNAL_ID)));
      }
      LogicalType type =
          LogicalType.recursiveRel(LogicalType.node(nodeFields), LogicalType.rel(relFields));
      return new PathExpression(
          uniqueName,
          variableName,
          elements,
          type,
          conflict.isEmpty() ? null : conflict.toString(),
          alias,
          span);
    }

    /** Native {@code extraFieldFromStructType}: append each field whose exact name is new. */
    private static void union(
        List<LogicalType.StructField> fields,
        LogicalType value,
        String path,
        StringBuilder conflict) {
      for (LogicalType.StructField field :
          ((LogicalType.StructTypeInfo) value.extraTypeInfo()).fields()) {
        LogicalType.StructField existing = null;
        for (LogicalType.StructField present : fields) {
          if (present.name().equals(field.name())) {
            existing = present;
            break;
          }
        }
        if (existing == null) {
          fields.add(field);
        } else if (!existing.type().equals(field.type()) && conflict.isEmpty()) {
          conflict
              .append("path ")
              .append(path)
              .append(" declares field ")
              .append(field.name())
              .append(" as ")
              .append(existing.type())
              .append(" and ")
              .append(field.type());
        }
      }
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.PATH;
    }

    /** A path of an optional leg is null when the leg does not match. */
    @Override
    public boolean nullable() {
      for (BoundExpression element : elements) {
        if (element.nullable()) {
          return true;
        }
      }
      return false;
    }

    @Override
    public List<BoundExpression> children() {
      return elements;
    }

    @Override
    public PathExpression withAlias(String alias) {
      return new PathExpression(uniqueName, variableName, elements, type, conflict, alias, span);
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
   * order. A table without the property reads it as null. {@code optionalVariable} marks a property
   * of a variable first bound by an {@code OPTIONAL MATCH}, whose internal ID may then be null. The
   * unique name is computed once at construction: plan enumeration compares and hashes properties
   * by it many times per candidate plan.
   */
  record PropertyExpression(
      String propertyName,
      String variableUniqueName,
      String rawVariableName,
      LogicalType type,
      List<PropertyInfo> infos,
      String alias,
      SourceSpan span,
      boolean optionalVariable,
      String uniqueName)
      implements BoundExpression {

    /** A property, its unique name derived from the variable's and the property's names. */
    public PropertyExpression(
        String propertyName,
        String variableUniqueName,
        String rawVariableName,
        LogicalType type,
        List<PropertyInfo> infos,
        String alias,
        SourceSpan span,
        boolean optionalVariable) {
      this(
          propertyName,
          variableUniqueName,
          rawVariableName,
          type,
          infos,
          alias,
          span,
          optionalVariable,
          variableUniqueName + "." + propertyName);
    }

    /** A property of a variable bound by a plain {@code MATCH}. */
    public PropertyExpression(
        String propertyName,
        String variableUniqueName,
        String rawVariableName,
        LogicalType type,
        List<PropertyInfo> infos,
        String alias,
        SourceSpan span) {
      this(propertyName, variableUniqueName, rawVariableName, type, infos, alias, span, false);
    }

    /** Native {@code InternalKeyword::ID}. */
    public static final String INTERNAL_ID = "_ID";

    /** Native {@code InternalKeyword::DIRECTION}: see {@link RelExpression#direction()}. */
    public static final String DIRECTION = "_DIRECTION";

    public PropertyExpression {
      Objects.requireNonNull(propertyName, "propertyName");
      Objects.requireNonNull(variableUniqueName, "variableUniqueName");
      Objects.requireNonNull(rawVariableName, "rawVariableName");
      Objects.requireNonNull(type, "type");
      infos = List.copyOf(infos);
      Objects.requireNonNull(span, "span");
      if (uniqueName.length() != variableUniqueName.length() + 1 + propertyName.length()
          || !uniqueName.startsWith(variableUniqueName)
          || uniqueName.charAt(variableUniqueName.length()) != '.'
          || !uniqueName.endsWith(propertyName)) {
        throw new IllegalArgumentException("uniqueName " + uniqueName);
      }
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.PROPERTY;
    }

    /**
     * Native {@code PropertyExpression::hasProperty(tableID)}: whether table {@code tableId} stores
     * this property. The infos keep every table bound before label pruning, so a pruned variable's
     * properties may list tables the variable no longer has.
     */
    public boolean existsIn(long tableId) {
      for (PropertyInfo info : infos) {
        if (info.tableId() == tableId) {
          return info.exists();
        }
      }
      return false;
    }

    /** Whether this is the internal-ID property, null only for an optional variable. */
    public boolean isInternalId() {
      return propertyName.equals(INTERNAL_ID);
    }

    /**
     * Whether this is an undirected relationship's direction, {@link RelExpression#direction()}.
     */
    public boolean isDirection() {
      return propertyName.equals(DIRECTION);
    }

    @Override
    public boolean nullable() {
      return optionalVariable || !isInternalId();
    }

    /** The same property of a variable first bound by an {@code OPTIONAL MATCH}. */
    public PropertyExpression ofOptionalVariable() {
      return new PropertyExpression(
          propertyName, variableUniqueName, rawVariableName, type, infos, alias, span, true);
    }

    @Override
    public List<BoundExpression> children() {
      return List.of();
    }

    @Override
    public PropertyExpression withAlias(String alias) {
      return new PropertyExpression(
          propertyName,
          variableUniqueName,
          rawVariableName,
          type,
          infos,
          alias,
          span,
          optionalVariable);
    }

    /**
     * The same property rendered over {@code variableName}, the name the query wrote: after {@code
     * WITH n AS m}, {@code m.id} names its column {@code m.id}, where native renders the original
     * variable's name. A name that differs only in case keeps the variable's spelling, as native
     * renders {@code P.ID} over {@code p}. The unique name, and so equality, stays the variable's.
     */
    public PropertyExpression writtenAs(String variableName) {
      if (io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames.equal(
          variableName, rawVariableName)) {
        return this;
      }
      return new PropertyExpression(
          propertyName,
          variableUniqueName,
          variableName,
          type,
          infos,
          alias,
          span,
          optionalVariable,
          uniqueName);
    }

    /** The same property over {@code newInfos}, the tables its variable now binds. */
    public PropertyExpression withInfos(List<PropertyInfo> newInfos) {
      return new PropertyExpression(
          propertyName,
          variableUniqueName,
          rawVariableName,
          type,
          newInfos,
          alias,
          span,
          optionalVariable,
          uniqueName);
    }

    /** The same property bound at another source location. */
    public PropertyExpression at(SourceSpan newSpan) {
      return new PropertyExpression(
          propertyName,
          variableUniqueName,
          rawVariableName,
          type,
          infos,
          alias,
          newSpan,
          optionalVariable);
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
   *
   * <p>{@code fixedRendering}, when not {@code null}, replaces the rendering of a rewrite that
   * stands for another call (the empty-needle {@code CONTAINS}) without giving it an alias: an
   * alias would make an unaliased {@code WITH} item pass the alias check.
   */
  record ScalarFunctionExpression(
      ExpressionType expressionType,
      FunctionOverload overload,
      List<BoundExpression> children,
      LogicalType type,
      boolean nullable,
      String alias,
      SourceSpan span,
      String fixedUniqueName,
      String fixedRendering)
      implements BoundExpression {

    public ScalarFunctionExpression {
      Objects.requireNonNull(expressionType, "expressionType");
      Objects.requireNonNull(overload, "overload");
      children = List.copyOf(children);
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(span, "span");
    }

    /** A function named by its overload and children, as native names it. */
    public ScalarFunctionExpression(
        ExpressionType expressionType,
        FunctionOverload overload,
        List<BoundExpression> children,
        LogicalType type,
        boolean nullable,
        String alias,
        SourceSpan span) {
      this(expressionType, overload, children, type, nullable, alias, span, null, null);
    }

    /** A function under the unique name native {@code Expression::setUniqueName} gave it. */
    public ScalarFunctionExpression(
        ExpressionType expressionType,
        FunctionOverload overload,
        List<BoundExpression> children,
        LogicalType type,
        boolean nullable,
        String alias,
        SourceSpan span,
        String fixedUniqueName) {
      this(expressionType, overload, children, type, nullable, alias, span, fixedUniqueName, null);
    }

    /**
     * Native {@code ScalarFunctionExpression::getUniqueName}, or the name native {@code
     * Expression::setUniqueName} gave it: a subquery's {@code EXISTS} projection takes the
     * subquery's name.
     */
    @Override
    public String uniqueName() {
      if (fixedUniqueName != null) {
        return fixedUniqueName;
      }
      if (isCast()) {
        return "CAST(" + BoundExpression.uniqueNames(children) + ", " + type + ")";
      }
      return overload.name() + "(" + BoundExpression.uniqueNames(children) + ")";
    }

    /**
     * Whether this is native's {@code CAST} function, which renders its target type after the
     * argument: {@code CAST(n.i8, INT64)}.
     */
    public boolean isCast() {
      return overload.name().equals("CAST");
    }

    /**
     * The non-null {@code CAST} of {@code child} to {@code type} through the cast overload {@code
     * cast}, under {@code uniqueName} and at {@code child}'s source position: an optimizer rewrite
     * that restores an output column's type and name.
     */
    public static ScalarFunctionExpression castOf(
        BoundExpression child, FunctionOverload cast, LogicalType type, String uniqueName) {
      return new ScalarFunctionExpression(
          ExpressionType.FUNCTION,
          cast,
          List.of(child),
          type,
          false,
          null,
          child.span(),
          uniqueName);
    }

    /** This function under {@code name}, as native {@code Expression::setUniqueName}. */
    public ScalarFunctionExpression withUniqueName(String name) {
      return new ScalarFunctionExpression(
          expressionType, overload, children, type, nullable, alias, span, name, fixedRendering);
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
          expressionType,
          overload,
          children,
          type,
          nullable,
          alias,
          span,
          fixedUniqueName,
          fixedRendering);
    }

    @Override
    public String renderInternal() {
      if (fixedRendering != null) {
        return fixedRendering;
      }
      if (isCast()) {
        return "CAST(" + BoundExpression.renderAll(children) + ", " + type + ")";
      }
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

    /**
     * The overload's return type; {@code COLLECT} returns a list of its argument's type, and a
     * built-in aggregate over a decimal derives its decimal result from the argument.
     */
    @Override
    public LogicalType type() {
      if (overload.name().equals("COLLECT")) {
        return LogicalType.list(children.getFirst().type());
      }
      if (overload.returnType() == LogicalTypeId.DECIMAL
          && overload.scalarImplementation() != ScalarImplementation.PLUGIN) {
        return AggregateKind.of(overload).decimalResult(children.getFirst().type());
      }
      return LogicalType.of(overload.returnType());
    }

    /**
     * {@code COUNT} and {@code COUNT_STAR} never return null and {@code COLLECT} returns an empty
     * list; every other aggregate returns null when it saw no non-null argument.
     */
    @Override
    public boolean nullable() {
      return !overload.name().equals("COUNT")
          && !overload.name().equals("COUNT_STAR")
          && !overload.name().equals("COLLECT");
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

    /**
     * An aggregate at this one's alias and source position under {@code uniqueName}, applying
     * {@code overload} to {@code children}: an optimizer rewrite's partial or merge aggregate.
     */
    public AggregateFunctionExpression rebound(
        String uniqueName, FunctionOverload overload, List<BoundExpression> children) {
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

    /**
     * A variable an optimizer rewrite introduces, at the source position of {@code origin}: an
     * operator's derived column such as an extension's degree column.
     */
    public static VariableExpression derived(
        String uniqueName, String variableName, LogicalType type, BoundExpression origin) {
      return new VariableExpression(uniqueName, variableName, type, null, origin.span());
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
   * A query parameter, native {@code ParameterExpression}. It holds no value: the value travels per
   * execution, indexed by {@code index}, the position of {@code name} in the parsed statement's
   * parameter names. The type is the supplied value's type, or {@code ANY} for an untyped null
   * until a static cast retypes it, as native {@code ParameterExpression::cast} does. {@code
   * nullable} holds exactly for an untyped null, so it depends on the parameter signature only.
   * Unique name and rendering are native's {@code $<name>}.
   */
  record ParameterExpression(
      String name, int index, LogicalType type, boolean nullable, String alias, SourceSpan span)
      implements BoundExpression {

    public ParameterExpression {
      Objects.requireNonNull(name, "name");
      if (index < 0) {
        throw new IllegalArgumentException("negative parameter index: " + index);
      }
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(span, "span");
    }

    @Override
    public String uniqueName() {
      return "$" + name;
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.PARAMETER;
    }

    @Override
    public List<BoundExpression> children() {
      return List.of();
    }

    @Override
    public ParameterExpression withAlias(String alias) {
      return new ParameterExpression(name, index, type, nullable, alias, span);
    }

    /** Native {@code ParameterExpression::cast} of an {@code ANY} (untyped null) parameter. */
    public ParameterExpression withType(LogicalType newType) {
      if (type.id() != LogicalTypeId.ANY) {
        throw new IllegalStateException("only an ANY parameter changes its type: " + this);
      }
      return new ParameterExpression(name, index, newType, nullable, alias, span);
    }

    @Override
    public String renderInternal() {
      return "$" + name;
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
   * A lambda argument, native {@code LambdaExpression}: named by its parsed text, typed by its body
   * once the list lambda function binds it. An unbound lambda (no body yet) has type {@code ANY}.
   * Its only child is the body, so expression walkers see the parent-row values the body captures;
   * the variables appear only inside it.
   */
  record LambdaExpression(
      String uniqueName,
      String rawName,
      UnboundLambdaBody parsed,
      List<VariableExpression> variables,
      BoundExpression body,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    /**
     * {@code parsed} is the opaque parsed body of an unbound lambda, which its list lambda function
     * binds; a bound lambda drops it, so no parser node stays reachable from a bound statement.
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

  /**
   * An {@code EXISTS} or {@code COUNT} subquery, native {@code SubqueryExpression}: its query graph
   * collection, its predicate ({@code null} without one), the {@code COUNT_STAR} aggregate over its
   * matches, and the projection that replaces it once planned: that aggregate for {@code COUNT},
   * and that aggregate {@code > 0} for {@code EXISTS}. The projection carries the subquery's unique
   * name, so the planned column reads under the subquery's name. A subquery is never null and never
   * constant.
   *
   * <p>As native's visitor, the children are the internal IDs of every query node, outer and inner,
   * then the predicate; the aggregate and projection are not children.
   */
  record SubqueryExpression(
      String uniqueName,
      String rawName,
      SubqueryType subqueryType,
      QueryGraphCollection collection,
      BoundExpression predicate,
      AggregateFunctionExpression countStar,
      BoundExpression projection,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    public SubqueryExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      Objects.requireNonNull(rawName, "rawName");
      Objects.requireNonNull(subqueryType, "subqueryType");
      Objects.requireNonNull(collection, "collection");
      Objects.requireNonNull(countStar, "countStar");
      Objects.requireNonNull(projection, "projection");
      Objects.requireNonNull(span, "span");
      if (!projection.uniqueName().equals(uniqueName)) {
        throw new IllegalArgumentException(
            "the projection " + projection.uniqueName() + " must carry the name " + uniqueName);
      }
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.SUBQUERY;
    }

    @Override
    public LogicalType type() {
      return subqueryType == SubqueryType.COUNT ? LogicalType.INT64 : LogicalType.BOOL;
    }

    @Override
    public boolean nullable() {
      return false;
    }

    /** Every query node of the collection, graph by graph, in native order. */
    public List<NodeExpression> queryNodes() {
      List<NodeExpression> nodes = new ArrayList<>();
      for (QueryGraph graph : collection.graphs()) {
        nodes.addAll(graph.nodes());
      }
      return nodes;
    }

    /** Every query relationship of the collection, graph by graph, in native order. */
    public List<RelExpression> queryRels() {
      List<RelExpression> rels = new ArrayList<>();
      for (QueryGraph graph : collection.graphs()) {
        rels.addAll(graph.rels());
      }
      return rels;
    }

    /** The predicate, if the subquery has one. */
    public Optional<BoundExpression> where() {
      return Optional.ofNullable(predicate);
    }

    @Override
    public List<BoundExpression> children() {
      List<BoundExpression> children = new ArrayList<>();
      for (NodeExpression node : queryNodes()) {
        children.add(node.internalId());
      }
      if (predicate != null) {
        children.add(predicate);
      }
      return children;
    }

    @Override
    public SubqueryExpression withAlias(String alias) {
      return new SubqueryExpression(
          uniqueName,
          rawName,
          subqueryType,
          collection,
          predicate,
          countStar,
          projection,
          alias,
          span);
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

  /**
   * Native {@code CaseExpression}: alternatives tried in order, each a {@code BOOL} condition and a
   * result of {@link #type()}, then the ELSE, which is a typed null literal when the query has
   * none. A simple {@code CASE x WHEN v} is bound as the condition {@code EQUALS(x, v)}.
   *
   * <p>The children are, as native's children collector lists them, each alternative's condition
   * and result, then the ELSE. Nullable when any result or the ELSE is.
   */
  record CaseExpression(
      String uniqueName,
      List<Alternative> alternatives,
      BoundExpression elseExpression,
      LogicalType type,
      String alias,
      SourceSpan span)
      implements BoundExpression {

    /** One {@code WHEN condition THEN result}. */
    public record Alternative(BoundExpression when, BoundExpression then) {
      public Alternative {
        Objects.requireNonNull(when, "when");
        Objects.requireNonNull(then, "then");
      }
    }

    public CaseExpression {
      Objects.requireNonNull(uniqueName, "uniqueName");
      alternatives = List.copyOf(alternatives);
      Objects.requireNonNull(elseExpression, "elseExpression");
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(span, "span");
      if (alternatives.isEmpty()) {
        throw new IllegalArgumentException("a CASE needs an alternative");
      }
    }

    @Override
    public ExpressionType expressionType() {
      return ExpressionType.CASE_ELSE;
    }

    @Override
    public boolean nullable() {
      if (elseExpression.nullable()) {
        return true;
      }
      for (Alternative alternative : alternatives) {
        if (alternative.then().nullable()) {
          return true;
        }
      }
      return false;
    }

    @Override
    public List<BoundExpression> children() {
      List<BoundExpression> children = new ArrayList<>(2 * alternatives.size() + 1);
      for (Alternative alternative : alternatives) {
        children.add(alternative.when());
        children.add(alternative.then());
      }
      children.add(elseExpression);
      return children;
    }

    /** This CASE over {@code children} in {@link #children()} order, keeping everything else. */
    public CaseExpression withChildren(List<BoundExpression> children) {
      if (children.size() != 2 * alternatives.size() + 1) {
        throw new IllegalArgumentException(
            "a CASE with " + alternatives.size() + " alternatives has " + children.size());
      }
      List<Alternative> replaced = new ArrayList<>(alternatives.size());
      for (int i = 0; i < alternatives.size(); i++) {
        replaced.add(new Alternative(children.get(2 * i), children.get(2 * i + 1)));
      }
      return new CaseExpression(uniqueName, replaced, children.getLast(), type, alias, span);
    }

    @Override
    public CaseExpression withAlias(String alias) {
      return new CaseExpression(uniqueName, alternatives, elseExpression, type, alias, span);
    }

    /** Native {@code toStringInternal}: no separator between alternatives and no {@code END}. */
    @Override
    public String renderInternal() {
      StringBuilder out = new StringBuilder("CASE ");
      for (Alternative alternative : alternatives) {
        out.append("WHEN ")
            .append(alternative.when().render())
            .append(" THEN ")
            .append(alternative.then().render());
      }
      return out.append(" ELSE ").append(elseExpression.render()).toString();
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
