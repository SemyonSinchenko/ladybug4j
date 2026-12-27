package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.function.PluginHandles;
import io.github.semyonsinchenko.ladybug4j.function.PluginHandles.Lane;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.spi.ScalarDefinition;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.List;

/**
 * The generic kernel of a plugin scalar overload: calls its {@link ScalarDefinition} once per
 * selected row whose inputs are all valid, and writes null where any input is null. Inputs and the
 * result travel as {@code long} bits through {@link PluginHandles}. It runs only in {@link
 * KernelLoops#RESULT} mode and is never fused.
 *
 * <p>Lifetime: one per function evaluator, worker-local.
 */
final class PluginKernel implements Kernel {

  private final String function;
  private final MethodHandle bits;
  private final Lane[] inputs;
  private final Lane output;

  PluginKernel(FunctionOverload overload, ScalarDefinition definition) {
    this.function = overload.name();
    List<LogicalTypeId> parameters = overload.parameterTypes();
    this.inputs = new Lane[parameters.size()];
    for (int i = 0; i < inputs.length; i++) {
      inputs[i] = Lane.of(function, parameters.get(i));
    }
    this.output = Lane.of(function, overload.returnType());
    this.bits = PluginHandles.asBits(definition.handle(), inputs, output);
  }

  @Override
  public int run(
      Operand[] operands,
      SelectionVector selection,
      VectorView out,
      MemorySegment survivors,
      int mode,
      RowOutput rows,
      StructuralContext context,
      SourceRef source,
      ErrorSink errors) {
    if (mode != KernelLoops.RESULT) {
      throw new IllegalStateException(function + ": a plugin kernel never filters");
    }
    rows.begin(mode, out, survivors, false);
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int position = selection.start(); position < end; position++) {
          evaluate(operands, position, out, rows, source);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          evaluate(operands, positions.get(NativeLayouts.LE_INT, (long) i << 2), out, rows, source);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int position = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            evaluate(operands, position, out, rows, source);
          }
        }
      }
    }
    return rows.finish();
  }

  /** One selected position: null when an input is null, else the definition's value. */
  private void evaluate(
      Operand[] operands, int position, VectorView out, RowOutput rows, SourceRef source) {
    long a0 = 0;
    long a1 = 0;
    long a2 = 0;
    for (int i = 0; i < operands.length; i++) {
      Operand operand = operands[i];
      int row = operand.flat ? operand.fixedRow : position;
      long index = operand.base + row;
      if (operand.mayHaveNulls && !Validity.isValid(operand.validity, index)) {
        rows.addNull(position);
        return;
      }
      long value = PluginHandles.read(operand.data, index, inputs[i]);
      switch (i) {
        case 0 -> a0 = value;
        case 1 -> a1 = value;
        default -> a2 = value;
      }
    }
    long result;
    try {
      result =
          switch (operands.length) {
            case 0 -> (long) bits.invokeExact();
            case 1 -> (long) bits.invokeExact(a0);
            case 2 -> (long) bits.invokeExact(a0, a1);
            default -> (long) bits.invokeExact(a0, a1, a2);
          };
    } catch (Error fatal) {
      throw fatal;
    } catch (Throwable failure) {
      throw new ExpressionEvaluationException(
          source,
          position,
          FunctionValueException.runtime(function + " failed: " + failure.getMessage()));
    }
    PluginHandles.write(out.data(), out.base() + position, output, result);
  }
}
