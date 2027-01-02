package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ParameterExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.FunctionContracts;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Translates bound expressions into binder-free {@link ExpressionDescription}s: the expression part
 * of native {@code processor/map/expression_mapper.cpp}. Rules, in order:
 *
 * <ol>
 *   <li>an expression whose unique name the caller resolves to an input position becomes a
 *       reference to it, even when it is a function: native reads an expression already computed
 *       into the schema instead of re-evaluating it;
 *   <li>a literal becomes a literal, and a query parameter a parameter of the literal family;
 *   <li>a scalar function with a scalar kernel for its children's physical types becomes a function
 *       over its mapped children;
 *   <li>a node or relationship value becomes the node/rel pattern evaluator over its fields;
 *   <li>anything else fails: an unresolvable property or path with a planner invariant error naming
 *       its rendering; an aggregate, which is a sink input rather than a scalar expression,
 *       likewise; and a function without a scalar kernel with {@code
 *       LBJ-function-unsupported-builtin} naming the function and its signature.
 * </ol>
 *
 * <p>Mapping happens at prepare time and allocates nothing native.
 *
 * <p>Lifetime: stateless utility producing immutable plan data ({@code IMMUTABLE_PLAN}).
 */
public final class ExpressionMapper {

  private ExpressionMapper() {}

  /**
   * Maps {@code expression}, resolving input expressions by unique name through {@code inputs}.
   *
   * @throws PlannerInvariantException for an unresolvable non-literal, non-function expression or
   *     an aggregate
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for a
   *     function overload without a scalar kernel
   */
  public static ExpressionDescription map(
      BoundExpression expression, Function<String, Optional<DataPos>> inputs) {
    Optional<DataPos> input = inputs.apply(expression.uniqueName());
    if (input.isPresent()) {
      return new ExpressionDescription.Reference(
          expression.type(), input.get(), sourceOf(expression));
    }
    return switch (expression) {
      case LiteralExpression literal -> literal(literal, literal.type());
      case ParameterExpression parameter -> parameter(parameter, parameter.type());
      case ScalarFunctionExpression function ->
          function.overload().scalarImplementation().isListLambda()
              ? listLambda(function, inputs, ExpressionMapper::map)
              : function(function, inputs);
      case BoundExpression.VariableExpression variable ->
          new ExpressionDescription.LambdaVariable(
              variable.type(), variable.uniqueName(), sourceOf(variable));
      case BoundExpression.LambdaExpression lambda ->
          throw new PlannerInvariantException(
              "lambda " + lambda.render() + " outside a list lambda function");
      // A planned subquery is a column of its mark or count join, read by its unique name above.
      case BoundExpression.SubqueryExpression subquery ->
          throw new PlannerInvariantException(
              "subquery " + subquery.render() + " evaluated before it was planned");
      case AggregateFunctionExpression aggregate ->
          throw new PlannerInvariantException(
              "aggregate "
                  + aggregate.render()
                  + " reached scalar expression mapping; aggregates are sink inputs");
      case BoundExpression.CaseExpression caseExpression ->
          caseDescription(caseExpression, inputs, ExpressionMapper::map);
      case BoundExpression.NodeExpression node -> nodeValue(node, inputs);
      case BoundExpression.RelExpression rel when !rel.isRecursive() -> relValue(rel, inputs);
      case BoundExpression.PathExpression path -> pathValue(path, inputs);
      case BoundExpression.RelExpression _, BoundExpression.PropertyExpression _ ->
          throw new PlannerInvariantException(
              "expression " + expression.render() + " is not resolvable to an input position");
    };
  }

  /**
   * Native {@code getNodeEvaluator}: the node/rel pattern evaluator over {@code _ID}, the label and
   * every property, in the value's field order, assembled through {@code PATTERN_PACK}.
   */
  private static ExpressionDescription nodeValue(
      BoundExpression.NodeExpression node, Function<String, Optional<DataPos>> inputs) {
    List<LogicalType.StructField> fields =
        ((LogicalType.StructTypeInfo) node.type().extraTypeInfo()).fields();
    List<ExpressionDescription> children = new ArrayList<>(fields.size());
    children.add(map(node.internalId(), inputs));
    children.add(map(node.label(), inputs));
    // The value's fields after _ID and _LABEL; a collected node narrowed to the fields the query
    // reads carries null in the others.
    for (int f = 2; f < fields.size(); f++) {
      LogicalType.StructField field = fields.get(f);
      PropertyExpression carried = null;
      for (PropertyExpression property : node.properties()) {
        if (property.propertyName().equals(field.name())) {
          carried = property;
          break;
        }
      }
      children.add(
          carried != null
              ? map(carried, inputs)
              : new ExpressionDescription.Literal(field.type(), null, sourceOf(node)));
    }
    return pattern(node, children);
  }

