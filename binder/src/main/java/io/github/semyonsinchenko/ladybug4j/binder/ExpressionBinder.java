package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.FunctionMismatchException;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.RewriteFunctionSet;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.UnsupportedBuiltin;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionConversionException;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedOperatorExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Port of native {@code ExpressionBinder} and {@code src/binder/bind_expression} at {@code v0.22.1}
 * for the supported subset. Binding follows native call order exactly, because unique names come
 * from one per-statement counter: a construct outside the subset still binds its children first so
 * a native error inside them keeps precedence over the unsupported-feature diagnostic.
 */
final class ExpressionBinder {

  static final String BINDER = "Binder exception: ";
  static final String CATALOG = "Catalog exception: ";

  private final BindingState state;

  ExpressionBinder(BindingState state) {
    this.state = state;
  }

  /** Native {@code ExpressionBinder::bindExpression}: bind, simplify, then fold constants. */
  BoundExpression bind(ParsedExpression parsed) {
    if (state.bindOrderByAfterAggregate && state.scope.contains(parsed.rawName())) {
      return state.scope.get(parsed.rawName());
    }
    BoundExpression expression =
        switch (parsed) {
          case ParsedOperatorExpression operator -> bindOperator(operator);
          case ParsedFunctionExpression function -> bindFunction(function);
          case ParsedPropertyExpression property -> bindProperty(property);
          case ParsedLiteralExpression literal -> bindLiteral(literal);
          case ParsedVariableExpression variable -> bindVariable(variable);
        };
    expression = simplify(expression);
    if (needsFold(expression)) {
      return fold(expression);
    }
    return expression;
  }

  /** Native {@code Binder::bindWhereExpression}. */
  BoundExpression bindWhere(ParsedExpression parsed) {
    BoundExpression predicate = bind(parsed);
    requireNotResultOnly(predicate, "WHERE predicate");
    return implicitCast(predicate, LogicalType.BOOL);
  }

  private BoundExpression bindOperator(ParsedOperatorExpression parsed) {
    List<BoundExpression> children = new ArrayList<>();
    for (ParsedExpression child : parsed.children()) {
      BoundExpression bound = bind(child);
      requireNotResultOnly(bound, parsed.type() + " operand");
      children.add(bound);
    }
    return switch (parsed.type()) {
      case AND -> bindAnd(children, parsed.span());
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          bindComparison(parsed.type(), children, parsed.span());
      case IS_NOT_NULL -> bindIsNotNull(children.get(0), parsed.span());
      case OR,
          XOR,
          NOT,
          IS_NULL,
          PROPERTY,
          LITERAL,
          STAR,
          VARIABLE,
          PATH,
          PATTERN,
          PARAMETER,
          FUNCTION,
          AGGREGATE_FUNCTION,
          SUBQUERY,
          CASE_ELSE,
          GRAPH,
          LAMBDA,
          INVALID -> {
        throw UnsupportedExpressions.reject(parsed.type() + " operator: " + parsed.rawName());
      }
    };
  }

  /**
   * Native {@code bindBooleanExpression(AND, ...)}: children cast to {@code BOOL}, three-valued.
   */
  BoundExpression bindAnd(List<BoundExpression> children, SourceSpan span) {
    List<BoundExpression> casted = new ArrayList<>();
    boolean nullable = false;
    for (BoundExpression child : children) {
      BoundExpression cast = implicitCast(child, LogicalType.BOOL);
      casted.add(cast);
      nullable |= cast.nullable();
    }
    return new ScalarFunctionExpression(
        ExpressionType.AND,
        operatorOverload("AND"),
        casted,
        LogicalType.BOOL,
        nullable,
        null,
        span);
  }

  /** Native {@code combineBooleanExpressions(AND, left, right)}; either side may be absent. */
  BoundExpression combineAnd(BoundExpression left, BoundExpression right) {
    if (left == null) {
      return right;
    }
    if (right == null) {
      return left;
    }
    return bindAnd(List.of(left, right), left.span());
  }

