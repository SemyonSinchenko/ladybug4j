package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * Native {@code CaseExpressionEvaluator} ({@code
 * src/include/expression_evaluator/case_evaluator.h}) with Ladybug4j's selective branches: each
 * WHEN runs only over the selected rows no earlier WHEN matched, each THEN only over the rows its
 * WHEN matched, and the ELSE over the rest. Native evaluates every THEN and the ELSE over the whole
 * batch, so its errors depend on the batch's other rows; this is a recorded divergence. A null WHEN
 * result is no match.
 *
 * <p>The branches run by narrowing the row domain's selection: the evaluator installs its own
 * reusable {@code INDEXED} selections on the chunk that owns the domain and restores the original
 * selection on every path, failures included, so the narrowing is never visible outside {@link
 * #evaluate()}. Each selected row records the branch that produced it; the result is then written
 * once in ascending row order through a {@link ValueWriter}, one source slot per branch, so every
 * result layout, strings and nested values included, is copied without conversion.
 *
 * <p>The result state follows the function evaluator's rule: the shared state of the unflat
 * branches, or an owned one-row flat chunk when every branch is flat. A flat WHEN selects all
 * remaining rows or none.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}). The branch table, selections and writer are
 * sized once to the domain capacity and accounted under the governor; a steady-state batch
 * allocates only view shells.
 */
public final class CaseExpressionEvaluator implements ExpressionEvaluator {

  private final ExpressionDescription.Case description;
  private final ExpressionEvaluator[] whens;

  /** The results in alternative order, then the ELSE: a branch's index is its writer slot. */
  private final ExpressionEvaluator[] branches;

  private final VectorView[] views;
  private final int[] rows;
  private final DataChunk domain;
  private final DataChunk flatChunk;
  private final ValueVector result;
  private final ValueWriter writer;
  private final MemoryGovernor governor;
  private final long accountedBytes;
  private final int[] choice;
  private final SelectionCursor cursor = new SelectionCursor();
  private SelectionVector remaining;
  private SelectionVector spare;
  private final SelectionVector matched;
  private boolean closed;

  private CaseExpressionEvaluator(
      ExpressionDescription.Case description,
      ExpressionEvaluator[] whens,
      ExpressionEvaluator[] branches,
      DataChunk domain,
      DataChunk flatChunk,
      ValueVector result,
      ValueWriter writer,
      MemoryGovernor governor,
      long accountedBytes,
      int[] choice,
      SelectionVector[] selections) {
    this.description = description;
    this.whens = whens;
    this.branches = branches;
    this.views = new VectorView[branches.length];
    this.rows = new int[branches.length];
    this.domain = domain;
    this.flatChunk = flatChunk;
    this.result = result;
    this.writer = writer;
    this.governor = governor;
    this.accountedBytes = accountedBytes;
    this.choice = choice;
    this.remaining = selections == null ? null : selections[0];
    this.spare = selections == null ? null : selections[1];
    this.matched = selections == null ? null : selections[2];
  }

