package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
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
  private final DataChunk flatChunk;
  private final ValueVector result;
  private final boolean flat;
  private boolean closed;

  private FunctionExpressionEvaluator(
      ExpressionDescription.Function description,
      List<ExpressionEvaluator> children,
      Kernel kernel,
      DataChunk flatChunk,
      ValueVector result) {
    this.description = description;
    this.children = children;
    this.kernel = kernel;
    this.flatChunk = flatChunk;
    this.result = result;
    this.flat = flatChunk != null;
    this.operands = new Operand[children.size()];
    for (int i = 0; i < operands.length; i++) {
      operands[i] = new Operand(children.get(i));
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
    Kernel kernel = kernelOf(function.kernel());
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
    VectorLayout layout = resultLayout(function.kernel().outputType());
    if (shared != null) {
      ValueVector result = ValueVector.allocate(layout, shared.capacity(), shared, governor, scope);
      return new FunctionExpressionEvaluator(function, children, kernel, null, result);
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
      return new FunctionExpressionEvaluator(function, children, kernel, chunk, result);
    } catch (RuntimeException | Error failure) {
      chunk.close();
      throw failure;
    }
  }

  private static Kernel kernelOf(KernelDescriptor descriptor) {
    return switch (descriptor.implementation()) {
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          new ComparisonKernels(descriptor.implementation(), descriptor.inputTypes().get(0));
      case AND -> new BooleanKernels();
      case IS_NOT_NULL -> new NullKernels();
      case CONTAINS -> new StringContainsKernel();
      case TO_DATE -> new DateCastKernel();
      case AGGREGATE, UNIMPLEMENTED ->
          throw new IllegalArgumentException(
              descriptor.implementation() + " has no scalar evaluation kernel");
    };
  }

  private static VectorLayout resultLayout(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> VectorLayout.booleanLayout(true);
      case INT32 -> VectorLayout.fixedWidth(4, true);
      default -> throw new IllegalArgumentException("no function result layout for " + type);
    };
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
    // Nothing of a previous batch stays published while this batch's children may still fail.
    result.setBaseAndCount(0, 0);
    for (ExpressionEvaluator child : children) {
      child.evaluate();
    }
    SelectionVector selection = result.state().selection();
    int lastPosition = selection.lastPosition();
    for (Operand operand : operands) {
      operand.bind(lastPosition);
    }
    result.resetForReuse();
    result.setBaseAndCount(0, lastPosition + 1);
    VectorView out = result.openWriteView(0, result.count());
    try {
      kernel.execute(operands, selection, out, description.source());
    } catch (RuntimeException | Error failure) {
      result.setBaseAndCount(0, 0);
      throw failure;
    }
  }

  @Override
  public boolean select(DataChunk chunk) {
    evaluate();
    return Selections.select(result, flat, chunk, description.source());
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
    if (flatChunk != null) {
      flatChunk.close();
    } else {
      result.close();
    }
  }
}