  /** Native {@code createEqualityComparisonExpression}. */
  BoundExpression equality(BoundExpression left, BoundExpression right, SourceSpan span) {
    return bindComparison(ExpressionType.EQUALS, List.of(left, right), span);
  }

  /** Native {@code bindComparisonExpression}: combine operand types, then force-cast both sides. */
  private BoundExpression bindComparison(
      ExpressionType type, List<BoundExpression> children, SourceSpan span) {
    if (isPattern(children.get(0)) && isPattern(children.get(1))) {
      return bindComparison(
          type, List.of(internalId(children.get(0)), internalId(children.get(1))), span);
    }
    LogicalTypeId combined = tryCombineDataType(children);
    if (combined == null) {
      throw new BinderException(
          BINDER
              + "Type Mismatch: Cannot compare types "
              + children.get(0).type()
              + " and "
              + children.get(1).type(),
          span);
    }
    if (combined == LogicalTypeId.ANY) {
      combined = LogicalTypeId.INT8;
    }
    FunctionOverload overload =
        state.registry.lookup(type.name()).orElseThrow().matchScalar(List.of(combined, combined));
    boolean allNull = children.stream().allMatch(ExpressionBinder::isNullLiteral);
    if (!overload.isImplemented() && !allNull) {
      UnsupportedTypes.reject(type + " over " + combined + ": " + renderCall(type, children));
    }
    LogicalType target = LogicalType.of(combined);
    List<BoundExpression> casted = new ArrayList<>();
    boolean nullable = false;
    for (BoundExpression child : children) {
      BoundExpression cast = child.type().equals(target) ? child : forceCast(child, target);
      casted.add(cast);
      nullable |= cast.nullable();
    }
    return new ScalarFunctionExpression(
        type, overload, casted, LogicalType.BOOL, nullable, null, span);
  }

  /** Native {@code bindNullOperatorExpression(IS_NOT_NULL, ...)}. */
  private BoundExpression bindIsNotNull(BoundExpression child, SourceSpan span) {
    BoundExpression input =
        child.type().id() == LogicalTypeId.ANY ? implicitCast(child, LogicalType.BOOL) : child;
    requireBenchmarkType(input, "IS_NOT_NULL");
    return new ScalarFunctionExpression(
        ExpressionType.IS_NOT_NULL,
        operatorOverload("IS_NOT_NULL"),
        List.of(input),
        LogicalType.BOOL,
        false,
        null,
        span);
  }

  /** Native {@code bindFunctionExpression}: catalog entry kind first, then the family binder. */
  private BoundExpression bindFunction(ParsedFunctionExpression parsed) {
    String name = upper(parsed.functionName());
    if (name.equals("STARTS_WITH") || name.equals("ENDS_WITH")) {
      // Parser-level string operators native lowers to functions (design D4).
      bindChildren(parsed);
      UnsupportedExpressions.reject(name + " operator: " + parsed.rawName());
    }
    Optional<String> kind = state.registry.nativeEntryKind(name);
    if (kind.isEmpty()) {
      if (state.catalog.macros().entryByName(name) != null) {
        bindChildren(parsed);
        UnsupportedBuiltin.reject("macro " + name);
      }
      throw new BinderException(CATALOG + "function " + name + " does not exist.", parsed.span());
    }
    return switch (kind.get()) {
      case "SCALAR_FUNCTION_ENTRY" -> bindScalarFunction(parsed, name);
      case "AGGREGATE_FUNCTION_ENTRY" -> bindAggregateFunction(parsed, name);
      case "REWRITE_FUNCTION_ENTRY" -> {
        Optional<RewriteFunctionSet> set = state.registry.rewrite(name);
        if (set.isPresent()) {
          yield bindRewriteFunction(parsed, set.get());
        }
        bindChildren(parsed);
        throw UnsupportedBuiltin.reject(name);
      }
      default ->
          throw new BinderException(
              BINDER
                  + name
                  + " is a "
                  + kind.get()
                  + ". Scalar function, aggregate function or macro was expected. ",
              parsed.span());
    };
  }