  /**
   * Creates the evaluator over already created branch evaluators, which it then owns: on failure
   * the caller still owns and closes them. {@code inputChunks} must include the chunk owning the
   * unflat branches' row domain.
   *
   * @throws IllegalStateException for unflat branches of two factorization domains, a planner
   *     invariant violation
   */
  static CaseExpressionEvaluator create(
      ExpressionDescription.Case description,
      List<ExpressionEvaluator> whens,
      List<ExpressionEvaluator> thens,
      ExpressionEvaluator elseEvaluator,
      List<DataChunk> inputChunks,
      MemoryGovernor governor,
      MemoryScope scope) {
    ExpressionEvaluator[] conditions = whens.toArray(new ExpressionEvaluator[0]);
    ExpressionEvaluator[] branches = new ExpressionEvaluator[thens.size() + 1];
    for (int i = 0; i < thens.size(); i++) {
      branches[i] = thens.get(i);
    }
    branches[thens.size()] = elseEvaluator;
    DataChunkState shared = null;
    for (ExpressionEvaluator child : concat(conditions, branches)) {
      if (child.isResultFlat()) {
        continue;
      }
      DataChunkState state = child.resultVector().state();
      if (shared == null) {
        shared = state;
      } else if (shared != state) {
        throw new IllegalStateException(
            "planner invariant violated: "
                + description.source().renderedText()
                + " reads unflat vectors of two factorization domains");
      }
    }
    // An internal-ID layout is non-nullable by default; a CASE branch may be null.
    VectorLayout layout =
        description.type() == LogicalTypeId.INTERNAL_ID
            ? VectorLayout.internalId(true)
            : NestedVectors.layoutOf(description.logicalType());
    if (!layout.isSupported()) {
      throw new IllegalArgumentException("no CASE result layout for " + description.logicalType());
    }
    if (shared == null) {
      return flat(description, conditions, branches, layout, governor, scope);
    }
    DataChunk domain = null;
    for (DataChunk chunk : inputChunks) {
      if (chunk.state() == shared) {
        domain = chunk;
        break;
      }
    }
    if (domain == null) {
      throw new IllegalStateException(
          "planner invariant violated: no input chunk owns the row domain of "
              + description.source().renderedText());
    }
    int capacity = shared.capacity();
    long bytes = (long) capacity * Integer.BYTES;
    governor.reserve(bytes);
    governor.commitReservation(bytes);
    ValueWriter writer = null;
    ValueVector result = null;
    SelectionVector[] selections = new SelectionVector[3];
    try {
      writer = new ValueWriter(layout, capacity, branches.length, governor);
      result = ValueVector.allocate(layout, capacity, shared, governor, scope);
      for (int i = 0; i < selections.length; i++) {
        selections[i] = SelectionVector.reusable(0, capacity, governor, scope);
      }
      return new CaseExpressionEvaluator(
          description,
          conditions,
          branches,
          domain,
          null,
          result,
          writer,
          governor,
          bytes,
          new int[capacity],
          selections);
    } catch (RuntimeException | Error failure) {
      for (SelectionVector selection : selections) {
        if (selection != null) {
          selection.close();
        }
      }
      if (result != null) {
        result.close();
      }
      if (writer != null) {
        writer.close();
      }
      governor.releaseAllocation(bytes);
      throw failure;
    }
  }

