package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;

/**
 * One function family's batch kernel. A function evaluator chooses its kernel once at creation, so
 * each batch makes one interface call; the kernel then branches once on the selection form and runs
 * a primitive loop over the selected positions, writing results at those positions of {@code out}.
 * Unselected positions are never read. A structural kernel reads its list operands through the
 * operands' accesses and writes a list or element result through the context's output cursor, which
 * the evaluator binds before and completes after the call.
 */
interface Kernel {

  /**
   * Evaluates the selected positions of one batch.
   *
   * @throws ExpressionEvaluationException at the first failing position in ascending order
   */
  void execute(
      Operand[] operands,
      SelectionVector selection,
      VectorView out,
      StructuralContext context,
      SourceRef source,
      ErrorSink errors);
}