  /**
   * Native {@code bindRewriteFunctionExpression}: bind the children, match the overload set, then
   * run the rewrite. A rewrite function has no return type and no kernel, so the rewrite produces
   * an existing bound expression rather than a function expression.
   */
  private BoundExpression bindRewriteFunction(
      ParsedFunctionExpression parsed, RewriteFunctionSet set) {
    List<BoundExpression> children = bindChildren(parsed);
    try {
      // The match only validates the arguments; native passes the original children to the rewrite.
      set.match(types(children));
    } catch (FunctionMismatchException e) {
      throw new BinderException(BINDER + e.getMessage(), parsed.span());
    }
    return switch (set.name()) {
      case "ID" -> bindIdRewrite(children.get(0), parsed);
      // A registered set without a binder is a programming error, so fail deterministically.
      default -> throw new IllegalStateException("no rewrite binder for " + set.name());
    };
  }

  /**
   * Native {@code src/function/pattern/id_function.cpp}: a node or relationship pattern becomes its
   * internal ID; anything else binds as {@code STRUCT_EXTRACT(value, "_ID")}.
   */
  private BoundExpression bindIdRewrite(BoundExpression child, ParsedFunctionExpression parsed) {
    if (isPattern(child) && !state.bindOrderByAfterAggregate) {
      return internalId(child);
    }
    return bindStructExtract(child, PropertyExpression.INTERNAL_ID, parsed.rawName());
  }

  /**
   * Native {@code struct_extract}: a field read from a value that is not a bound pattern. While
   * {@code STRUCT_EXTRACT} is unsupported, every call fails with the stable diagnostic.
   */
  private BoundExpression bindStructExtract(BoundExpression child, String field, String rawName) {
    // Native binds STRUCT_EXTRACT here; nested values and unbound fields are unsupported.
    throw UnsupportedBuiltin.reject("STRUCT_EXTRACT over " + child.type() + ": " + rawName);
  }

  private List<BoundExpression> bindChildren(ParsedFunctionExpression parsed) {
    List<BoundExpression> children = new ArrayList<>();
    for (ParsedExpression child : parsed.children()) {
      BoundExpression bound = bind(child);
      requireNotResultOnly(bound, upper(parsed.functionName()) + " argument");
      children.add(bound);
    }
    return children;
  }

  /**
   * Native {@code bindScalarFunctionExpression}: cost matching, then implicit casts to the
   * overload.
   */
  private BoundExpression bindScalarFunction(ParsedFunctionExpression parsed, String name) {
    List<BoundExpression> children = bindChildren(parsed);
    Optional<FunctionDescriptor> descriptor = state.registry.lookup(name);
    if (descriptor.isEmpty()) {
      UnsupportedBuiltin.reject(name);
    }
    FunctionOverload overload = matchScalar(descriptor.get(), children, parsed.span());
    if (!overload.isImplemented()) {
      UnsupportedTypes.reject(name + " over " + types(children));
    }
    List<BoundExpression> casted = new ArrayList<>();
    for (int i = 0; i < children.size(); i++) {
      casted.add(implicitCast(children.get(i), LogicalType.of(overload.parameterTypes().get(i))));
    }
    if (overload.scalarImplementation() == ScalarImplementation.TO_DATE
        && !(casted.get(0) instanceof LiteralExpression)) {
      UnsupportedCasts.reject("TO_DATE over a non-constant argument: " + parsed.rawName());
    }
    return new ScalarFunctionExpression(
        ExpressionType.FUNCTION,
        overload,
        casted,
        LogicalType.of(overload.returnType()),
        nullable(overload, casted),
        null,
        parsed.span());
  }

