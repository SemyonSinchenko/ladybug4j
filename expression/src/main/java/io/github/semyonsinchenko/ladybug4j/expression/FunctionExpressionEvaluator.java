package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.spi.ScalarDefinition;
import java.util.List;

/**
 * Native {@code FunctionExpressionEvaluator}: evaluates every child left to right, then runs the
 * kernel chosen at creation over the result row domain's selection.
 *
 * <p>The result state follows native {@code resolveResultStateFromChildren}: the result shares the
 * first unflat child's {@link DataChunkState}; when every child is flat, the evaluator owns a
 * one-row flat chunk instead. Two unflat children of different states are a planner invariant
 * violation, rejected at creation. The result vector is allocated once at the state's capacity and
 * reset, not reallocated, for every batch; a failed batch leaves it with an empty window.
 */
final class FunctionExpressionEvaluator implements ExpressionEvaluator {

  private final ExpressionDescription.Function description;
  private final List<ExpressionEvaluator> children;
  private final Operand[] operands;
  private final Kernel kernel;
  private final StructuralContext context;
  private final ErrorSink errors = new ErrorSink();
  private final RowOutput rows = new RowOutput();
  private final DataChunk flatChunk;
  private final ValueVector result;
  private final boolean flat;
  private boolean closed;

  private FunctionExpressionEvaluator(
      ExpressionDescription.Function description,
      List<ExpressionEvaluator> children,
      Kernel kernel,
      StructuralContext context,
      DataChunk flatChunk,
      ValueVector result) {
    this.description = description;
    this.children = children;
    this.kernel = kernel;
    this.context = context;
    this.flatChunk = flatChunk;
    this.result = result;
    this.flat = flatChunk != null;
    this.operands = new Operand[children.size()];
    for (int i = 0; i < operands.length; i++) {
      operands[i] =
          new Operand(children.get(i), context.accesses == null ? null : context.accesses[i]);
    }
  }

  /**
   * Creates the evaluator over already created {@code children}, which it then owns: on failure the
   * caller still owns and closes them.
   */
  static FunctionExpressionEvaluator create(
      ExpressionDescription.Function function,
      List<ExpressionEvaluator> children,
      MemoryGovernor governor,
      MemoryScope scope) {
    Kernel kernel =
        function.overload().implementation() instanceof ScalarDefinition definition
            ? new PluginKernel(function.overload(), definition)
            : GeneratedKernels.lookup(
                function.kernel(),
                function.kernel().constants().isEmpty()
                    ? new long[0]
                    : KernelDescriptors.constants(
                        function.kernel(), childTypes(function), function.logicalType()));
    DataChunkState shared = null;
    for (ExpressionEvaluator child : children) {
      if (child.isResultFlat()) {
        continue;
      }
      DataChunkState state = child.resultVector().state();
      if (shared == null) {
        shared = state;
      } else if (shared != state) {
        throw new IllegalStateException(
            "planner invariant violated: "
                + function.source().renderedText()
                + " reads unflat vectors of two factorization domains");
      }
    }
    VectorLayout layout = NestedVectors.layoutOf(function.logicalType());
    if (!layout.isSupported()) {
      throw new IllegalArgumentException("no function result layout for " + function.logicalType());
    }
    List<LogicalType> childTypes = new java.util.ArrayList<>(children.size());
    for (ExpressionDescription child : function.children()) {
      childTypes.add(child.logicalType());
    }
    int capacity = shared != null ? shared.capacity() : 1;
    StructuralContext context =
        StructuralContext.create(function, childTypes, layout, capacity, governor);
    try {
      if (shared != null) {
        ValueVector result = ValueVector.allocate(layout, capacity, shared, governor, scope);
        return new FunctionExpressionEvaluator(function, children, kernel, context, null, result);
      }
      DataChunk chunk = DataChunk.create(1, governor, scope);
      try {
        chunk.setFlatSingleValue(0);
        chunk.setCount(1);
        ValueVector result = ValueVector.allocate(layout, 1, chunk.state(), governor, scope);
        try {
          chunk.setVector(0, result);
        } catch (RuntimeException | Error failure) {
          result.close();
          throw failure;
        }
        return new FunctionExpressionEvaluator(function, children, kernel, context, chunk, result);
      } catch (RuntimeException | Error failure) {
        chunk.close();
        throw failure;
      }
    } catch (RuntimeException | Error failure) {
      context.close();
      throw failure;
    }
  }

  @Override
  public ValueVector resultVector() {
    return result;
  }

  @Override
  public DataChunk ownedResultChunk() {
    return flatChunk;
  }

  @Override
  public boolean isResultFlat() {
    return flat;
  }

  @Override
  public void evaluate() {
    int lastPosition = evaluateChildren();
    SelectionVector selection = result.state().selection();
    // Only the result rows are made valid: the reset costs the rows, not the capacity.
    result.resetForBatch(lastPosition + 1);
    result.setBaseAndCount(0, lastPosition + 1);
    VectorView out = result.openWriteView(0, result.count());
    try {
      context.bindOutput(result);
      kernel.run(
          operands,
          selection,
          out,
          null,
          KernelLoops.RESULT,
          rows,
          context,
          description.source(),
          errors);
      context.finishOutput();
    } catch (RuntimeException | Error failure) {
      result.setBaseAndCount(0, 0);
      throw failure;
    }
  }

  /**
   * Evaluates the children and binds the operands for this batch; returns the last selected
   * position of the result domain. The result window is empty until the kernel has run.
   */
  private int evaluateChildren() {
    // Nothing of a previous batch stays published while this batch's children may still fail.
    result.setBaseAndCount(0, 0);
    for (int i = 0; i < children.size(); i++) {
      children.get(i).evaluate();
    }
    int lastPosition = result.state().selection().lastPosition();
    for (Operand operand : operands) {
      operand.bind(lastPosition);
    }
    if (context.arguments != null) {
      for (int i = 0; i < operands.length; i++) {
        context.arguments.mapRows(i, operands[i].flat, operands[i].fixedRow);
      }
    }
    return lastPosition;
  }

  /**
   * A Boolean kernel over an unflat domain filters in the pass that computes it and leaves the
   * result window empty; every other evaluator evaluates, then refines from the result vector.
   */
  @Override
  public boolean select(DataChunk chunk) {
    if (flat || !kernel.filters()) {
      evaluate();
      return Selections.select(result, flat, chunk, description.source());
    }
    evaluateChildren();
    return Selections.filter(
        kernel, operands, result.state(), chunk, rows, context, description.source(), errors);
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (int i = children.size() - 1; i >= 0; i--) {
      children.get(i).close();
    }
    context.close();
    if (flatChunk != null) {
      flatChunk.close();
    } else {
      result.close();
    }
  }

  /** The logical types of a function's children, which its kernel constants derive from. */
  private static List<LogicalType> childTypes(ExpressionDescription.Function function) {
    List<LogicalType> types = new java.util.ArrayList<>(function.children().size());
    for (ExpressionDescription child : function.children()) {
      types.add(child.logicalType());
    }
    return types;
  }
}