  /**
   * Native {@code getRelEvaluator}: the stored source and destination node IDs, the label, {@code
   * _ID}, then the other properties, in the value's field order. The endpoints are the pattern's
   * stored source and destination nodes, whatever direction the query writes. For an undirected
   * relationship they swap where its direction is true, as native's {@code
   * UndirectedRelExpressionEvaluator} swaps them: {@code CASE WHEN _DIRECTION THEN dst ELSE src}.
   */
  private static ExpressionDescription relValue(
      BoundExpression.RelExpression rel, Function<String, Optional<DataPos>> inputs) {
    List<ExpressionDescription> children = new ArrayList<>(rel.properties().size() + 4);
    ExpressionDescription src = endpoint(rel, rel.srcNodeName(), inputs);
    ExpressionDescription dst = endpoint(rel, rel.dstNodeName(), inputs);
    if (rel.undirected()) {
      ExpressionDescription direction = map(rel.direction(), inputs);
      children.add(swapped(direction, dst, src, rel));
      children.add(swapped(direction, src, dst, rel));
    } else {
      children.add(src);
      children.add(dst);
    }
    children.add(map(rel.label(), inputs));
    children.add(map(rel.internalId(), inputs));
    for (PropertyExpression property : rel.properties()) {
      if (property != rel.internalId() && !property.isInternalId()) {
        children.add(map(property, inputs));
      }
    }
    return pattern(rel, children);
  }

  /**
   * Native {@code PathExpressionEvaluator}: the path's segments in pattern order, node and fixed
   * relationship values through their pattern evaluators and each recursive relationship's value
   * from its path-property probe, assembled through {@code PATH_PACK}.
   */
  private static ExpressionDescription pathValue(
      BoundExpression.PathExpression path, Function<String, Optional<DataPos>> inputs) {
    List<ExpressionDescription> children = new ArrayList<>(path.elements().size());
    for (BoundExpression element : path.elements()) {
      children.add(map(element, inputs));
    }
    KernelDescriptor kernel =
        KernelDescriptors.lookup(ScalarImplementation.PATH_PACK, List.of(PhysicalTypeId.ANY))
            .orElseThrow(() -> new PlannerInvariantException("no PATH_PACK kernel"));
    return new ExpressionDescription.Function(
        FunctionRegistry.PATH_PACK, kernel, children, path.type(), sourceOf(path));
  }

  private static ExpressionDescription swapped(
      ExpressionDescription direction,
      ExpressionDescription whenFlipped,
      ExpressionDescription otherwise,
      BoundExpression.RelExpression rel) {
    return new ExpressionDescription.Case(
        List.of(direction),
        List.of(whenFlipped),
        otherwise,
        LogicalType.INTERNAL_ID,
        sourceOf(rel));
  }

  private static ExpressionDescription endpoint(
      BoundExpression.RelExpression rel, String node, Function<String, Optional<DataPos>> inputs) {
    String name = node + "." + PropertyExpression.INTERNAL_ID;
    DataPos position =
        inputs
            .apply(name)
            .orElseThrow(
                () ->
                    new PlannerInvariantException(
                        "endpoint " + name + " of " + rel.render() + " is not in scope"));
    return new ExpressionDescription.Reference(LogicalType.INTERNAL_ID, position, sourceOf(rel));
  }

  private static ExpressionDescription pattern(
      BoundExpression value, List<ExpressionDescription> children) {
    KernelDescriptor kernel =
        KernelDescriptors.lookup(ScalarImplementation.PATTERN_PACK, List.of(PhysicalTypeId.ANY))
            .orElseThrow(() -> new PlannerInvariantException("no PATTERN_PACK kernel"));
    return new ExpressionDescription.Function(
        FunctionRegistry.PATTERN_PACK, kernel, children, value.type(), sourceOf(value));
  }

  private static ExpressionDescription function(
      ScalarFunctionExpression function, Function<String, Optional<DataPos>> inputs) {
    return function(function, inputs, ExpressionMapper::map);
  }