  /** Native {@code bindAggregateFunctionExpression}: exact matching, then the COUNT rewrite. */
  private BoundExpression bindAggregateFunction(ParsedFunctionExpression parsed, String name) {
    List<BoundExpression> children = bindChildren(parsed);
    if (name.equals("COUNT")) {
      // Native rewrites while binding the children, so matching sees the internal ID's type.
      for (int i = 0; i < children.size(); i++) {
        BoundExpression rewritten = primaryKeyAsInternalId(children.get(i));
        if (rewritten != null) {
          children.set(i, rewritten);
        }
      }
    }
    Optional<FunctionDescriptor> descriptor = state.registry.lookup(name);
    if (descriptor.isEmpty()) {
      UnsupportedBuiltin.reject(name);
    }
    FunctionOverload overload;
    try {
      overload = descriptor.get().matchAggregate(types(children), parsed.distinct());
    } catch (FunctionMismatchException e) {
      throw new BinderException(BINDER + e.getMessage(), parsed.span());
    }
    for (BoundExpression child : children) {
      LogicalTypeId type = child.type().id();
      if (type != LogicalTypeId.NODE
          && type != LogicalTypeId.REL
          && type.support() != TypeSupport.QUERY) {
        UnsupportedTypes.reject(name + " over " + child.type() + ": " + parsed.rawName());
      }
    }
    if (!overload.isImplemented()) {
      UnsupportedTypes.reject(name + " over " + types(children));
    }
    List<BoundExpression> arguments = new ArrayList<>();
    for (BoundExpression child : children) {
      // Native CountFunction::paramRewriteFunc counts a node or rel by its internal ID.
      arguments.add(isPattern(child) ? internalId(child) : child);
    }
    String uniqueName =
        overload.name()
            + "("
            + (overload.distinct() ? "DISTINCT " : "")
            + BoundExpression.uniqueNames(arguments)
            + ")";
    if (arguments.isEmpty()) {
      uniqueName = state.uniqueName(uniqueName);
    }
    return new AggregateFunctionExpression(uniqueName, overload, arguments, null, parsed.span());
  }

  private FunctionOverload matchScalar(
      FunctionDescriptor descriptor, List<BoundExpression> children, SourceSpan span) {
    try {
      return descriptor.matchScalar(types(children));
    } catch (FunctionMismatchException e) {
      throw new BinderException(BINDER + e.getMessage(), span);
    }
  }

  /** Native {@code bindPropertyExpression}. */
  private BoundExpression bindProperty(ParsedPropertyExpression parsed) {
    BoundExpression child = bind(parsed.child());
    LogicalTypeId childType = child.type().id();
    if (childType != LogicalTypeId.NODE
        && childType != LogicalTypeId.REL
        && childType != LogicalTypeId.STRUCT
        && childType != LogicalTypeId.ANY) {
      throw new BinderException(
          BINDER
              + child.render()
              + " has data type "
              + child.type()
              + " but (NODE,REL,STRUCT,ANY) was expected.",
          parsed.span());
    }
    if (state.bindOrderByAfterAggregate || !isPattern(child)) {
      return bindStructExtract(child, parsed.propertyName(), parsed.rawName());
    }
    if (upper(parsed.propertyName()).equals(PropertyExpression.INTERNAL_ID)) {
      throw new BinderException(
          BINDER
              + parsed.propertyName()
              + " is reserved for system usage. External access is not allowed.",
          parsed.span());
    }
    return nodeOrRelProperty(child, parsed.propertyName(), parsed.span());
  }

