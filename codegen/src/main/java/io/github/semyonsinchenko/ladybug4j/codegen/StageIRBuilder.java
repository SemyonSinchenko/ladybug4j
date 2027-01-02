package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.ConstantListMembership;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lowers one {@link ExpressionStageRegion} to {@link StageIR}: walks each step's expressions once
 * in scalar post-order (children left to right before their parent).
 *
 * <ul>
 *   <li>A reference to a position an earlier projection of the region wrote is that projection's
 *       node; any other reference is a column read, one per position.
 *   <li>Calls are merged only within one step: the scalar path re-evaluates every operator, and
 *       merging across a filter would evaluate a node over a wider selection. Literals are never
 *       merged, so the IR shape does not depend on literal values.
 *   <li>Literal values and the source references of fallible calls go to typed slots.
 *   <li>Literals without a physical slot type and lambda variables become {@link
 *       StageIR.Op#UNSUPPORTED} nodes, which make the region fall back to scalar.
 *   <li>A {@code CASE} lowers its branches in CASE order, each with its own call merging.
 * </ul>
 */
final class StageIRBuilder {

  private final ExpressionStageRegion region;
  private final List<StageIR.Column> columns = new ArrayList<>();
  private final Map<DataPos, Integer> columnNodes = new HashMap<>();
  private final Map<DataPos, Integer> written = new HashMap<>();
  // Targets of string choices: their node is a code, so a later step reads the CASE itself.
  private final Map<DataPos, ExpressionDescription.Case> stringChoices = new HashMap<>();
  private final List<StageIR.Node> nodes = new ArrayList<>();
  private final List<StageIR.Action> actions = new ArrayList<>();
  private final List<Integer> actionPositions = new ArrayList<>();
  private final List<StageIR.Slot> slots = new ArrayList<>();
  private Map<List<Object>, Integer> stepCalls = new HashMap<>();
  private int step;
  private int outputs;

  private StageIRBuilder(ExpressionStageRegion region) {
    this.region = region;
  }

  /**
   * The stage IR of {@code region}.
   *
   * @throws IllegalStateException if the region violates a stage IR invariant
   */
  static StageIR build(ExpressionStageRegion region) {
    StageIRBuilder builder = new StageIRBuilder(region);
    for (ExpressionStageRegion.Step step : region.steps()) {
      builder.add(step);
    }
    return new StageIR(
        region,
        builder.columns,
        builder.nodes,
        builder.actions,
        builder.actionPositions,
        builder.slots);
  }

  private void add(ExpressionStageRegion.Step regionStep) {
    stepCalls = new HashMap<>();
    switch (regionStep) {
      case ExpressionStageRegion.FilterStep filter -> {
        int root = lower(filter.predicate());
        StageIR.Node node = nodes.get(root);
        int domain = node.op() == StageIR.Op.UNSUPPORTED ? filter.rowDomain() : node.domain();
        if (domain != filter.rowDomain()) {
          throw new IllegalStateException(
              "stage IR invariant violated: filter #"
                  + filter.operatorId()
                  + " refines chunk "
                  + filter.rowDomain()
                  + " but its predicate's row domain is "
                  + domain);
        }
        action(new StageIR.RefineSelection(root, domain, step, filter.operatorId()));
      }
      case ExpressionStageRegion.ProjectionStep projection -> {
        List<Integer> roots = new ArrayList<>();
        List<Boolean> strings = new ArrayList<>();
        for (ExpressionStageRegion.Computed computed : projection.computed()) {
          boolean choice =
              computed.description() instanceof ExpressionDescription.Case alternatives
                  && isStringChoice(alternatives);
          roots.add(
              choice
                  ? stringChoice((ExpressionDescription.Case) computed.description())
                  : lower(computed.description()));
          strings.add(choice);
        }
        for (int i = 0; i < roots.size(); i++) {
          ExpressionStageRegion.Computed computed = projection.computed().get(i);
          action(
              new StageIR.WriteColumn(
                  roots.get(i),
                  computed.target(),
                  computed.flat(),
                  step,
                  projection.operatorId(),
                  outputs++,
                  strings.get(i)));
          if (strings.get(i)) {
            written.remove(computed.target());
            stringChoices.put(
                computed.target(), (ExpressionDescription.Case) computed.description());
          } else {
            stringChoices.remove(computed.target());
            written.put(computed.target(), roots.get(i));
          }
        }
      }
    }
    step++;
  }

  private void action(StageIR.Action action) {
    actions.add(action);
    actionPositions.add(nodes.size());
  }

  private int lower(ExpressionDescription description) {
    return switch (description) {
      case ExpressionDescription.Reference reference -> reference(reference);
      case ExpressionDescription.Literal literal -> literal(literal);
      case ExpressionDescription.Parameter parameter -> parameter(parameter);
      case ExpressionDescription.Function function ->
          function.kernel().capability() == VectorCapability.STRUCTURAL
              ? isConstantListMembership(function)
                  ? equalityChain(function)
                  : structural(function.kernel(), function.logicalType(), function.source())
              : ExpressionDescription.shortCircuits(function)
                  ? shortCircuit(function)
                  : call(function);
      case ExpressionDescription.ListLambda lambda ->
          structural(lambda.kernel(), lambda.logicalType(), lambda.source());
      case ExpressionDescription.LambdaVariable variable ->
          unsupported(variable.logicalType(), variable.source());
      case ExpressionDescription.Case caseExpression -> caseNode(caseExpression);
    };
  }

  /**
   * A list or array kernel, or a list lambda: an {@link StageIR.Op#UNSUPPORTED} node that keeps the
   * descriptor, so the classification reports its specific fusion boundary. Its operands are not
   * lowered; the region falls back to the scalar path, which runs the generated kernels.
   */
  private int structural(KernelDescriptor kernel, LogicalType type, SourceRef source) {
    return node(
        StageIR.Op.UNSUPPORTED,
        List.of(),
        kernel,
        -1,
        -1,
        type,
        PhysicalTypeId.ANY,
        true,
        StageIR.Encoding.FLAT,
        StageIR.FLAT,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        source);
  }

  /**
   * Whether {@code function} is {@code LIST_CONTAINS} of a list literal of at most {@link
   * ConstantListMembership#FUSED_LIST_ELEMENTS} non-null constants of the value's type, which
   * {@link #equalityChain} lowers.
   */
  private static boolean isConstantListMembership(ExpressionDescription.Function function) {
    if (function.kernel().implementation() != ScalarImplementation.LIST_CONTAINS
        || function.children().size() != 2
        || !(function.children().get(0) instanceof ExpressionDescription.Function list)
        || list.kernel().implementation() != ScalarImplementation.LIST_CREATION
        || list.children().isEmpty()
        || list.children().size() > ConstantListMembership.FUSED_LIST_ELEMENTS) {
      return false;
    }
    LogicalType element = function.children().get(1).logicalType();
    if (!ConstantListMembership.comparesByEquality(element.id())
        || KernelDescriptors.lookup(
                ScalarImplementation.EQUALS,
                List.of(element.physicalType(), element.physicalType()))
            .isEmpty()) {
      return false;
    }
    for (ExpressionDescription constant : list.children()) {
      if (!(constant instanceof ExpressionDescription.Literal literal)
          || literal.value() == null
          || !literal.logicalType().equals(element)) {
        return false;
      }
    }
    return true;
  }

  /** {@code value IN [c1, ..., cn]} as {@code value = c1 OR ... OR value = cn}. */
  private int equalityChain(ExpressionDescription.Function function) {
    SourceRef source = function.source();
    ExpressionDescription valueDescription = function.children().get(1);
    PhysicalTypeId physical = valueDescription.logicalType().physicalType();
    KernelDescriptor equals =
        KernelDescriptors.lookup(ScalarImplementation.EQUALS, List.of(physical, physical))
            .orElseThrow();
    int value = lower(valueDescription);
    int chain = -1;
    ExpressionDescription.Function list =
        (ExpressionDescription.Function) function.children().get(0);
    for (ExpressionDescription constant : list.children()) {
      int equal = callOf(equals, List.of(value, lower(constant)), LogicalType.BOOL, source);
      chain = chain < 0 ? equal : callOf(OR, List.of(chain, equal), LogicalType.BOOL, source);
    }
    return chain;
  }

  private int reference(ExpressionDescription.Reference reference) {
    DataPos position = reference.position();
    ExpressionDescription.Case choice = stringChoices.get(position);
    if (choice != null) {
      // A STRING CASE, which stays scalar with its reason.
      return caseNode(choice);
    }
    Integer projected = written.get(position);
    if (projected != null) {
      return projected;
    }
    Integer existing = columnNodes.get(position);
    if (existing != null) {
      return existing;
    }
    PhysicalTypeId physical = reference.logicalType().physicalType();
    if (physical == null) {
      return unsupported(reference.logicalType(), reference.source());
    }
    boolean flat = region.flatChunks().contains(position.chunkPosition());
    int domain = flat ? StageIR.FLAT : position.chunkPosition();
    StageIR.Encoding encoding = flat ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN;
    int column = columns.size();
    columns.add(
        new StageIR.Column(position, reference.logicalType(), physical, true, encoding, domain));
    int id =
        node(
            StageIR.Op.COLUMN,
            List.of(),
            null,
            -1,
            column,
            reference.logicalType(),
            physical,
            true,
            encoding,
            domain,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            reference.source());
    columnNodes.put(position, id);
    return id;
  }

  private int literal(ExpressionDescription.Literal literal) {
    PhysicalTypeId physical = literal.logicalType().physicalType();
    StageIR.SlotType type = physical == null ? null : StageIR.valueSlotType(physical);
    if (type == null) {
      return unsupported(literal.logicalType(), literal.source());
    }
    int slot = slots.size();
    slots.add(new StageIR.Slot(type, literal.value()));
    return node(
        StageIR.Op.LITERAL,
        List.of(),
        null,
        slot,
        -1,
        literal.logicalType(),
        physical,
        true,
        StageIR.Encoding.FLAT,
        StageIR.FLAT,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        literal.source());
  }

  /**
   * A query parameter: its own slot, filled per execution from the parameter's index, never shared
   * with a literal or another parameter node. An untyped null parameter ({@code ANY}) has no slot
   * type and runs scalar.
   */
  private int parameter(ExpressionDescription.Parameter parameter) {
    PhysicalTypeId physical = parameter.logicalType().physicalType();
    StageIR.SlotType type = physical == null ? null : StageIR.valueSlotType(physical);
    if (type == null) {
      return unsupported(parameter.logicalType(), parameter.source());
    }
    int slot = slots.size();
    slots.add(new StageIR.Slot(type, null, parameter.index()));
    return node(
        StageIR.Op.PARAMETER,
        List.of(),
        null,
        slot,
        -1,
        parameter.logicalType(),
        physical,
        true,
        StageIR.Encoding.FLAT,
        StageIR.FLAT,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        parameter.source());
  }

  private int call(ExpressionDescription.Function function) {
    List<Integer> inputs = new ArrayList<>();
    for (ExpressionDescription child : function.children()) {
      inputs.add(lower(child));
    }
    return callOf(function.kernel(), inputs, function.logicalType(), function.source());
  }

  /** A {@link StageIR.Op#CALL} of {@code kernel} over already lowered {@code inputs}. */
  private int callOf(
      KernelDescriptor kernel, List<Integer> inputs, LogicalType type, SourceRef source) {
    // A decimal kernel's constants come from the result type, so the type is part of the key.
    List<Object> key = List.of(kernel, inputs, type);
    Integer existing = stepCalls.get(key);
    if (existing != null) {
      return existing;
    }
    int domain = StageIR.FLAT;
    boolean nullable = false;
    for (int input : inputs) {
      StageIR.Node node = nodes.get(input);
      if (node.op() == StageIR.Op.UNSUPPORTED) {
        return unsupported(type, source);
      }
      if (node.domain() != StageIR.FLAT && domain == StageIR.FLAT) {
        domain = node.domain();
      }
      nullable |= node.nullable();
    }
    if (kernel.nullRule() == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
      nullable = false;
    }
    int slot = -1;
    if (kernel.errorBehavior() != ErrorBehavior.NEVER) {
      slot = slots.size();
      slots.add(new StageIR.Slot(StageIR.SlotType.SOURCE_REF, source));
    }
    int id =
        node(
            StageIR.Op.CALL,
            inputs,
            kernel,
            slot,
            -1,
            type,
            kernel.outputType(),
            nullable,
            domain == StageIR.FLAT ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN,
            domain,
            kernel.errorBehavior(),
            kernel.sideEffect(),
            source);
    stepCalls.put(key, id);
    return id;
  }

  /**
   * A {@link StageIR.Op#CASE} over its branches lowered in CASE order. Calls are not merged across
   * the CASE boundary in either direction: a guarded branch computes its nodes only for its own
   * rows, so no node outside may read them, and a branch must not read a node it did not compute.
   */
  private int caseNode(ExpressionDescription.Case description) {
    Map<List<Object>, Integer> outer = stepCalls;
    List<Integer> inputs = new ArrayList<>();
    for (ExpressionDescription child : description.children()) {
      stepCalls = new HashMap<>();
      inputs.add(lower(child));
    }
    stepCalls = outer;
    return caseOf(inputs, description.logicalType(), description.source());
  }

  /**
   * Whether a projected {@code CASE} has a {@code STRING} result chosen from constants: every THEN
   * and the ELSE is a {@code STRING} literal or parameter, or a null literal. Such a CASE is only
   * written, so the stage may compute the choice and leave the bytes to the region.
   */
  private static boolean isStringChoice(ExpressionDescription.Case alternatives) {
    if (alternatives.logicalType().physicalType() != PhysicalTypeId.STRING) {
      return false;
    }
    List<ExpressionDescription> results = new ArrayList<>(alternatives.thens());
    results.add(alternatives.elseExpression());
    for (ExpressionDescription result : results) {
      boolean constant =
          result instanceof ExpressionDescription.Literal literal
                  && (literal.value() == null
                      || literal.logicalType().physicalType() == PhysicalTypeId.STRING)
              || result instanceof ExpressionDescription.Parameter parameter
                  && parameter.logicalType().physicalType() == PhysicalTypeId.STRING;
      if (!constant) {
        return false;
      }
    }
    return true;
  }

  /**
   * A projected {@code CASE} with a {@code STRING} result chosen from constants, lowered as the
   * {@code INT32} CASE of the chosen result's {@code UTF8} slot (null for a null literal): the
   * conditions lower as in {@link #caseNode}, each result adds its slot without a node, and the
   * region writes the slot's string for each row's code.
   */
  private int stringChoice(ExpressionDescription.Case alternatives) {
    Map<List<Object>, Integer> outer = stepCalls;
    List<Integer> inputs = new ArrayList<>();
    List<ExpressionDescription> children = alternatives.children();
    for (int i = 0; i < children.size(); i++) {
      stepCalls = new HashMap<>();
      ExpressionDescription child = children.get(i);
      boolean condition = i % 2 == 0 && i < children.size() - 1;
      if (condition) {
        inputs.add(lower(child));
        continue;
      }
      Integer code = null;
      if (child instanceof ExpressionDescription.Literal literal && literal.value() != null) {
        slots.add(new StageIR.Slot(StageIR.SlotType.UTF8, literal.value()));
        code = slots.size() - 1;
      } else if (child instanceof ExpressionDescription.Parameter parameter) {
        slots.add(new StageIR.Slot(StageIR.SlotType.UTF8, null, parameter.index()));
        code = slots.size() - 1;
      } else if (!(child instanceof ExpressionDescription.Literal)) {
        throw new IllegalStateException("not a string choice: " + child);
      }
      inputs.add(
          lower(new ExpressionDescription.Literal(LogicalTypeId.INT32, code, child.source())));
    }
    stepCalls = outer;
    return caseOf(inputs, LogicalType.of(LogicalTypeId.INT32), alternatives.source());
  }

  /**
   * An {@code AND} or {@code OR} whose right operand may raise, lowered as the guarded {@link
   * StageIR.Op#CASE} {@code CASE WHEN NOT l THEN false ELSE l AND r END} ({@code CASE WHEN l THEN
   * true ELSE l OR r END}), so the right operand's nodes run only at the rows the left leaves
   * undecided. The left operand is lowered once, in the first WHEN, which runs over every row of
   * the CASE, and the ELSE reads it from there.
   */
  private int shortCircuit(ExpressionDescription.Function function) {
    boolean and = function.kernel().implementation() == ScalarImplementation.AND;
    SourceRef source = function.source();
    Map<List<Object>, Integer> outer = stepCalls;
    List<Integer> inputs = new ArrayList<>();
    stepCalls = new HashMap<>();
    int left = lower(function.children().get(0));
    inputs.add(and ? callOf(NOT, List.of(left), LogicalType.BOOL, source) : left);
    stepCalls = new HashMap<>();
    inputs.add(lower(new ExpressionDescription.Literal(LogicalTypeId.BOOL, !and, source)));
    stepCalls = new HashMap<>();
    int right = lower(function.children().get(1));
    inputs.add(callOf(function.kernel(), List.of(left, right), function.logicalType(), source));
    stepCalls = outer;
    return caseOf(inputs, function.logicalType(), source);
  }

  private static final KernelDescriptor OR =
      KernelDescriptors.lookup(
              ScalarImplementation.OR, List.of(PhysicalTypeId.BOOL, PhysicalTypeId.BOOL))
          .orElseThrow();

  private static final KernelDescriptor NOT =
      KernelDescriptors.lookup(ScalarImplementation.NOT, List.of(PhysicalTypeId.BOOL))
          .orElseThrow();

  private int caseOf(List<Integer> inputs, LogicalType type, SourceRef source) {
    PhysicalTypeId physical = type.physicalType();
    int domain = StageIR.FLAT;
    boolean nullable = false;
    for (int i = 0; i < inputs.size(); i++) {
      StageIR.Node node = nodes.get(inputs.get(i));
      if (node.op() == StageIR.Op.UNSUPPORTED || physical == null) {
        return unsupported(type, source);
      }
      if (node.domain() != StageIR.FLAT && domain == StageIR.FLAT) {
        domain = node.domain();
      }
      boolean condition = i % 2 == 0 && i < inputs.size() - 1;
      nullable |= !condition && node.nullable();
    }
    return node(
        StageIR.Op.CASE,
        inputs,
        null,
        -1,
        -1,
        type,
        physical,
        nullable,
        domain == StageIR.FLAT ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN,
        domain,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        source);
  }

  private int unsupported(LogicalType type, SourceRef source) {
    return node(
        StageIR.Op.UNSUPPORTED,
        List.of(),
        null,
        -1,
        -1,
        type,
        PhysicalTypeId.ANY,
        true,
        StageIR.Encoding.FLAT,
        StageIR.FLAT,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        source);
  }

  private int node(
      StageIR.Op op,
      List<Integer> inputs,
      KernelDescriptor kernel,
      int slot,
      int column,
      LogicalType logicalType,
      PhysicalTypeId physicalType,
      boolean nullable,
      StageIR.Encoding encoding,
      int domain,
      ErrorBehavior errorBehavior,
      SideEffect sideEffect,
      SourceRef source) {
    int id = nodes.size();
    nodes.add(
        new StageIR.Node(
            id,
            op,
            inputs,
            kernel,
            slot,
            column,
            logicalType,
            physicalType,
            nullable,
            encoding,
            domain,
            errorBehavior,
            sideEffect,
            source,
            step,
            -1));
    return id;
  }
}