  /**
   * {@link #map} for an operator that reads a chunk whose properties may be absent, such as a
   * recursive extend's relationship step: a property the caller resolves to no input position
   * becomes a typed null literal, and its kernels' null semantics apply.
   */
  static ExpressionDescription mapEdgePredicate(
      BoundExpression expression, Function<String, Optional<DataPos>> inputs) {
    Optional<DataPos> input = inputs.apply(expression.uniqueName());
    if (input.isPresent()) {
      return new ExpressionDescription.Reference(
          expression.type(), input.get(), sourceOf(expression));
    }
    return switch (expression) {
      case LiteralExpression literal -> literal(literal, literal.type());
      case ParameterExpression parameter -> parameter(parameter, parameter.type());
      case ScalarFunctionExpression function ->
          function.overload().scalarImplementation().isListLambda()
              ? listLambda(function, inputs, ExpressionMapper::mapEdgePredicate)
              : function(function, inputs, ExpressionMapper::mapEdgePredicate);
      case PropertyExpression property ->
          new ExpressionDescription.Literal(property.type(), null, sourceOf(property));
      case BoundExpression.VariableExpression variable ->
          new ExpressionDescription.LambdaVariable(
              variable.type(), variable.uniqueName(), sourceOf(variable));
      case BoundExpression.LambdaExpression lambda ->
          throw new PlannerInvariantException(
              "lambda " + lambda.render() + " outside a list lambda function");
      // A planned subquery is a column of its mark or count join, read by its unique name above.
      case BoundExpression.SubqueryExpression subquery ->
          throw new PlannerInvariantException(
              "subquery " + subquery.render() + " evaluated before it was planned");
      case AggregateFunctionExpression aggregate ->
          throw new PlannerInvariantException(
              "aggregate " + aggregate.render() + " reached a recursive edge predicate");
      case BoundExpression.CaseExpression caseExpression ->
          caseDescription(caseExpression, inputs, ExpressionMapper::mapEdgePredicate);
      case BoundExpression.NodeExpression _,
          BoundExpression.RelExpression _,
          BoundExpression.PathExpression _ ->
          throw new PlannerInvariantException(
              "expression " + expression.render() + " is not a recursive edge predicate");
    };
  }

  /**
   * Native {@code getCaseEvaluator}: each alternative's condition and result, then the ELSE, which
   * the binder always supplies; an untyped null branch takes the CASE's type.
   */
  private static ExpressionDescription caseDescription(
      BoundExpression.CaseExpression caseExpression,
      Function<String, Optional<DataPos>> inputs,
      java.util.function.BiFunction<
              BoundExpression, Function<String, Optional<DataPos>>, ExpressionDescription>
          mapper) {
    List<ExpressionDescription> whens = new ArrayList<>(caseExpression.alternatives().size());
    List<ExpressionDescription> thens = new ArrayList<>(caseExpression.alternatives().size());
    for (BoundExpression.CaseExpression.Alternative alternative : caseExpression.alternatives()) {
      whens.add(branch(alternative.when(), LogicalType.BOOL, inputs, mapper));
      thens.add(branch(alternative.then(), caseExpression.type(), inputs, mapper));
    }
    return new ExpressionDescription.Case(
        whens,
        thens,
        branch(caseExpression.elseExpression(), caseExpression.type(), inputs, mapper),
        caseExpression.type(),
        sourceOf(caseExpression));
  }

  private static ExpressionDescription branch(
      BoundExpression branch,
      LogicalType type,
      Function<String, Optional<DataPos>> inputs,
      java.util.function.BiFunction<
              BoundExpression, Function<String, Optional<DataPos>>, ExpressionDescription>
          mapper) {
    return isUntypedNull(branch) ? untypedNull(branch, type) : mapper.apply(branch, inputs);
  }

  private static ExpressionDescription function(
      ScalarFunctionExpression function,
      Function<String, Optional<DataPos>> inputs,
      java.util.function.BiFunction<
              BoundExpression, Function<String, Optional<DataPos>>, ExpressionDescription>
          mapper) {
    FunctionOverload overload = function.overload();
    List<BoundExpression> children = function.children();
    Optional<KernelDescriptor> kernel =
        overload.isImplemented() ? kernel(function, overload, children) : Optional.empty();
    if (kernel.isEmpty()) {
      throw Placeholder.fail(
          FunctionContracts.UNSUPPORTED_BUILTIN,
          "no scalar kernel for " + overload.name() + overload.signature());
    }
    List<ExpressionDescription> mapped = new ArrayList<>(children.size());
    for (int i = 0; i < children.size(); i++) {
      BoundExpression child = children.get(i);
      mapped.add(
          isUntypedNull(child)
              ? untypedNull(
                  child,
                  overload.parameterTypes().get(i) == LogicalTypeId.DECIMAL
                      ? decimalParameterType(overload, i, function)
                      : LogicalType.of(parameterType(overload, i, child)))
              : mapper.apply(child, inputs));
    }
    return new ExpressionDescription.Function(
        overload, kernel.get(), mapped, function.type(), sourceOf(function));
  }