  /** Native {@code bindNodeOrRelPropertyExpression}: a copy of the pattern's property. */
  PropertyExpression nodeOrRelProperty(
      BoundExpression pattern, String propertyName, SourceSpan span) {
    if (upper(propertyName).equals("ROWID")) {
      UnsupportedBuiltin.reject("ROWID property " + propertyName);
    }
    if (propertyName.equals(PropertyExpression.INTERNAL_ID)
        && pattern instanceof NodeExpression node) {
      return node.internalId().at(span);
    }
    List<PropertyExpression> properties =
        pattern instanceof NodeExpression node
            ? node.properties()
            : ((RelExpression) pattern).properties();
    for (PropertyExpression property : properties) {
      if (io.github.semyonsinchenko.ladybug4j.catalog.CatalogNames.equal(
          property.propertyName(), propertyName)) {
        LogicalType type = property.type();
        // Differing declarations (ANY) and parameterized types the contract does not query, such
        // as DECIMAL(18, 3) or INT64[], are rejected at their first use.
        if (type.id() == LogicalTypeId.ANY
            || (type.extraTypeInfo() != LogicalType.None.NONE
                && type.id().support() != TypeSupport.QUERY)) {
          UnsupportedTypes.reject("property " + property.renderInternal() + " of nested type");
        }
        return property.at(span);
      }
    }
    throw new BinderException(
        BINDER + "Cannot find property " + propertyName + " for " + pattern.render() + ".", span);
  }

  /** Native {@code bindLiteralExpression}: a typed constant named by its value rendering. */
  private BoundExpression bindLiteral(ParsedLiteralExpression parsed) {
    return switch (parsed.value()) {
      case LiteralValue.NullValue ignored ->
          new LiteralExpression(
              state.uniqueName("NULL"),
              new BoundValue.NullValue(),
              LogicalType.ANY,
              null,
              parsed.span());
      case LiteralValue.BooleanValue value ->
          literal(new BoundValue.BooleanValue(value.value()), LogicalType.BOOL, parsed.span());
      case LiteralValue.Int64Value value ->
          literal(new BoundValue.Int64Value(value.value()), LogicalType.INT64, parsed.span());
      case LiteralValue.StringValue value ->
          literal(
              new BoundValue.StringValue(state.constants.encode(value.value())),
              LogicalType.STRING,
              parsed.span());
      case LiteralValue.DoubleValue ignored -> rejectLiteral("DOUBLE", parsed);
      // Native transformIntegerLiteral: an integer outside INT64 is an INT128 constant.
      case LiteralValue.Int128Value value ->
          literal(
              BoundValue.Int128Value.of(value.value()),
              LogicalType.of(LogicalTypeId.INT128),
              parsed.span());
      case LiteralValue.Uint128Value ignored -> rejectLiteral("UINT128", parsed);
    };
  }

  private BoundExpression rejectLiteral(String type, ParsedLiteralExpression parsed) {
    throw UnsupportedLiterals.reject(type + " literal " + parsed.rawName());
  }

  /**
   * Native {@code createLiteralExpression(Value)}: allocates an ID named by the value rendering.
   */
  LiteralExpression literal(BoundValue value, LogicalType type, SourceSpan span) {
    return new LiteralExpression(state.uniqueName(value.render()), value, type, null, span);
  }

  private BoundExpression bindVariable(ParsedVariableExpression parsed) {
    if (state.scope.contains(parsed.variableName())) {
      return state.scope.get(parsed.variableName());
    }
    throw new BinderException(
        BINDER + "Variable " + parsed.variableName() + " is not in scope.", parsed.span());
  }

  /**
   * Native {@code implicitCastIfNecessary}: equal types pass, null literals take the target type
   * statically, implicitly castable types become a runtime cast (unsupported), others fail.
   */
  BoundExpression implicitCast(BoundExpression expression, LogicalType target) {
    if (expression.type().equals(target) || target.id() == LogicalTypeId.ANY) {
      return expression;
    }
    if (canCastStatically(expression)) {
      return ((LiteralExpression) expression).withType(target);
    }
    if (CastRules.hasImplicitCast(expression.type().id(), target.id())) {
      return forceCast(expression, target);
    }
    throw new BinderException(
        BINDER
            + "Expression "
            + expression.render()
            + " has data type "
            + expression.type()
            + " but expected "
            + target
            + ". Implicit cast is not supported.",
        expression.span());
  }

