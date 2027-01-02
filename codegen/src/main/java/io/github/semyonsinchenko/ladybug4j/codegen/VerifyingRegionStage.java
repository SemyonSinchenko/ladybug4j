package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.ArrayList;
import java.util.List;

/**
 * Verification mode: every batch runs through the region's scalar operators, which publish and
 * drive the pipeline, and through the generated stage into separate outputs, which publish nothing.
 * A tap between the region's input and its scalar operators evaluates the generated stage on each
 * batch the scalar operators pull; when the scalar operators produce, drop, or fail a batch, the
 * generated outcome must agree on survival, every refined domain's selected positions and form,
 * every projected value and validity at the selected rows, and the first error. A disagreement
 * fails the query with {@link CodegenVerificationException}.
 *
 * <p>Test and debug infrastructure; part of the cache key.
 *
 * <p>Lifetime: shared by the workers of executions of one prepared statement ({@code
 * IMMUTABLE_PLAN}).
 */
final class VerifyingRegionStage implements RegionStage {

  private final GeneratedRegionStage generated;
  private final PhysicalPlan plan;

  VerifyingRegionStage(GeneratedRegionStage generated, PhysicalPlan plan) {
    this.generated = generated;
    this.plan = plan;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    GeneratedRegionState dry = new GeneratedRegionState(generated, worker, null, false);
    List<OperatorLocalState> scalar = new ArrayList<>();
    try {
      Tap tap = new Tap(input, dry);
      OperatorLocalState state = tap;
      for (int operator : generated.ir.region().operatorIds()) {
        state = plan.operator(operator).createLocalState(worker, state);
        scalar.add(state);
      }
      return new Verifying(worker, tap, dry, scalar);
    } catch (RuntimeException | Error failure) {
      for (int i = scalar.size() - 1; i >= 0; i--) {
        scalar.get(i).close();
      }
      dry.close();
      throw failure;
    }
  }

  /** Evaluates the generated stage on every batch the scalar operators pull. */
  private final class Tap implements OperatorLocalState {
    private final OperatorLocalState input;
    private final GeneratedRegionState dry;
    boolean pending;
    boolean passed;
    ExpressionEvaluationException error;

    Tap(OperatorLocalState input, GeneratedRegionState dry) {
      this.input = input;
      this.dry = dry;
    }

    @Override
    public boolean getNextTuple() {
      if (pending) {
        // The scalar operators pulled again: they dropped the previous batch.
        requireDropped();
      }
      if (!input.getNextTuple()) {
        return false;
      }
      error = null;
      try {
        passed = dry.evaluateBatch();
      } catch (ExpressionEvaluationException failure) {
        error = failure;
        passed = false;
      }
      pending = true;
      return true;
    }

    void requireDropped() {
      pending = false;
      if (error != null) {
        throw mismatch(
            dry, "the generated stage failed at row " + error.row() + ", scalar did not");
      }
      if (passed) {
        throw mismatch(dry, "the generated stage kept a batch the scalar filters dropped");
      }
    }

    @Override
    public void close() {}
  }

  private final class Verifying implements OperatorLocalState {
    private final WorkerContext worker;
    private final Tap tap;
    private final GeneratedRegionState dry;
    private final List<OperatorLocalState> scalar;
    private final SelectionCursor cursor = new SelectionCursor();
    private boolean closed;

    Verifying(
        WorkerContext worker, Tap tap, GeneratedRegionState dry, List<OperatorLocalState> scalar) {
      this.worker = worker;
      this.tap = tap;
      this.dry = dry;
      this.scalar = scalar;
    }

    @Override
    public boolean getNextTuple() {
      boolean produced;
      try {
        produced = scalar.getLast().getNextTuple();
      } catch (QueryExecutionException failure) {
        if (failure.getCause() instanceof ExpressionEvaluationException expected) {
          requireSameError(expected);
        }
        throw failure;
      }
      if (!produced) {
        return false;
      }
      tap.pending = false;
      try {
        if (tap.error != null) {
          throw mismatch(
              dry, "the generated stage failed at row " + tap.error.row() + ", scalar did not");
        }
        if (!tap.passed) {
          throw mismatch(
              dry,
              "the generated stage dropped a batch the scalar filters kept, first kept row "
                  + firstKeptRow());
        }
        compareSelections(dry, worker);
        compareOutputs(dry, worker);
      } catch (CodegenVerificationException mismatch) {
        throw QueryExecutionException.failed(
            mismatch, generated.ir.region().operatorIds().getFirst(), worker.pipeline().id());
      }
      return true;
    }

    private void requireSameError(ExpressionEvaluationException expected) {
      ExpressionEvaluationException actual = tap.error;
      if (actual == null
          || actual.row() != expected.row()
          || !actual.getMessage().equals(expected.getMessage())
          || !actual.source().equals(expected.source())) {
        throw QueryExecutionException.failed(
            mismatch(
                dry,
                "scalar failed at row "
                    + expected.row()
                    + " with \""
                    + expected.getMessage()
                    + "\", generated "
                    + (actual == null
                        ? "did not fail"
                        : "failed at row "
                            + actual.row()
                            + " with \""
                            + actual.getMessage()
                            + "\"")),
            generated.ir.region().operatorIds().getFirst(),
            worker.pipeline().id());
      }
    }