  /**
   * The kernel of a call: by the physical input types, except that an exact numeric operation whose
   * operand or result is a decimal takes the decimal kernel of the logical types.
   */
  private static Optional<KernelDescriptor> kernel(
      ScalarFunctionExpression function,
      FunctionOverload overload,
      List<BoundExpression> children) {
    ScalarImplementation implementation = overload.scalarImplementation();
    if (implementation == ScalarImplementation.PLUGIN) {
      return Optional.of(
          KernelDescriptor.plugin(
              kernelInputTypes(overload, children), function.type().id().physicalType()));
    }
    boolean decimal = function.type().id() == LogicalTypeId.DECIMAL;
    for (BoundExpression child : children) {
      decimal |= child.type().id() == LogicalTypeId.DECIMAL;
    }
    // A temporal cast's kernel depends on the logical source and target, since every timestamp is
    // physical INT64; a list sum's on its element type, which its LIST operand does not tell.
    if ((!decimal || implementation.isVarLength())
        && !implementation.isTemporalCast()
        && !implementation.choosesKernelByResult()) {
      return KernelDescriptors.lookup(implementation, kernelInputTypes(overload, children));
    }
    List<LogicalType> types = new ArrayList<>(children.size());
    for (int i = 0; i < children.size(); i++) {
      BoundExpression child = children.get(i);
      types.add(
          isUntypedNull(child) && overload.parameterTypes().get(i) != LogicalTypeId.ANY
              ? decimalParameterType(overload, i, function)
              : child.type());
    }
    return KernelDescriptors.forTypes(implementation, types, function.type());
  }

  /**
   * The type an untyped {@code NULL} operand of a decimal call is evaluated as: its parameter type,
   * which for a {@code DECIMAL} parameter is the call's decimal type, as the binder's implicit
   * casts give it.
   */
  private static LogicalType decimalParameterType(
      FunctionOverload overload, int index, ScalarFunctionExpression function) {
    LogicalTypeId parameter = overload.parameterTypes().get(index);
    return parameter == LogicalTypeId.DECIMAL ? function.type() : LogicalType.of(parameter);
  }

  /**
   * The physical input types a kernel is chosen by: the children's, except that a variable-arity
   * kernel has one {@code ANY} input, and a {@code LIST_POSITION} whose element type differs from
   * the list's child type takes the {@code (LIST, ANY)} kernel, which native's type check makes
   * report no position.
   */
  private static List<PhysicalTypeId> kernelInputTypes(
      FunctionOverload overload, List<BoundExpression> children) {
    ScalarImplementation implementation = overload.scalarImplementation();
    if (implementation.isVarLength()) {
      return List.of(PhysicalTypeId.ANY);
    }
    List<PhysicalTypeId> types = new ArrayList<>(children.size());
    for (int i = 0; i < children.size(); i++) {
      types.add(parameterType(overload, i, children.get(i)).physicalType());
    }
    if (implementation == ScalarImplementation.LIST_POSITION
        && !CastRules.elementType(children.get(0).type()).equals(children.get(1).type())) {
      types.set(1, PhysicalTypeId.ANY);
    }
    return types;
  }

  /**
   * {@code LIST_TRANSFORM} or {@code LIST_FILTER}: the list in the caller's domain and the lambda's
   * body over its variables, which become lambda-variable descriptions.
   */
  private static ExpressionDescription listLambda(
      ScalarFunctionExpression function,
      Function<String, Optional<DataPos>> inputs,
      java.util.function.BiFunction<
              BoundExpression, Function<String, Optional<DataPos>>, ExpressionDescription>
          mapper) {
    FunctionOverload overload = function.overload();
    BoundExpression.LambdaExpression lambda =
        (BoundExpression.LambdaExpression) function.children().get(1);
    KernelDescriptor kernel =
        KernelDescriptors.lookup(
                overload.scalarImplementation(), List.of(PhysicalTypeId.LIST, PhysicalTypeId.ANY))
            .orElseThrow();
    List<String> variables = new ArrayList<>();
    for (BoundExpression.VariableExpression variable : lambda.variables()) {
      variables.add(variable.uniqueName());
    }
    return new ExpressionDescription.ListLambda(
        overload,
        kernel,
        mapper.apply(function.children().get(0), inputs),
        variables,
        mapper.apply(lambda.body(), inputs),
        function.type(),
        sourceOf(function));
  }