  /**
   * Native {@code forceCast}: binds {@code CAST(expression, '<type>')}, whose type-name literal
   * consumes an expression ID even when the cast turns out static. A string literal cast to {@code
   * DATE} folds at bind time; every other runtime cast is unsupported.
   */
  BoundExpression forceCast(BoundExpression expression, LogicalType target) {
    state.uniqueName(target.toString());
    if (expression.type().equals(target)) {
      return expression;
    }
    if (canCastStatically(expression)) {
      return ((LiteralExpression) expression).withType(target);
    }
    if (expression instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.StringValue string
        && target.id() == LogicalTypeId.DATE) {
      BoundValue.DateValue date = parseDate(string, expression.span());
      return literal(date, LogicalType.DATE, expression.span())
          .withAlias("CAST(" + expression.render() + ", " + target + ")");
    }
    throw UnsupportedCasts.reject(
        "runtime cast of " + expression.render() + " from " + expression.type() + " to " + target);
  }

  /** Native {@code ExpressionUtil::canCastStatically}: only a type-changeable literal (NULL). */
  private static boolean canCastStatically(BoundExpression expression) {
    return isNullLiteral(expression);
  }

  /**
   * Native {@code ExpressionUtil::tryCombineDataType}: null literals adapt to the others; every
   * other operand, string literals included, combines by {@code tryGetMaxLogicalType}.
   */
  private static LogicalTypeId tryCombineDataType(List<BoundExpression> children) {
    LogicalTypeId combined = LogicalTypeId.ANY;
    for (BoundExpression child : children) {
      if (isNullLiteral(child)) {
        continue;
      }
      combined = CastRules.tryGetMaxLogicalType(combined, child.type().id());
      if (combined == null) {
        return null;
      }
    }
    return combined;
  }

  /** Native {@code simplifyBooleanExpression} for {@code AND} (the only supported connective). */
  private BoundExpression simplify(BoundExpression expression) {
    if (!(expression instanceof ScalarFunctionExpression function)
        || function.expressionType() != ExpressionType.AND) {
      return expression;
    }
    BoundExpression left = simplify(function.children().get(0));
    BoundExpression right = simplify(function.children().get(1));
    if (isBoolLiteral(left, false)) {
      return left;
    }
    if (isBoolLiteral(right, false)) {
      return right;
    }
    if (isBoolLiteral(left, true)) {
      return right;
    }
    if (isBoolLiteral(right, true)) {
      return left;
    }
    if (left != function.children().get(0) || right != function.children().get(1)) {
      return bindAnd(List.of(left, right), function.span());
    }
    return expression;
  }

  /** Native {@code ConstantExpressionVisitor::needFold}. */
  private static boolean needsFold(BoundExpression expression) {
    return !(expression instanceof LiteralExpression) && isConstant(expression);
  }

  static boolean isConstant(BoundExpression expression) {
    return switch (expression) {
      case LiteralExpression ignored -> true;
      case ScalarFunctionExpression function ->
          function.children().stream().allMatch(ExpressionBinder::isConstant);
      case NodeExpression _, RelExpression _, PropertyExpression _, AggregateFunctionExpression _ ->
          false;
    };
  }

  /** Native {@code foldExpression}: a fresh literal keeping the original rendering as alias. */
  private BoundExpression fold(BoundExpression expression) {
    BoundValue value = ConstantFolder.evaluate(expression);
    String alias = expression.alias() != null ? expression.alias() : expression.render();
    return literal(value, expression.type(), expression.span()).withAlias(alias);
  }

  static BoundValue.DateValue parseDate(BoundValue.StringValue value, SourceSpan span) {
    try {
      return new BoundValue.DateValue(DateParser.parse(value.value().copyBytes()));
    } catch (FunctionConversionException e) {
      throw new BinderException(e.nativeMessage(), span);
    }
  }