    /** The first row the scalar filters kept in the region's first row domain, or 0 if flat. */
    private int firstKeptRow() {
      if (generated.ir.domains().isEmpty()) {
        return 0;
      }
      cursor.reset(worker.chunk(generated.ir.domains().getFirst()).state().selection());
      return cursor.next();
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      RuntimeException failure = null;
      for (int i = scalar.size() - 1; i >= 0; i--) {
        try {
          scalar.get(i).close();
        } catch (RuntimeException e) {
          failure = failure == null ? e : failure;
        }
      }
      try {
        dry.close();
      } catch (RuntimeException e) {
        failure = failure == null ? e : failure;
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  static void compareSelections(GeneratedRegionState generated, WorkerContext worker) {
    StageIR ir = generated.ir();
    StageFrame frame = generated.frame();
    SelectionCursor cursor = new SelectionCursor();
    for (StageIR.Action action : ir.actions()) {
      if (!(action instanceof StageIR.RefineSelection refine) || refine.domain() == StageIR.FLAT) {
        continue;
      }
      int d = ir.domainIndex(refine.domain());
      SelectionVector selection = worker.chunk(refine.domain()).state().selection();
      SelectionForm expectedForm =
          generated.inputForm(d) == SelectionForm.BITMASK
              ? SelectionForm.BITMASK
              : SelectionForm.INDEXED;
      if (selection.form() != expectedForm) {
        throw mismatch(
            generated,
            "chunk "
                + refine.domain()
                + " selection is "
                + selection.form()
                + ", expected "
                + expectedForm);
      }
      long[] mask = frame.mask[d];
      int words = (frame.end[d] + 63) >>> 6;
      cursor.reset(selection);
      int w = 0;
      long word = words > 0 ? mask[0] : 0L;
      for (int position = cursor.next(); position >= 0; position = cursor.next()) {
        while (word == 0 && w + 1 < words) {
          word = mask[++w];
        }
        int expected = word == 0 ? -1 : (w << 6) + Long.numberOfTrailingZeros(word);
        if (expected != position) {
          throw mismatch(
              generated,
              "chunk "
                  + refine.domain()
                  + " selects row "
                  + position
                  + ", the generated stage row "
                  + expected);
        }
        word &= word - 1;
      }
      while (word == 0 && w + 1 < words) {
        word = mask[++w];
      }
      if (word != 0) {
        throw mismatch(
            generated,
            "the generated stage also selects row "
                + ((w << 6) + Long.numberOfTrailingZeros(word))
                + " of chunk "
                + refine.domain());
      }
    }
  }

  static void compareOutputs(GeneratedRegionState generated, WorkerContext worker) {
    SelectionCursor cursor = new SelectionCursor();
    for (StageIR.WriteColumn write : generated.ir().writes()) {
      DataChunk chunk = worker.chunk(write.target().chunkPosition());
      ValueVector expected =
          write.flat() ? chunk.vector(0) : chunk.vector(write.target().vectorPosition());
      ValueVector actual = generated.output(write.output());
      if (write.flat()) {
        compareRow(generated, write, expected, actual, 0);
        continue;
      }
      cursor.reset(chunk.state().selection());
      for (int row = cursor.next(); row >= 0; row = cursor.next()) {
        compareRow(generated, write, expected, actual, row);
      }
    }
  }

  private static void compareRow(
      GeneratedRegionState generated,
      StageIR.WriteColumn write,
      ValueVector expected,
      ValueVector actual,
      int row) {
    boolean expectedNull = expected.isNull(row);
    boolean actualNull = actual.isNull(row);
    PhysicalTypeId type = generated.ir().nodes().get(write.node()).physicalType();
    boolean equal =
        expectedNull == actualNull
            && (expectedNull
                || write.strings() && expected.utf8Bytes(row).mismatch(actual.utf8Bytes(row)) < 0
                || !write.strings()
                    && switch (type) {
                      case BOOL -> expected.getBoolean(row) == actual.getBoolean(row);
                      case INT32, UINT32 -> expected.getInt(row) == actual.getInt(row);
                      case INT64, UINT64 -> expected.getLong(row) == actual.getLong(row);
                      case INT16, UINT16 -> expected.getShort(row) == actual.getShort(row);
                      case INT8, UINT8 -> expected.getByte(row) == actual.getByte(row);
                      // Floating outputs compare bit patterns: NaN payloads and -0.0 must agree.
                      case DOUBLE ->
                          Double.doubleToRawLongBits(expected.getDouble(row))
                              == Double.doubleToRawLongBits(actual.getDouble(row));
                      case FLOAT ->
                          Float.floatToRawIntBits(expected.getFloat(row))
                              == Float.floatToRawIntBits(actual.getFloat(row));
                      // Both raw words of a two-word output: an interval's spelling must agree too.
                      case INT128, UINT128, INTERVAL ->
                          expected.int128Low(row) == actual.int128Low(row)
                              && expected.int128High(row) == actual.int128High(row);
                      case ANY,
                          INTERNAL_ID,
                          ALP_EXCEPTION_FLOAT,
                          ALP_EXCEPTION_DOUBLE,
                          STRING,
                          JSON,
                          LIST,
                          ARRAY,
                          STRUCT,
                          POINTER ->
                          throw new IllegalStateException(
                              "no verification of " + type + " outputs");
                    });
    if (!equal) {
      throw mismatch(
          generated,
          "projection #"
              + write.operatorId()
              + " output "
              + write.target()
              + " differs at row "
              + row);
    }
  }

  static CodegenVerificationException mismatch(GeneratedRegionState generated, String detail) {
    return new CodegenVerificationException(
        "region " + generated.ir().region().operatorIds() + ": " + detail);
  }
}
