package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSet;
import io.github.semyonsinchenko.ladybug4j.processor.SavedSelection;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * The worker-local state of one generated region: it pulls a batch from the region's input,
 * refreshes the {@link StageFrame} from validated batch views, calls the compiled stage, and
 * publishes, exactly as the region's filter and projection operators would.
 *
 * <ul>
 *   <li>Publication happens once, after the stage succeeded: each refined domain's selection
 *       through its {@link SelectionWriter} in the scalar form (a bitmask stays a bitmask, any
 *       other input becomes {@code INDEXED}), and each projected vector's window. A failed batch
 *       publishes nothing: selections are unchanged and projected windows are empty.
 *   <li>Every refined domain's input selection is saved after the pull and restored before the next
 *       pull, as the scalar filter's native {@code SelVectorOverWriter} does: an operator above a
 *       flatten re-emits one batch under several flat tuples.
 *   <li>Projected vectors are allocated once and installed like the projection installs its
 *       evaluators' results: unflat ones in their chunk slot, flat ones in an owned one-row chunk
 *       appended at the mapped position.
 *   <li>The covered operators' {@code SCALAR_ROWS}, {@code SELECTED_ROWS}, {@code OUTPUT_ROWS}, and
 *       {@code BATCHES}, and the multiplicity folding of projections, are reproduced step by step;
 *       the region's generated rows are the selected input rows its loops evaluated; the region's
 *       generated-row and batch counters go under its first operator.
 * </ul>
 *
 * <p>Scratch columns and native copies of the UTF-8 constants are one governed native allocation,
 * sliced once. Per batch the state opens one view per input and output (the documented shell
 * allowance) and allocates nothing else.
 *
 * <p>Lifetime: one worker of one task ({@code WORKER_LOCAL}); {@link #close()} is idempotent and
 * releases every output vector, owned chunk, and scratch buffer exactly once. The compiled stage
 * borrows the frame for each call and retains nothing.
 */
final class GeneratedRegionState implements OperatorLocalState {

  private final GeneratedRegionStage plan;
  private final CompiledStage stage;
  private final StageIR ir;
  private final WorkerContext worker;
  private final boolean timed;
  private final OperatorLocalState input;
  private final OperatorProfile profile;
  private final ResultSet resultSet;
  private final boolean install;
  private final boolean adopt;
  private final StageFrame frame;
  private final int firstOperator;
  private final int[] operatorIds;
  private final int pipeline;

  private final ValueVector[] inputs;
  private final DataChunk[] inputChunks;
  private final boolean[] flatInput;
  private final int[] inputDomain;
  private final DataChunk[] domainChunks;
  private final boolean[] refined;
  private final SavedSelection[] savedSelections;
  private final SelectionForm[] inputForm;
  private final long[] inputSelected;
  private final ValueVector[] outputs;
  // Per output, whether the aggregate update computes it instead (Partition.fusedOutput, unboxed).
  private final boolean[] fusedOutput;
  private final boolean[] adoptedOutput;
  private final VectorView[] outputViews;
  private final int[] outputDomain;
  private final DataChunk[] ownedChunks;

  /**
   * Per output: whether it is a {@code STRING} result chosen from constant slots, whose codes the
   * stage writes into {@code codeValues} and {@code codeValidity} and whose strings the state's
   * writer copies after the stage.
   */
  private final boolean[] stringOutput;

  private final MemorySegment[] codeValues;
  private final MemorySegment[] codeValidity;
  private final ValueWriter[] stringWriters;

  /** Per slot, the offset of its UTF-8 constant in the scratch segment, or -1 without one. */
  private final long[] utf8Offsets;

  private final MemoryOwner scratchOwner;
  private final BufferLease scratchLease;

  private int failedOperator = -1;

  private final Step[] steps;
  private final boolean projects;
  private DataChunk[] chunks;
  private long[] counts;
  private long savedMultiplicity = 1;
  private boolean published;
  private boolean closed;

  /** The generated stage this state evaluates. */
  GeneratedRegionStage plan() {
    return plan;
  }

  /** One step's accounting facts, unboxed once. */
  private record Step(
      boolean filter,
      int operatorId,
      int rowDomain,
      int[] outputScope,
      int[] discardedGroups,
      int[] computedChunks,
      boolean[] computedFlat) {}

  /**
   * Creates the state over {@code input}. With {@code install} false (verification), outputs are
   * neither installed nor appended, nothing is published, and nothing is counted; the caller drives
   * {@link #evaluateBatch()} over batches it pulled itself, and {@code input} is unused.
   */
  GeneratedRegionState(
      GeneratedRegionStage plan, WorkerContext worker, OperatorLocalState input, boolean install) {
    this(plan, worker, input, install, false);
  }

  /**
   * Creates the state over {@code input}. With {@code adopt} true the state writes into the vectors
   * and operator-owned chunks the region's scalar operators already installed, allocates no output
   * vectors, and closes only its own scratch; a layout or capacity mismatch fails with {@link
   * LayoutMismatch} before any work.
   */
  GeneratedRegionState(
      GeneratedRegionStage plan,
      WorkerContext worker,
      OperatorLocalState input,
      boolean install,
      boolean adopt) {
    this.plan = plan;
    this.ir = plan.ir;
    List<Object> slotValues = plan.slotValues(worker.parameters());
    this.stage = plan.stageFor(slotValues);
    this.worker = worker;
    this.timed = worker.execution().timesOperators();
    this.input = input;
    this.profile = worker.profile();
    this.resultSet = worker.resultSet();
    this.install = install;
    this.adopt = adopt;
    this.operatorIds = ir.region().operatorIds().stream().mapToInt(Integer::intValue).toArray();
    this.firstOperator = operatorIds[0];
    this.pipeline = worker.pipeline().id();
    int columns = ir.columns().size();
    inputs = new ValueVector[columns];
    inputChunks = new DataChunk[columns];
    flatInput = new boolean[columns];
    inputDomain = new int[columns];
    for (int i = 0; i < columns; i++) {
      StageIR.Column column = ir.columns().get(i);
      DataPos position = column.position();
      DataChunk chunk = worker.chunk(position.chunkPosition());
      ValueVector vector =
          position.vectorPosition() < chunk.vectorSlots()
              ? chunk.vector(position.vectorPosition())
              : null;
      if (vector == null) {
        throw new IllegalArgumentException("generated region reads the empty slot " + position);
      }
      inputs[i] = vector;
      inputChunks[i] = chunk;
      flatInput[i] = column.encoding() == StageIR.Encoding.FLAT;
      inputDomain[i] = flatInput[i] ? -1 : ir.domainIndex(column.domain());
    }
    int domains = ir.domains().size();
    domainChunks = new DataChunk[domains];
    int capacity = 64;
    for (int d = 0; d < domains; d++) {
      domainChunks[d] = worker.chunk(ir.domains().get(d));
      capacity = Math.max(capacity, domainChunks[d].capacity());
    }
    refined = new boolean[domains];
    for (StageIR.Action action : ir.actions()) {
      if (action instanceof StageIR.RefineSelection refine && refine.domain() != StageIR.FLAT) {
        refined[ir.domainIndex(refine.domain())] = true;
      }
    }
    // One saved selection per domain publish() refines, from the same data publish() iterates
    // over: an operator above a flatten re-emits this batch, so the input selection is restored
    // before the next pull as the scalar filter does.
    savedSelections = new SavedSelection[domains];
    for (int d = 0; d < domains; d++) {
      if (refined[d]) {
        savedSelections[d] = new SavedSelection(domainChunks[d].capacity());
      }
    }
    inputForm = new SelectionForm[domains];
    inputSelected = new long[domains];
    List<StageIR.WriteColumn> writes = ir.writes();
    outputs = new ValueVector[writes.size()];
    fusedOutput = new boolean[writes.size()];
    for (int o = 0; o < fusedOutput.length; o++) {
      fusedOutput[o] = plan.partition.fusedOutput(o);
    }
    adoptedOutput = new boolean[writes.size()];
    outputViews = new VectorView[writes.size()];
    outputDomain = new int[writes.size()];
    ownedChunks = new DataChunk[writes.size()];
    stringOutput = new boolean[writes.size()];
    for (int o = 0; o < stringOutput.length; o++) {
      stringOutput[o] = writes.get(o).strings();
    }
    codeValues = new MemorySegment[writes.size()];
    codeValidity = new MemorySegment[writes.size()];
    stringWriters = new ValueWriter[writes.size()];
    utf8Offsets = new long[slotValues.size()];
    java.util.Arrays.fill(utf8Offsets, -1L);
    frame =
        new StageFrame(
            columns,
            domains,
            (capacity + 63) >>> 6,
            plan.partition.scratch().size(),
            writes.size(),
            plan.partition.batch().size(),
            ir.region().steps().size(),
            plan.fallibleNodes.length,
            ir.slots().size());
    MemoryOwner owner = null;
    BufferLease lease = null;
    try {
      long scratchBytes = 0;
      for (int node : plan.partition.scratch()) {
        scratchBytes = MemorySizes.checkedAdd(scratchBytes, scratchBytes(ir.nodes().get(node)));
      }
      for (int o = 0; o < writes.size(); o++) {
        if (stringOutput[o]) {
          scratchBytes = MemorySizes.checkedAdd(scratchBytes, codeBytes(writes.get(o)));
        }
      }
      long columnBytes = scratchBytes;
      boolean anyText = false;
      for (Object value : slotValues) {
        if (value instanceof Utf8Constant text) {
          scratchBytes = MemorySizes.checkedAdd(scratchBytes, text.length());
          anyText = true;
        }
      }
      if (scratchBytes > 0 || anyText) {
        ScratchBuffers.Allocation scratch =
            ScratchBuffers.allocate(Math.max(1, scratchBytes), worker.governor(), worker.scope());
        owner = scratch.owner();
        lease = scratch.lease();
        long offset = 0;
        for (int s = 0; s < plan.partition.scratch().size(); s++) {
          StageIR.Node node = ir.nodes().get(plan.partition.scratch().get(s));
          int rows = worker.chunk(node.domain()).capacity();
          long words = (long) ((rows + 63) >>> 6) << 3;
          long values = valueBytes(node.physicalType(), rows, words);
          frame.scratchValues[s] = lease.segment().asSlice(offset, values);
          offset += values;
          frame.scratchValidity[s] = lease.segment().asSlice(offset, words);
          offset += words;
        }
        for (int o = 0; o < writes.size(); o++) {
          if (stringOutput[o]) {
            int rows = codeRows(writes.get(o));
            long words = (long) ((rows + 63) >>> 6) << 3;
            codeValues[o] = lease.segment().asSlice(offset, (long) rows * Integer.BYTES);
            offset += (long) rows * Integer.BYTES;
            codeValidity[o] = lease.segment().asSlice(offset, words);
            offset += words;
          }
        }
        offset = columnBytes;
        for (int slot = 0; slot < slotValues.size(); slot++) {
          if (slotValues.get(slot) instanceof Utf8Constant text) {
            MemorySegment copy = lease.segment().asSlice(offset, text.length());
            copy.copyFrom(text.bytes());
            frame.utf8[slot] = copy;
            utf8Offsets[slot] = offset;
            offset += text.length();
          }
        }
      }
      for (StageIR.WriteColumn write : writes) {
        allocateOutput(write);
        if (write.strings()) {
          stringWriters[write.output()] =
              new ValueWriter(VectorLayout.utf8(true), codeRows(write), worker.governor());
        }
      }
    } catch (RuntimeException | Error failure) {
      closeOutputs(null);
      if (lease != null) {
        lease.close();
      }
      if (owner != null) {
        owner.close();
      }
      throw failure;
    }
    scratchOwner = owner;
    scratchLease = lease;
    List<ExpressionStageRegion.Step> regionSteps = ir.region().steps();
    steps = new Step[regionSteps.size()];
    boolean anyProjection = false;
    for (int k = 0; k < steps.length; k++) {
      steps[k] = step(regionSteps.get(k));
      anyProjection |= !steps[k].filter();
    }
    projects = anyProjection;
    chunks = worker.chunks().toArray(DataChunk[]::new);
    counts = new long[chunks.length];
  }

  /**
   * The value bytes of a scratch column: the fixed width's bytes per row, and whole bitmap words
   * for a Boolean.
   */
  private static long valueBytes(PhysicalTypeId type, int rows, long words) {
    return GeneratedRegionStage.isFixedWidthValue(type) ? (long) rows * type.width() : words;
  }

  /** The rows of a string output's codes: its domain's capacity, or one for a flat output. */
  private int codeRows(StageIR.WriteColumn write) {
    return write.flat() ? 1 : worker.chunk(write.target().chunkPosition()).capacity();
  }

  /** The {@code INT32} code and validity bytes of a string output, validity in whole words. */
  private long codeBytes(StageIR.WriteColumn write) {
    int rows = codeRows(write);
    return (long) rows * Integer.BYTES + ((long) ((rows + 63) >>> 6) << 3);
  }

  /**
   * The value and validity bytes of one scratch column over its domain's capacity: bitmaps in whole
   * 64-row words, so the stage stores whole words.
   */
  private long scratchBytes(StageIR.Node node) {
    int rows = worker.chunk(node.domain()).capacity();
    long words = (long) ((rows + 63) >>> 6) << 3;
    long values = valueBytes(node.physicalType(), rows, words);
    return values + words;
  }

  private static Step step(ExpressionStageRegion.Step step) {
    return switch (step) {
      case ExpressionStageRegion.FilterStep filter ->
          new Step(
              true,
              filter.operatorId(),
              filter.rowDomain(),
              ints(filter.outputScope()),
              new int[0],
              new int[0],
              new boolean[0]);
      case ExpressionStageRegion.ProjectionStep projection -> {
        int[] computedChunks = new int[projection.computed().size()];
        boolean[] computedFlat = new boolean[computedChunks.length];
        for (int i = 0; i < computedChunks.length; i++) {
          computedChunks[i] = projection.computed().get(i).target().chunkPosition();
          computedFlat[i] = projection.computed().get(i).flat();
        }
        yield new Step(
            false,
            projection.operatorId(),
            -1,
            ints(projection.outputScope()),
            ints(projection.discardedGroups()),
            computedChunks,
            computedFlat);
      }
    };
  }

  private static int[] ints(List<Integer> values) {
    return values.stream().mapToInt(Integer::intValue).toArray();
  }

  private void allocateOutput(StageIR.WriteColumn write) {
    StageIR.Node node = ir.nodes().get(write.node());
    var layout =
        write.strings()
            ? VectorLayout.utf8(true)
            : GeneratedRegionStage.outputLayout(node.physicalType());
    int o = write.output();
    DataPos target = write.target();
    if (adopt) {
      DataChunk chunk = worker.chunk(target.chunkPosition());
      ValueVector vector = write.flat() ? chunk.vector(0) : chunk.vector(target.vectorPosition());
      if (vector == null) {
        throw new LayoutMismatch(
            "operator #" + write.operatorId() + " installed no vector at " + target);
      }
      if (!vector.layout().equals(layout)) {
        throw new LayoutMismatch(
            "operator #"
                + write.operatorId()
                + " installed "
                + vector.layout()
                + " at "
                + target
                + ", the generated output is "
                + layout);
      }
      if (vector.capacity() < chunk.capacity()) {
        throw new LayoutMismatch(
            "operator #"
                + write.operatorId()
                + " installed capacity "
                + vector.capacity()
                + " at "
                + target
                + ", less than the chunk's "
                + chunk.capacity());
      }
      outputs[o] = vector;
      outputDomain[o] = write.flat() ? -1 : ir.domainIndex(node.domain());
      adoptedOutput[o] = true;
      return;
    }
    if (!write.flat()) {
      DataChunk chunk = worker.chunk(target.chunkPosition());
      ValueVector vector =
          ValueVector.allocate(
              layout, chunk.capacity(), chunk.state(), worker.governor(), worker.scope());
      outputs[o] = vector;
      outputDomain[o] = ir.domainIndex(node.domain());
      if (install) {
        chunk.setVector(target.vectorPosition(), vector);
      }
      return;
    }
    DataChunk chunk = DataChunk.create(1, worker.governor(), worker.scope());
    ownedChunks[o] = chunk;
    chunk.setFlatSingleValue(0);
    chunk.setCount(1);
    ValueVector vector =
        ValueVector.allocate(layout, 1, chunk.state(), worker.governor(), worker.scope());
    outputs[o] = vector;
    outputDomain[o] = -1;
    chunk.setVector(0, vector);
    if (install) {
      int position = worker.appendChunk(chunk);
      if (position != target.chunkPosition()) {
        throw new IllegalStateException(
            "operator-owned chunk landed at " + position + ", mapped at " + target);
      }
    }
  }

  @Override
  public boolean getNextTuple() {
    worker.checkCancelled(firstOperator);
    long start = timed ? System.nanoTime() : 0;
    boolean produced;
    try {
      produced = next();
    } catch (QueryExecutionException failure) {
      throw failure;
    } catch (RuntimeException failure) {
      throw QueryExecutionException.failed(failure, firstOperator, pipeline);
    } finally {
      if (timed) {
        long elapsed = System.nanoTime() - start;
        for (int operator : operatorIds) {
          profile.add(QueryProfile.Metric.TIME_NANOS, operator, elapsed);
        }
      }
    }
    return produced;
  }

  private boolean next() {
    while (true) {
      if (projects) {
        resultSet.setMultiplicity(savedMultiplicity);
      }
      if (published) {
        restoreRefinedSelections();
        published = false;
      }
      if (!input.getNextTuple()) {
        return false;
      }
      if (projects) {
        savedMultiplicity = resultSet.multiplicity();
      }
      saveRefinedSelections();
      boolean passed;
      try {
        passed = evaluateBatch();
      } catch (ExpressionEvaluationException failure) {
        throw QueryExecutionException.failed(failure, failingOperator(), pipeline);
      }
      account(passed);
      if (passed) {
        publish();
        return true;
      }
    }
  }

  /** Saves every refined domain's input selection before the batch could be published. */
  private void saveRefinedSelections() {
    for (int d = 0; d < savedSelections.length; d++) {
      if (savedSelections[d] != null) {
        savedSelections[d].save(domainChunks[d]);
      }
    }
  }

  /** Restores the refined domains to the selections their input published. */
  private void restoreRefinedSelections() {
    for (int d = 0; d < savedSelections.length; d++) {
      if (savedSelections[d] != null) {
        savedSelections[d].restore(domainChunks[d]);
      }
    }
  }

  /**
   * Evaluates the current batch into the frame and this state's outputs, publishing nothing.
   * Returns whether every filter left a row. On failure every projected window is empty.
   */
  boolean evaluateBatch() {
    refresh();
    frame.resetResults();
    failedOperator = -1;
    boolean passed;
    try {
      passed = stage.run(frame);
    } catch (RuntimeException | Error failure) {
      emptyOutputs();
      throw failure;
    }
    if (frame.failedNode >= 0) {
      int failed = frame.failedNode;
      StageIR.Node node = ir.nodes().get(plan.fallibleNodes[failed]);
      int row = frame.errorRow[failed];
      FunctionValueException failure = frame.errorFailure[failed];
      failedOperator = steps[node.step()].operatorId();
      frame.resetErrors();
      emptyOutputs();
      throw new ExpressionEvaluationException(node.source(), row, failure);
    }
    return passed;
  }

  /**
   * Raises the failure a fused aggregate update recorded in the frame for the current batch, as
   * {@link #evaluateBatch} raises a region failure: the lowest failing node at its lowest row,
   * under the operator of its step. Returns normally when nothing failed.
   */
  void raiseFusedFailure() {
    if (frame.failedNode < 0) {
      return;
    }
    int failed = frame.failedNode;
    StageIR.Node node = ir.nodes().get(plan.fallibleNodes[failed]);
    int row = frame.errorRow[failed];
    FunctionValueException failure = frame.errorFailure[failed];
    frame.resetErrors();
    throw QueryExecutionException.failed(
        new ExpressionEvaluationException(node.source(), row, failure),
        steps[node.step()].operatorId(),
        pipeline);
  }

  /** The stage instance, which with fused arguments also updates the sink. */
  CompiledStage stage() {
    return stage;
  }

  private void emptyOutputs() {
    for (ValueVector output : outputs) {
      output.setBaseAndCount(0, 0);
    }
  }

  /** The operator of the step whose fallible node failed. */
  int failingOperator() {
    return failedOperator >= 0 ? failedOperator : firstOperator;
  }

  StageFrame frame() {
    return frame;
  }

  StageIR ir() {
    return ir;
  }

  /**
   * The vector of output {@code output} after {@link #evaluateBatch}; a string output is first
   * written from the codes the stage left, which only {@code publish} does on the installed path.
   */
  ValueVector output(int output) {
    if (stringOutput[output]) {
      writeStrings(output);
    }
    return outputs[output];
  }

  SelectionForm inputForm(int domain) {
    return inputForm[domain];
  }

  private void refresh() {
    for (int d = 0; d < domainChunks.length; d++) {
      SelectionVector selection = domainChunks[d].state().selection();
      inputForm[d] = selection.form();
      inputSelected[d] = selection.selectedCount();
      int end = selection.lastPosition() + 1;
      frame.end[d] = end;
      frame.allSelected[d] = selection.form() == SelectionForm.ALL;
      frame.start[d] = selection.form() == SelectionForm.ALL ? selection.start() : 0;
      buildMask(selection, frame.mask[d], (end + 63) >>> 6);
    }
    for (int i = 0; i < inputs.length; i++) {
      VectorView view = inputs[i].view();
      frame.data[i] = view.data();
      frame.validity[i] = view.validity();
      frame.offsets[i] = view.offsets();
      frame.tableIds[i] = view.tableIds();
      frame.idOffsets[i] = view.idOffsets();
      frame.base[i] = view.base();
      frame.mayHaveNulls[i] = view.mayHaveNulls();
      int lastRow;
      if (flatInput[i]) {
        lastRow = inputChunks[i].state().selection().lastPosition();
        if (lastRow < 0) {
          throw new IllegalStateException("a flat input selects no row");
        }
        frame.flatRow[i] = lastRow;
      } else {
        lastRow = frame.end[inputDomain[i]] - 1;
      }
      if (lastRow >= view.count()) {
        throw new IllegalStateException(
            "row " + lastRow + " is outside the input's " + view.count() + " rows");
      }
    }
    for (int o = 0; o < outputs.length; o++) {
      if (fusedOutput[o]) {
        // The aggregate update computes a fused argument; its vector keeps an empty window.
        continue;
      }
      ValueVector output = outputs[o];
      output.resetForReuse();
      if (stringOutput[o]) {
        frame.outValues[o] = codeValues[o];
        frame.outValidity[o] = codeValidity[o];
        continue;
      }
      int rows = outputDomain[o] < 0 ? 1 : frame.end[outputDomain[o]];
      VectorView view = output.openWriteView(0, rows);
      outputViews[o] = view;
      frame.outValues[o] = view.data();
      frame.outValidity[o] = view.validity();
    }
  }

  /** Writes {@code selection}'s positions as mask words {@code [0, words)}. */
  private static void buildMask(SelectionVector selection, long[] mask, int words) {
    switch (selection.form()) {
      case ALL -> {
        long start = selection.start();
        long end = start + selection.count();
        for (int w = 0; w < words; w++) {
          long from = Math.max(start, (long) w << 6);
          long to = Math.min(end, ((long) w + 1) << 6);
          mask[w] =
              from >= to ? 0L : (to - from == 64 ? -1L : ((1L << (to - from)) - 1)) << (from & 63);
        }
      }
      case BITMASK -> {
        MemorySegment bits = selection.bitmaskWords();
        for (int w = 0; w < words; w++) {
          mask[w] = bits.get(NativeLayouts.LE_LONG, (long) w << 3);
        }
      }
      case INDEXED -> {
        for (int w = 0; w < words; w++) {
          mask[w] = 0L;
        }
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int position = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          mask[position >>> 6] |= 1L << position;
        }
      }
    }
  }

  /** Publishes the refined selections and the projected windows of a successful batch. */
  private void publish() {
    published = true;
    for (int d = 0; d < domainChunks.length; d++) {
      if (!refined[d]) {
        continue;
      }
      DataChunk chunk = domainChunks[d];
      int domain = chunk.state().selection().domainCount();
      int words = (frame.end[d] + 63) >>> 6;
      long[] mask = frame.mask[d];
      SelectionWriter writer = chunk.selectionWriter();
      if (inputForm[d] == SelectionForm.BITMASK) {
        MemorySegment survivors = writer.beginBitmask(domain);
        for (int w = 0; w < words; w++) {
          survivors.set(NativeLayouts.LE_LONG, (long) w << 3, mask[w]);
        }
        writer.publishBitmask();
      } else {
        long selected = 0;
        for (int w = 0; w < words; w++) {
          selected += Long.bitCount(mask[w]);
        }
        MemorySegment survivors = writer.beginIndexed(domain, (int) selected);
        int kept = 0;
        for (int w = 0; w < words; w++) {
          long word = mask[w];
          while (word != 0) {
            survivors.set(
                NativeLayouts.LE_INT,
                (long) kept++ << 2,
                (w << 6) + Long.numberOfTrailingZeros(word));
            word &= word - 1;
          }
        }
        // Ascending mask bits inside the domain, each written once.
        writer.publishTrusted(kept);
      }
    }
    for (int o = 0; o < outputs.length; o++) {
      if (fusedOutput[o]) {
        continue;
      }
      if (stringOutput[o]) {
        writeStrings(o);
        continue;
      }
      outputs[o].setBaseAndCount(0, outputDomain[o] < 0 ? 1 : frame.end[outputDomain[o]]);
      if (frame.outNulls[o]) {
        outputViews[o].declareMayHaveNulls();
      }
    }
  }

  /**
   * Writes a string output from the codes the stage wrote: at each selected row the chosen slot's
   * constant, or null for a null code or a slot without a string (a null parameter). Unselected
   * rows stay empty. The constants are slices of the scratch segment, so one batch copies from one
   * segment, at each constant's offset.
   */
  private void writeStrings(int o) {
    ValueVector output = outputs[o];
    int domain = outputDomain[o];
    int rows = domain < 0 ? 1 : frame.end[domain];
    output.setBaseAndCount(0, rows);
    ValueWriter writer = stringWriters[o];
    writer.bind(output);
    MemorySegment codes = codeValues[o];
    MemorySegment valid = codeValidity[o];
    MemorySegment text = scratchLease.segment();
    long[] mask = domain < 0 ? null : frame.mask[domain];
    for (int position = 0; position < rows; position++) {
      if (mask != null && (mask[position >>> 6] & (1L << position)) == 0) {
        continue;
      }
      long word = valid.get(NativeLayouts.LE_LONG, (long) (position >>> 6) << 3);
      int slot =
          (word & (1L << position)) == 0
              ? -1
              : codes.get(NativeLayouts.LE_INT, (long) position << 2);
      if (slot < 0 || utf8Offsets[slot] < 0) {
        writer.setNull(position);
      } else {
        writer.copyUtf8(text, utf8Offsets[slot], (int) frame.utf8[slot].byteSize(), position);
      }
    }
    writer.finish();
  }

  /** Records the covered operators' row counts and the region's counters for one batch. */
  private void account(boolean passed) {
    if (!install) {
      return;
    }
    for (int c = 0; c < chunks.length; c++) {
      counts[c] = chunks[c].state().selection().selectedCount();
    }
    long multiplicity = resultSet.multiplicity();
    for (int k = 0; k < steps.length; k++) {
      Step step = steps[k];
      int operator = step.operatorId();
      if (step.filter()) {
        int chunk = step.rowDomain() < 0 ? 0 : step.rowDomain();
        profile.add(QueryProfile.Metric.SCALAR_ROWS, operator, counts[chunk]);
        if (k == frame.droppedStep) {
          break;
        }
        if (step.rowDomain() >= 0) {
          counts[chunk] = frame.stepSelected[k];
        }
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operator, counts[chunk]);
      } else {
        for (int i = 0; i < step.computedChunks().length; i++) {
          profile.add(
              QueryProfile.Metric.SCALAR_ROWS,
              operator,
              step.computedFlat()[i] ? 1 : counts[step.computedChunks()[i]]);
        }
        if (step.discardedGroups().length > 0) {
          multiplicity = tupleCount(step.discardedGroups(), multiplicity);
        }
      }
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS, operator, tupleCount(step.outputScope(), multiplicity));
      profile.add(QueryProfile.Metric.BATCHES, operator, 1);
    }
    if (passed && multiplicity != resultSet.multiplicity()) {
      resultSet.setMultiplicity(multiplicity);
    }
    profile.add(QueryProfile.Metric.GENERATED_BATCHES, firstOperator, 1);
    long generatedRows = 0;
    for (int d = 0; d < domainChunks.length; d++) {
      generatedRows = MemorySizes.checkedAdd(generatedRows, inputSelected[d]);
    }
    profile.add(QueryProfile.Metric.GENERATED_ROWS, firstOperator, generatedRows);
    if (frame.flavorRows != 0) {
      profile.add(QueryProfile.Metric.VECTOR_FLAVOR_ROWS, firstOperator, frame.flavorRows);
      frame.flavorRows = 0;
    }
  }

  private long tupleCount(int[] scope, long multiplicity) {
    long product = multiplicity;
    for (int position : scope) {
      product = MemorySizes.checkedMultiply(product, counts[position]);
    }
    return product;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException failure = null;
    failure = closeOutputs(failure);
    try {
      if (scratchLease != null) {
        scratchLease.close();
      }
    } catch (RuntimeException e) {
      failure = failure == null ? e : failure;
    }
    try {
      if (scratchOwner != null) {
        scratchOwner.close();
      }
    } catch (RuntimeException e) {
      failure = failure == null ? e : failure;
    }
    frame.clear();
    if (failure != null) {
      throw failure;
    }
  }

  private RuntimeException closeOutputs(RuntimeException failure) {
    for (int o = outputs.length - 1; o >= 0; o--) {
      if (stringWriters[o] != null) {
        try {
          stringWriters[o].close();
        } catch (RuntimeException e) {
          failure = failure == null ? e : failure;
        }
      }
      if (adoptedOutput[o]) {
        // The scalar operators own the adopted vectors and close them.
        continue;
      }
      try {
        if (ownedChunks[o] != null) {
          ownedChunks[o].close();
        } else if (outputs[o] != null) {
          outputs[o].close();
        }
      } catch (RuntimeException e) {
        failure = failure == null ? e : failure;
      }
    }
    return failure;
  }

  /** An adopt-mode output does not match the generated stage's output layout or capacity. */
  static final class LayoutMismatch extends IllegalStateException {
    LayoutMismatch(String detail) {
      super(detail);
    }
  }
}