  /**
   * Native {@code rewritePrimaryKeyToInternalID} ({@code bind_function_expression.cpp} at {@code
   * v0.22.1}): the primary key of a single-table native node counts like its internal ID, because
   * it is unique, never null, and null exactly when the node is unbound. The copy keeps the key's
   * text as its alias, so the aggregate still renders as {@code COUNT(p.ID)}; its unique name is
   * the internal ID's. Returns {@code null} when the rule does not apply.
   */
  private BoundExpression primaryKeyAsInternalId(BoundExpression child) {
    if (!(child instanceof PropertyExpression property)
        || property.infos().size() != 1
        || !property.infos().getFirst().primaryKey()
        || !state.scope.contains(property.rawVariableName())) {
      return null;
    }
    if (!(state.scope.get(property.rawVariableName()) instanceof NodeExpression node)
        || !node.uniqueName().equals(property.variableUniqueName())
        || node.entries().size() != 1) {
      return null;
    }
    CatalogEntry entry = node.entries().getFirst();
    if (entry.oid().value() != property.infos().getFirst().tableId()
        || !(entry.payload() instanceof CatalogEntry.NodeTablePayload payload)
        || payload.storageFormatCode() != 0
        || !payload.storage().isEmpty()) {
      return null;
    }
    return node.internalId().at(child.span()).withAlias(property.render());
  }

  BoundExpression internalId(BoundExpression pattern) {
    PropertyExpression id =
        pattern instanceof NodeExpression node
            ? node.internalId()
            : ((RelExpression) pattern).internalId();
    return id.at(pattern.span());
  }

  /**
   * Rejects a value whose type has the {@code RESULT} support class wherever it would be an input:
   * an operand, an argument, a {@code WHERE} predicate, or an ordering, grouping, or {@code
   * DISTINCT} key. Such a value may only be returned.
   */
  static void requireNotResultOnly(BoundExpression expression, String use) {
    LogicalTypeId type = expression.type().id();
    if (type.support() == TypeSupport.RESULT) {
      UnsupportedTypes.reject(
          type + " is returned only: " + expression.render() + " used as " + use);
    }
  }

  void requireBenchmarkType(BoundExpression expression, String operation) {
    if (expression.type().id().support() != TypeSupport.QUERY) {
      UnsupportedTypes.reject(
          operation + " over " + expression.type() + ": " + expression.render());
    }
  }

  private FunctionOverload operatorOverload(String name) {
    return state.registry.lookup(name).orElseThrow().overloads().get(0);
  }

  private static boolean nullable(FunctionOverload overload, List<BoundExpression> children) {
    if (overload.nullRule() != NullRule.PROPAGATE
        && overload.nullRule() != NullRule.THREE_VALUED_AND) {
      return false;
    }
    return children.stream().anyMatch(BoundExpression::nullable);
  }

  static boolean isPattern(BoundExpression expression) {
    return expression instanceof NodeExpression || expression instanceof RelExpression;
  }

  static boolean isNullLiteral(BoundExpression expression) {
    return expression instanceof LiteralExpression literal && literal.isNull();
  }

  private static boolean isBoolLiteral(BoundExpression expression, boolean value) {
    return expression instanceof LiteralExpression literal
        && literal.type().equals(LogicalType.BOOL)
        && literal.value() instanceof BoundValue.BooleanValue bool
        && bool.value() == value;
  }

  private static List<LogicalTypeId> types(List<BoundExpression> expressions) {
    return expressions.stream().map(expression -> expression.type().id()).toList();
  }

  private static String renderCall(ExpressionType type, List<BoundExpression> children) {
    return type + "(" + BoundExpression.renderAll(children) + ")";
  }

  /** Native {@code StringUtils::getUpper}: ASCII letters only. */
  static String upper(String name) {
    StringBuilder out = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      out.append(c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c);
    }
    return out.toString();
  }
}