  /**
   * The logical type a child is evaluated as: its own type, except that an untyped {@code NULL}
   * literal or parameter takes the overload's parameter type.
   */
  private static LogicalTypeId parameterType(
      FunctionOverload overload, int index, BoundExpression child) {
    LogicalTypeId parameter = overload.parameterTypes().get(index);
    return isUntypedNull(child) && parameter != LogicalTypeId.ANY ? parameter : child.type().id();
  }

  private static boolean isUntypedNull(BoundExpression expression) {
    return expression instanceof LiteralExpression literal
            && literal.isNull()
            && literal.type().id() == LogicalTypeId.ANY
        || expression instanceof ParameterExpression parameter
            && parameter.type().id() == LogicalTypeId.ANY;
  }

  /** An untyped null literal or parameter evaluated as {@code type}. */
  private static ExpressionDescription untypedNull(BoundExpression expression, LogicalType type) {
    return expression instanceof ParameterExpression parameter
        ? parameter(parameter, type)
        : literal((LiteralExpression) expression, type);
  }

  /**
   * A query parameter evaluated as {@code type}: its value comes from the execution, so the plan
   * holds only its index.
   */
  private static ExpressionDescription parameter(ParameterExpression parameter, LogicalType type) {
    return new ExpressionDescription.Parameter(type, parameter.index(), sourceOf(parameter));
  }

  /**
   * The execution values of a statement's parameters, by parameter index, in the runtime constant
   * forms of {@link #literal}: built once per execution from the values of {@code names}.
   *
   * @throws IllegalArgumentException when a name has no value
   */
  public static ExecutionParameters executionParameters(
      List<String> names, ParameterValues values) {
    Object[] constants = new Object[names.size()];
    for (int i = 0; i < constants.length; i++) {
      BoundValue value = values.get(names.get(i));
      if (value == null) {
        throw new IllegalArgumentException("no value for parameter " + names.get(i));
      }
      constants[i] = constant(value);
    }
    return ExecutionParameters.of(constants);
  }

  /** The runtime constant form of a bound value. */
  private static Object constant(BoundValue value) {
    return switch (value) {
      case BoundValue.NullValue ignored -> null;
      case BoundValue.BooleanValue b -> b.value();
      case BoundValue.IntegerValue i -> integerConstant(i);
      case BoundValue.Int128Value i -> new Int128(i.low(), i.high());
      case BoundValue.Uint128Value i -> new Int128(i.low(), i.high());
      case BoundValue.DecimalValue d -> decimalConstant(d);
      case BoundValue.DoubleValue d -> d.value();
      case BoundValue.FloatValue f -> f.value();
      case BoundValue.DateValue d -> d.days();
      case BoundValue.TimestampValue t -> t.value();
      // An interval's two execution words, the native bytes read as little-endian longs.
      case BoundValue.IntervalValue i ->
          new Int128(IntervalMath.word0(i.months(), i.days()), i.micros());
      case BoundValue.StringValue s -> s.value();
      case BoundValue.BlobValue b -> b.value();
      case BoundValue.UuidValue u -> new Int128(u.low(), u.high());
      case BoundValue.StringListValue s -> s.values();
      case BoundValue.ListValue list -> list.value();
    };
  }

  /**
   * The runtime form of a decimal constant: its scaled integer in the primitive wrapper of its
   * physical type, or both words for a precision above 18.
   */
  static Object decimalConstant(BoundValue.DecimalValue value) {
    return switch (value.type().physicalType().width()) {
      case Short.BYTES -> (short) value.low();
      case Integer.BYTES -> (int) value.low();
      case Long.BYTES -> value.low();
      default -> new Int128(value.low(), value.high());
    };
  }

  /**
   * The runtime form of an integer constant: its width's primitive wrapper, holding the bit pattern
   * of an unsigned value.
   */
  static Object integerConstant(BoundValue.IntegerValue value) {
    return switch (value.type().physicalType().width()) {
      case Long.BYTES -> value.value();
      case Integer.BYTES -> (int) value.value();
      case Short.BYTES -> (short) value.value();
      default -> (byte) value.value();
    };
  }

  private static ExpressionDescription literal(LiteralExpression literal, LogicalType type) {
    return new ExpressionDescription.Literal(type, constant(literal.value()), sourceOf(literal));
  }

  private static SourceRef sourceOf(BoundExpression expression) {
    return new SourceRef(
        expression.spanStartOffset(),
        expression.spanEndOffset(),
        expression.spanLine(),
        expression.spanColumn(),
        expression.render());
  }
}
