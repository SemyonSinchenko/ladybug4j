package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import java.lang.foreign.MemorySegment;

/**
 * One function family's batch kernel, generated at build time. A function evaluator chooses its
 * kernel once at creation, so each batch makes one interface call. The kernel then dispatches once
 * on the batch's exact facts - each operand's flatness and may-have-nulls flag and the selection
 * form - to a loop specialized for them, never on density or any estimate (change 124.9, design
 * D1). Its dense loops read every fixed-width lane of a word, unselected and null lanes included,
 * only for a total definition, and discard those results; its per-row loops read only selected
 * positions. Variable-width, offset, and nested inputs are read only at selected positions. Boolean
 * and validity outputs are written one 64-bit word at a time. A structural kernel reads its list
 * operands through the operands' accesses and writes a list or element result through the context's
 * output cursor, which the evaluator binds before and completes after the call.
 */
interface Kernel {

  /**
   * Runs one batch. In {@link KernelLoops#RESULT} mode it evaluates the selected positions into
   * {@code out}, a write view at base zero, and returns zero. In a filter mode - {@link
   * KernelLoops#INDEXED} over an {@code ALL} or {@code INDEXED} selection, {@link
   * KernelLoops#BITMASK} over a {@code BITMASK} selection - it writes the selected positions whose
   * Boolean result is a valid {@code true} into {@code survivors}, begun by the chunk's selection
   * writer, in the pass that computes them, writes no result vector, and returns how many indexed
   * positions it wrote (zero for a bitmask). Only a kernel whose {@link #filters()} is {@code true}
   * runs in a filter mode.
   *
   * @param rows the evaluator's reusable word-at-a-time output of the per-row loops
   * @throws ExpressionEvaluationException at the first failing selected position in ascending order
   */
  int run(
      Operand[] operands,
      SelectionVector selection,
      VectorView out,
      MemorySegment survivors,
      int mode,
      RowOutput rows,
      StructuralContext context,
      SourceRef source,
      ErrorSink errors);

  /** Whether the kernel runs as a filter: a Boolean kernel that writes no structural output. */
  default boolean filters() {
    return false;
  }
}