  private static CaseExpressionEvaluator flat(
      ExpressionDescription.Case description,
      ExpressionEvaluator[] conditions,
      ExpressionEvaluator[] branches,
      VectorLayout layout,
      MemoryGovernor governor,
      MemoryScope scope) {
    DataChunk chunk = DataChunk.create(1, governor, scope);
    ValueWriter writer = null;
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
      writer = new ValueWriter(layout, 1, branches.length, governor);
      return new CaseExpressionEvaluator(
          description, conditions, branches, null, chunk, result, writer, governor, 0, null, null);
    } catch (RuntimeException | Error failure) {
      if (writer != null) {
        writer.close();
      }
      chunk.close();
      throw failure;
    }
  }

  private static ExpressionEvaluator[] concat(
      ExpressionEvaluator[] first, ExpressionEvaluator[] second) {
    ExpressionEvaluator[] all = new ExpressionEvaluator[first.length + second.length];
    System.arraycopy(first, 0, all, 0, first.length);
    System.arraycopy(second, 0, all, first.length, second.length);
    return all;
  }

  @Override
  public ValueVector resultVector() {
    return result;
  }

  @Override
  public boolean isResultFlat() {
    return flatChunk != null;
  }

  @Override
  public DataChunk ownedResultChunk() {
    return flatChunk;
  }

  @Override
  public void evaluate() {
    // Nothing of a previous batch stays published while this batch's branches may still fail.
    result.setBaseAndCount(0, 0);
    if (flatChunk != null) {
      evaluateFlat();
      return;
    }
    SelectionVector original = domain.state().selection();
    try {
      evaluateBranches(original);
    } finally {
      domain.setSelection(original);
    }
    result.resetForReuse();
    result.setBaseAndCount(0, original.lastPosition() + 1);
    writer.bind(result);
    cursor.reset(original);
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      int branch = choice[position];
      writer.copy(branch, views[branch], rows[branch] < 0 ? position : rows[branch], position);
    }
    writer.finish();
  }

  /** Every input is flat: the first true WHEN picks the branch, and only that branch runs. */
  private void evaluateFlat() {
    int branch = whens.length;
    for (int i = 0; i < whens.length; i++) {
      whens[i].evaluate();
      if (isTrue(whens[i].resultVector().view(), flatRow(whens[i]))) {
        branch = i;
        break;
      }
    }
    ExpressionEvaluator source = branches[branch];
    source.evaluate();
    result.resetForReuse();
    result.setBaseAndCount(0, 1);
    writer.bind(result);
    writer.copy(branch, source.resultVector().view(), flatRow(source), 0);
    writer.finish();
  }

  /**
   * Runs each WHEN over the remaining rows and each THEN over its matches, then the ELSE over the
   * rest, recording every row's branch in {@link #choice}. The caller restores the selection.
   */
  private void evaluateBranches(SelectionVector original) {
    int rowDomain = original.domainCount();
    MemorySegment initial = remaining.beginOwnedIndexed((int) original.selectedCount());
    int remainingCount = 0;
    cursor.reset(original);
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      initial.set(NativeLayouts.LE_INT, (long) remainingCount++ << 2, position);
    }
    remaining.publishOwnedIndexed(remainingCount, rowDomain);
    for (int i = 0; i < whens.length && remainingCount > 0; i++) {
      domain.setSelection(remaining);
      ExpressionEvaluator when = whens[i];
      when.evaluate();
      VectorView truth = when.resultVector().view();
      boolean flatWhen = when.isResultFlat();
      boolean allMatch = flatWhen && isTrue(truth, flatRow(when));
      MemorySegment candidates = remaining.positionsSegment();
      MemorySegment hits = matched.beginOwnedIndexed(remainingCount);
      MemorySegment misses = spare.beginOwnedIndexed(remainingCount);
      int hitCount = 0;
      int missCount = 0;
      for (int j = 0; j < remainingCount; j++) {
        int position = candidates.get(NativeLayouts.LE_INT, (long) j << 2);
        if (flatWhen ? allMatch : isTrue(truth, position)) {
          hits.set(NativeLayouts.LE_INT, (long) hitCount++ << 2, position);
          choice[position] = i;
        } else {
          misses.set(NativeLayouts.LE_INT, (long) missCount++ << 2, position);
        }
      }
      matched.publishOwnedIndexed(hitCount, rowDomain);
      spare.publishOwnedIndexed(missCount, rowDomain);
      if (hitCount > 0) {
        domain.setSelection(matched);
        runBranch(i);
      }
      SelectionVector swap = remaining;
      remaining = spare;
      spare = swap;
      remainingCount = missCount;
    }
    if (remainingCount > 0) {
      domain.setSelection(remaining);
      int elseBranch = whens.length;
      runBranch(elseBranch);
      MemorySegment positions = remaining.positionsSegment();
      for (int j = 0; j < remainingCount; j++) {
        choice[positions.get(NativeLayouts.LE_INT, (long) j << 2)] = elseBranch;
      }
    }
  }

  private void runBranch(int branch) {
    ExpressionEvaluator source = branches[branch];
    source.evaluate();
    views[branch] = source.resultVector().view();
    rows[branch] = source.isResultFlat() ? flatRow(source) : -1;
  }

  /** The selected position of a flat evaluator's one value. */
  private static int flatRow(ExpressionEvaluator evaluator) {
    return evaluator.resultVector().state().selection().lastPosition();
  }

  private static boolean isTrue(VectorView view, int row) {
    return view.isValid(row) && view.getBoolean(row);
  }

  @Override
  public boolean select(DataChunk chunk) {
    evaluate();
    return Selections.select(result, flatChunk != null, chunk, description.source());
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (int i = branches.length - 1; i >= 0; i--) {
      branches[i].close();
    }
    for (int i = whens.length - 1; i >= 0; i--) {
      whens[i].close();
    }
    writer.close();
    if (flatChunk != null) {
      flatChunk.close();
      return;
    }
    remaining.close();
    spare.close();
    matched.close();
    result.close();
    governor.releaseAllocation(accountedBytes);
  }
}
