package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.NestedFields;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArgumentAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NestedComparator;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StructWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.UnionWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The worker-local structural state one function evaluator's generated kernel borrows: a {@link
 * ValueAccess} per operand, the {@link ArgumentAccess} of a variable-arity kernel, the output
 * cursor of a list-, struct-, union-, or value-producing kernel, and the nested comparator of a
 * nested comparison, nested element search, or nested map key. Everything is resolved once from the
 * complete operand and result types when the evaluator is created and rebound per batch: the
 * extracted child of {@code STRUCT_EXTRACT} and {@code UNION_EXTRACT} comes from the bound literal
 * key through {@link NestedFields}, and a comparison of two structs or unions whose types differ
 * only in their own names reads the right operand under the left's layout. Generated classes
 * receive the context as an argument and never store it.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), owned and closed by its evaluator. Not
 * thread-safe.
 */
final class StructuralContext implements AutoCloseable {

  /** The context of a kernel without structural operands. */
  static final StructuralContext NONE =
      new StructuralContext(null, null, null, null, null, null, null, null);

  final ValueAccess[] accesses;
  final ArgumentAccess arguments;
  final ListWriter lists;
  final ValueWriter values;
  final StructWriter structs;
  final UnionWriter unions;
  final NestedComparator comparator;
  private final MemoryMetrics metrics;

  private StructuralContext(
      ValueAccess[] accesses,
      ArgumentAccess arguments,
      ListWriter lists,
      ValueWriter values,
      StructWriter structs,
      UnionWriter unions,
      NestedComparator comparator,
      MemoryMetrics metrics) {
    this.metrics = metrics;
    this.accesses = accesses;
    this.arguments = arguments;
    this.lists = lists;
    this.values = values;
    this.structs = structs;
    this.unions = unions;
    this.comparator = comparator;
  }

  /**
   * The context of {@code function} over children of {@code childTypes}, with a result of {@code
   * resultLayout} in vectors of {@code capacity} rows; {@link #NONE} for a non-structural kernel.
   */
  static StructuralContext create(
      ExpressionDescription.Function function,
      List<LogicalType> childTypes,
      VectorLayout resultLayout,
      int capacity,
      MemoryGovernor governor) {
    if (function.kernel().capability() != VectorCapability.STRUCTURAL) {
      return NONE;
    }
    ValueAccess[] accesses = new ValueAccess[childTypes.size()];
    for (int i = 0; i < accesses.length; i++) {
      LogicalType type = childTypes.get(i);
      // An untyped NULL argument is a Boolean-layout literal, as the literal evaluator builds it.
      accesses[i] =
          new ValueAccess(
              type.id() == LogicalTypeId.ANY
                  ? VectorLayout.booleanLayout(true)
                  : NestedVectors.layoutOf(type));
    }
    ScalarImplementation implementation = function.kernel().implementation();
    ArgumentAccess arguments = implementation.isVarLength() ? new ArgumentAccess(accesses) : null;
    if (implementation == ScalarImplementation.STRUCT_EXTRACT
        || implementation == ScalarImplementation.UNION_EXTRACT) {
      LogicalType parent = childTypes.get(0);
      int field = NestedFields.fieldIndex(parent, literalKey(function));
      accesses[0].selectChild(NestedFields.childIndex(parent, field));
    }
    ListWriter lists = null;
    ValueWriter values = null;
    StructWriter structs = null;
    UnionWriter unions = null;
    NestedComparator comparator = null;
    try {
      switch (resultLayout.form()) {
        case LIST, FIXED_LIST ->
            lists =
                implementation == ScalarImplementation.LIST_EXTRACT
                        || implementation == ScalarImplementation.STRUCT_EXTRACT
                        || implementation == ScalarImplementation.UNION_EXTRACT
                    ? null
                    : new ListWriter(resultLayout, governor);
        case STRUCT ->
            structs =
                implementation == ScalarImplementation.STRUCT_PACK
                    ? new StructWriter(resultLayout, governor)
                    : implementation == ScalarImplementation.PATTERN_PACK
                        // A node value's _ID is field 0, a relationship value's field 3.
                        ? new StructWriter(
                            resultLayout,
                            function.logicalType().id() == LogicalTypeId.REL ? 3 : 0,
                            governor)
                        : null;
        case DENSE_UNION ->
            unions =
                implementation == ScalarImplementation.UNION_VALUE
                    ? new UnionWriter(resultLayout, governor)
                    : null;
        case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED -> {}
      }
      if (lists == null && structs == null && unions == null && writesValue(implementation)) {
        values = new ValueWriter(resultLayout, capacity, governor);
      }
      LogicalType compared = comparedType(implementation, childTypes);
      if (compared != null) {
        boolean namesDiffer = isComparison(implementation) && !childTypes.get(1).equals(compared);
        if (namesDiffer) {
          accesses[1].compareAs(NestedVectors.layoutOf(compared));
        }
        comparator = new NestedComparator(KeyShape.of(compared), namesDiffer, governor);
      }
    } catch (RuntimeException | Error failure) {
      if (lists != null) {
        lists.close();
      }
      if (values != null) {
        values.close();
      }
      if (structs != null) {
        structs.close();
      }
      if (unions != null) {
        unions.close();
      }
      throw failure;
    }
    return new StructuralContext(
        accesses, arguments, lists, values, structs, unions, comparator, governor.metrics());
  }

  /** Whether the kernel writes one value of any layout per row through a {@link ValueWriter}. */
  private static boolean writesValue(ScalarImplementation implementation) {
    return implementation == ScalarImplementation.LABEL
        || implementation == ScalarImplementation.LIST_EXTRACT
        || implementation == ScalarImplementation.STRUCT_EXTRACT
        || implementation == ScalarImplementation.UNION_EXTRACT
        || implementation == ScalarImplementation.UNION_TAG;
  }

  private static boolean isComparison(ScalarImplementation implementation) {
    return implementation == ScalarImplementation.EQUALS
        || implementation == ScalarImplementation.NOT_EQUALS
        || implementation == ScalarImplementation.LESS_THAN
        || implementation == ScalarImplementation.LESS_THAN_EQUALS
        || implementation == ScalarImplementation.GREATER_THAN
        || implementation == ScalarImplementation.GREATER_THAN_EQUALS;
  }

  /** The bound literal key of an extraction, as its UTF-8 text. */
  private static String literalKey(ExpressionDescription.Function function) {
    if (!(function.children().get(1) instanceof ExpressionDescription.Literal literal)
        || !(literal.value() instanceof Utf8Constant key)) {
      throw new IllegalArgumentException(
          function.kernel().implementation() + " needs a bound STRING literal key");
    }
    return new String(key.copyBytes(), StandardCharsets.UTF_8);
  }

  /**
   * The nested type a kernel compares: both operands of a list comparison, or the element of a
   * search for a nested element; {@code null} when no nested comparison runs.
   */
  private static LogicalType comparedType(
      ScalarImplementation implementation, List<LogicalType> childTypes) {
    return switch (implementation) {
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          childTypes.get(0);
      case LIST_CONTAINS, LIST_POSITION -> {
        LogicalType element = childTypes.get(1);
        yield isNested(element) && element.equals(CastRules.elementType(childTypes.get(0)))
            ? element
            : null;
      }
      case MAP_EXTRACT -> {
        LogicalType key = childTypes.get(1);
        yield isNested(key) ? key : null;
      }
      case UNIMPLEMENTED,
          LABEL,
          PATTERN_PACK,
          AND,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT ->
          null;
    };
  }

  private static boolean isNested(LogicalType type) {
    LogicalTypeId id = type.id();
    return id == LogicalTypeId.LIST
        || id == LogicalTypeId.ARRAY
        || id == LogicalTypeId.STRUCT
        || id == LogicalTypeId.MAP
        || id == LogicalTypeId.UNION;
  }

  /** Binds the batch's result vector to the output cursor. */
  void bindOutput(ValueVector result) {
    if (lists != null) {
      lists.bind(result);
    } else if (values != null) {
      values.bind(result);
    } else if (structs != null) {
      structs.bind(result);
    } else if (unions != null) {
      unions.bind(result);
    }
  }

  /**
   * Completes the batch's output and records the element bytes it copied as {@link
   * CopyReason#RESULT}, once per batch; a failed batch publishes nothing and records nothing.
   */
  void finishOutput() {
    long copied = 0;
    if (lists != null) {
      lists.finish();
      copied = lists.takeCopiedBytes();
    } else if (values != null) {
      values.finish();
      copied = values.takeCopiedBytes();
    } else if (structs != null) {
      structs.finish();
      copied = structs.takeCopiedBytes();
    } else if (unions != null) {
      unions.finish();
      copied = unions.takeCopiedBytes();
    }
    if (copied > 0) {
      metrics.recordCopy(CopyReason.RESULT, copied);
    }
  }

  @Override
  public void close() {
    if (lists != null) {
      lists.close();
    }
    if (values != null) {
      values.close();
    }
    if (structs != null) {
      structs.close();
    }
    if (unions != null) {
      unions.close();
    }
    if (comparator != null) {
      comparator.close();
    }
  }
}
