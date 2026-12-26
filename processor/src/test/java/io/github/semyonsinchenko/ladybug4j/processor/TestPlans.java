package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.processor.testing.QuiescentFile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.ScriptedCapacity;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Test-only operators and plan builders for processor-level execution tests: a numbered source with
 * configurable selection forms, groups, and multiplicity; an operator failing at the k-th batch; an
 * operator ignoring cancellation; recording and counting sinks; and expression descriptions over
 * the built-in function registry.
 */
final class TestPlans {

  static final VectorLayout INT64 = VectorLayout.fixedWidth(8, true);
  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private TestPlans() {}

  /** A read-only transaction over a file that no test operator reads. */
  static Transaction noStorage() {
    return QuiescentFile.transaction();
  }

  /** The file every {@link #noStorage()} transaction reads, for tests that change it. */
  static PageFile unreadFile() {
    return QuiescentFile.file();
  }

  /** An execution of scripted test sources, at {@link ScriptedCapacity#fit} of {@code options}. */
  static ExecutionContext context(
      MemoryGovernor governor, MemoryScope scope, ExecutionOptions options) {
    return ExecutionContext.create(noStorage(), governor, scope, ScriptedCapacity.fit(options));
  }

  static SourceRef source(String text) {
    return new SourceRef(0, text.length(), 1, 0, text);
  }

  static ExpressionDescription.Reference ref(LogicalTypeId type, int chunk, int slot) {
    return new ExpressionDescription.Reference(
        type, new DataPos(chunk, slot), source("c" + chunk + "." + slot));
  }

  static ExpressionDescription.Literal literal(LogicalTypeId type, Object value) {
    return new ExpressionDescription.Literal(type, value, source(String.valueOf(value)));
  }

  static ExpressionDescription.Function call(String name, ExpressionDescription... children) {
    List<LogicalTypeId> types = new ArrayList<>();
    for (ExpressionDescription child : children) {
      types.add(child.type());
    }
    FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().matchScalar(types);
    return new ExpressionDescription.Function(
        overload,
        KernelDescriptors.forOverload(overload).orElseThrow(),
        List.of(children),
        overload.returnType(),
        source(name));
  }

  /** One unflat chunk descriptor per entry of {@code vectorsPerChunk}. */
  static ResultSetDescriptor descriptor(int... vectorsPerChunk) {
    List<ResultSetDescriptor.ChunkDescriptor> chunks = new ArrayList<>();
    for (int c = 0; c < vectorsPerChunk.length; c++) {
      List<String> names = new ArrayList<>();
      List<LogicalTypeId> types = new ArrayList<>();
      for (int v = 0; v < vectorsPerChunk[c]; v++) {
        names.add("c" + c + "." + v);
        types.add(LogicalTypeId.INT64);
      }
      chunks.add(new ResultSetDescriptor.ChunkDescriptor(false, false, names, types, false));
    }
    return new ResultSetDescriptor(chunks);
  }

  /** A one-pipeline plan from {@code chain} (source first, sink last). */
  static PhysicalPlan plan(ResultSetDescriptor descriptor, PhysicalOperator... chain) {
    List<PhysicalOperator> operators = List.of(chain);
    Pipeline pipeline = new Pipeline(0, operators, List.of(), descriptor, List.of());
    return new PhysicalPlan(
        chain[chain.length - 1], List.of(pipeline), byId(operators), List.of("v"));
  }

  static List<PhysicalOperator> byId(List<PhysicalOperator> operators) {
    List<PhysicalOperator> sorted = new ArrayList<>(operators);
    sorted.sort((a, b) -> Integer.compare(a.id(), b.id()));
    return sorted;
  }

  /** The ordered events of one execution: starts, combines, and finalizes. */
  static final class Events {
    final List<String> log = Collections.synchronizedList(new ArrayList<>());

    void add(String event) {
      log.add(event);
    }
  }

  /**
   * Emits {@code batches} batches handed out one per morsel through a shared counter. Chunk 0 slot
   * 0 holds {@code rows} INT64 values {@code batch * rows + i} under a selection of the configured
   * form (ALL, INDEXED every second row, BITMASK every third row); an optional chunk 1 holds {@code
   * secondRows} values under ALL; every batch carries {@code multiplicity}.
   */
  static final class NumberSource implements PhysicalOperator {
    /**
     * Conformance switch: with {@code LADYBUG4J_TEST_RANGE_SHIFT} set, every {@code ALL} batch that
     * fits is emitted as the range {@code ALL(shift, rows)} over vectors whose rows before {@code
     * shift} hold {@link #GARBAGE}, so the whole processor suite checks that every operator honours
     * a selection start. Zero (off) by default.
     */
    static final int RANGE_SHIFT = rangeShift();

    static final long GARBAGE = 0x7EADBEEFL;

    private static int rangeShift() {
      String value = System.getenv("LADYBUG4J_TEST_RANGE_SHIFT");
      return value == null || value.isBlank() ? 0 : Integer.parseInt(value.trim());
    }

    final int id;
    final int batches;
    final int rows;
    final SelectionForm form;
    final int secondRows;
    final long multiplicity;
    final long pauseNanos;
    final Events events;
    boolean ids;

    /** The exact morsel count the source reports, or -1 for a source that cannot count. */
    long reportedWork = -1;

    NumberSource(
        int id,
        int batches,
        int rows,
        SelectionForm form,
        int secondRows,
        long multiplicity,
        long pauseNanos,
        Events events) {
      this.id = id;
      this.batches = batches;
      this.rows = rows;
      this.form = form;
      this.secondRows = secondRows;
      this.multiplicity = multiplicity;
      this.pauseNanos = pauseNanos;
      this.events = events;
    }

    static NumberSource of(int id, int batches, int rows, SelectionForm form) {
      return new NumberSource(id, batches, rows, form, 0, 1, 0, null);
    }

    /** The selected values of one batch: what an all-pass consumer sees. */
    long selectedPerBatch() {
      return switch (form) {
        case ALL -> rows;
        case INDEXED -> (rows + 1) / 2;
        case BITMASK -> (rows + 2) / 3;
      };
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public long exactWork(ExecutionContext context) {
      return reportedWork;
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      Counter counter = new Counter();
      counter.events = events;
      counter.id = id;
      return counter;
    }

    static final class Counter implements OperatorSharedState {
      final AtomicInteger next = new AtomicInteger();
      Events events;
      int id;

      @Override
      public void finalizeState() {
        if (events != null) {
          events.add("finalize:" + id);
        }
      }
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      if (events != null) {
        events.add("start:" + id);
      }
      AtomicInteger next = ((Counter) worker.execution().sharedState(id)).next;
      DataChunk chunk = worker.chunk(0);
      ValueVector values =
          ValueVector.allocate(
              ids ? VectorLayout.internalId() : INT64,
              chunk.capacity(),
              chunk.state(),
              worker.governor(),
              worker.scope());
      chunk.setVector(0, values);
      DataChunk second = secondRows > 0 ? worker.chunk(1) : null;
      ValueVector secondValues = null;
      if (second != null) {
        secondValues =
            ValueVector.allocate(
                INT64, second.capacity(), second.state(), worker.governor(), worker.scope());
        second.setVector(0, secondValues);
      }
      ValueVector others = secondValues;
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          worker.checkCancelled(id);
          int batch = next.getAndIncrement();
          if (batch >= batches) {
            return false;
          }
          if (pauseNanos > 0) {
            long until = System.nanoTime() + pauseNanos;
            while (System.nanoTime() < until) {
              Thread.onSpinWait();
            }
          }
          profile.add(QueryProfile.Metric.MORSELS, id, 1);
          int shift =
              form == SelectionForm.ALL && rows + RANGE_SHIFT <= chunk.capacity() ? RANGE_SHIFT : 0;
          chunk.reset(rows + shift);
          VectorView view = values.openWriteView(0, rows + shift);
          for (int i = 0; i < shift; i++) {
            // Rows before the range: no consumer of ALL(shift, rows) may read them.
            if (ids) {
              view.setId(i, 0, GARBAGE);
            } else {
              view.setLong(i, GARBAGE);
            }
          }
          for (int i = 0; i < rows; i++) {
            long value = (long) batch * rows + i;
            if (ids) {
              view.setId(shift + i, value % 3, value);
            } else {
              view.setLong(shift + i, value);
            }
          }
          if (shift > 0) {
            chunk.selectRange(shift, rows);
          } else {
            select(chunk);
          }
          if (second != null) {
            second.reset(secondRows);
            VectorView secondView = others.openWriteView(0, secondRows);
            for (int i = 0; i < secondRows; i++) {
              secondView.setLong(i, i);
            }
          }
          worker.resultSet().setMultiplicity(multiplicity);
          return true;
        }
      };
    }

    private void select(DataChunk chunk) {
      SelectionWriter writer = chunk.selectionWriter();
      switch (form) {
        case ALL -> chunk.selectAll(rows);
        case INDEXED -> {
          MemorySegment positions = writer.beginIndexed(rows, (rows + 1) / 2);
          int count = 0;
          for (int i = 0; i < rows; i += 2) {
            positions.set(NativeLayouts.LE_INT, (long) count++ << 2, i);
          }
          writer.publishIndexed(count);
        }
        case BITMASK -> {
          MemorySegment words = writer.beginBitmask(rows);
          for (int i = 0; i < rows; i += 3) {
            long offset = (long) (i >>> 6) << 3;
            words.set(
                NativeLayouts.LE_LONG,
                offset,
                words.get(NativeLayouts.LE_LONG, offset) | (1L << (i & 63)));
          }
          writer.publishBitmask();
        }
      }
    }

    @Override
    public String describe() {
      return "numbers";
    }
  }

  /** Passes batches through and fails at the {@code failAt}-th batch across all workers. */
  static final class FailingOperator implements PhysicalOperator {
    final int id;
    final PhysicalOperator child;
    final int failAt;
    final CountDownLatch gate;

    FailingOperator(int id, PhysicalOperator child, int failAt) {
      this(id, child, failAt, new CountDownLatch(0));
    }

    /** Fails at batch {@code failAt} only once {@code gate} opened, at most 30 seconds later. */
    FailingOperator(int id, PhysicalOperator child, int failAt, CountDownLatch gate) {
      this.id = id;
      this.child = child;
      this.failAt = failAt;
      this.gate = gate;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.FILTER;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new NumberSource.Counter();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      AtomicInteger seen = ((NumberSource.Counter) worker.execution().sharedState(id)).next;
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          if (!input.getNextTuple()) {
            return false;
          }
          if (seen.incrementAndGet() == failAt) {
            awaitIgnoringInterrupts(gate);
            throw new IllegalStateException("injected failure at batch " + failAt);
          }
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "fails at batch " + failAt;
    }
  }

  /** Blocks its first worker for {@code blockMillis}, ignoring cancellation and interrupts. */
  static final class BlockingOperator implements PhysicalOperator {
    final int id;
    final PhysicalOperator child;
    final long blockMillis;
    final CountDownLatch blocked = new CountDownLatch(1);
    final CountDownLatch released = new CountDownLatch(1);

    /** Set when the blocked worker sees an interrupt; cancellation must never interrupt it. */
    final java.util.concurrent.atomic.AtomicBoolean interrupted =
        new java.util.concurrent.atomic.AtomicBoolean();

    BlockingOperator(int id, PhysicalOperator child, long blockMillis) {
      this.id = id;
      this.child = child;
      this.blockMillis = blockMillis;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.FILTER;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new OperatorLocalState() {
        private boolean done;

        @Override
        public boolean getNextTuple() {
          if (!done) {
            done = true;
            blocked.countDown();
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(blockMillis);
            while (System.nanoTime() < until) {
              try {
                Thread.sleep(5);
              } catch (InterruptedException ignored) {
                // Deliberately ignores interrupts: the stuck-worker timeout scenario.
                interrupted.set(true);
              }
            }
            released.countDown();
          }
          return input.getNextTuple();
        }

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "blocks " + blockMillis + "ms";
    }
  }

  /**
   * A pass-through operator scripted for the coordinator's failure paths. It can fail at
   * shared-state creation or at finalize, fail on one worker's first pull, or stall each worker's
   * first pull and then end that worker's input. A stall optionally waits for cancellation first,
   * then sleeps {@code baseMillis + workerIndex * stepMillis}; it ignores interrupts throughout.
   */
  static final class ScriptedOperator implements PhysicalOperator {
    final int id;
    final PhysicalOperator child;
    final boolean failSharedState;
    final boolean failFinalize;
    final int failWorker;
    final boolean stall;
    final boolean stallUntilCancelled;
    final boolean failAfterCancellation;
    final long baseMillis;
    final long stepMillis;
    final CountDownLatch stalling;
    // After its stall, a stalling worker waits until this holds, at most 30 seconds.
    private BooleanSupplier stallRelease = () -> true;

    private ScriptedOperator(
        int id,
        PhysicalOperator child,
        boolean failSharedState,
        boolean failFinalize,
        int failWorker,
        boolean stall,
        boolean stallUntilCancelled,
        boolean failAfterCancellation,
        long baseMillis,
        long stepMillis,
        int stallingWorkers) {
      this.id = id;
      this.child = child;
      this.failSharedState = failSharedState;
      this.failFinalize = failFinalize;
      this.failWorker = failWorker;
      this.stall = stall;
      this.stallUntilCancelled = stallUntilCancelled;
      this.failAfterCancellation = failAfterCancellation;
      this.baseMillis = baseMillis;
      this.stepMillis = stepMillis;
      this.stalling = new CountDownLatch(stallingWorkers);
    }

    static ScriptedOperator failingSharedState(int id, PhysicalOperator child) {
      return new ScriptedOperator(id, child, true, false, -1, false, false, false, 0, 0, 0);
    }

    static ScriptedOperator failingFinalize(int id, PhysicalOperator child) {
      return new ScriptedOperator(id, child, false, true, -1, false, false, false, 0, 0, 0);
    }

    /** Fails worker {@code failWorker}; every other worker stops staggered after cancellation. */
    static ScriptedOperator staggeredAfterFailure(
        int id, PhysicalOperator child, int failWorker, long stepMillis, int workers) {
      return new ScriptedOperator(
          id, child, false, false, failWorker, true, true, false, 0, stepMillis, workers - 1);
    }

    /** Every worker stops {@code millis} after cancellation. */
    static ScriptedOperator stoppingAfterCancellation(
        int id, PhysicalOperator child, long millis, int workers) {
      return new ScriptedOperator(
          id, child, false, false, -1, true, true, false, millis, 0, workers);
    }

    /**
     * Every worker waits for cancellation and then raises an unrelated failure, as a storage read
     * that fails because the database is closing would.
     */
    static ScriptedOperator failingAfterCancellation(int id, PhysicalOperator child, int workers) {
      return new ScriptedOperator(id, child, false, false, -1, true, true, true, 0, 0, workers);
    }

    /** Every worker that runs stalls for {@code millis}, cancelled or not. */
    static ScriptedOperator stalling(int id, PhysicalOperator child, long millis) {
      return new ScriptedOperator(id, child, false, false, -1, true, false, false, millis, 0, 1);
    }

    /**
     * Every worker that runs stalls until {@code release} holds, cancelled or not, at most 30
     * seconds.
     */
    static ScriptedOperator stallingUntil(int id, PhysicalOperator child, BooleanSupplier release) {
      ScriptedOperator operator = stalling(id, child, 0);
      operator.stallRelease = release;
      return operator;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.FILTER;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      if (failSharedState) {
        throw new IllegalStateException("injected shared-state failure");
      }
      if (failFinalize) {
        return new OperatorSharedState() {
          @Override
          public void finalizeState() {
            throw new IllegalStateException("injected finalize failure");
          }
        };
      }
      return OperatorSharedState.NONE;
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new OperatorLocalState() {
        private boolean first = true;

        @Override
        public boolean getNextTuple() {
          if (first) {
            first = false;
            if (worker.workerIndex() == failWorker) {
              throw QueryExecutionException.failed(
                  new IllegalStateException("injected failure on worker " + failWorker),
                  id,
                  worker.pipeline().id());
            }
            if (stall) {
              stalling.countDown();
              long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
              while (stallUntilCancelled
                  && !worker.execution().isCancelled()
                  && System.nanoTime() < deadline) {
                sleepIgnoringInterrupts(5);
              }
              sleepIgnoringInterrupts(baseMillis + worker.workerIndex() * stepMillis);
              while (!stallRelease.getAsBoolean() && System.nanoTime() < deadline) {
                sleepIgnoringInterrupts(1);
              }
              if (failAfterCancellation) {
                throw new IllegalStateException(
                    "injected failure after cancellation on worker " + worker.workerIndex());
              }
              return false;
            }
          }
          return input.getNextTuple();
        }

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "scripted";
    }
  }

  /** Waits for {@code latch} at most 30 seconds, ignoring interrupts like a stuck worker. */
  static void awaitIgnoringInterrupts(CountDownLatch latch) {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (latch.getCount() > 0 && System.nanoTime() < until) {
      try {
        latch.await(5, TimeUnit.MILLISECONDS);
      } catch (InterruptedException ignored) {
        // Deliberately ignores interrupts, as sleepIgnoringInterrupts does.
      }
    }
  }

  static void sleepIgnoringInterrupts(long millis) {
    long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    while (System.nanoTime() < until) {
      try {
        Thread.sleep(Math.max(1, Math.min(5, (until - System.nanoTime()) / 1_000_000)));
      } catch (InterruptedException ignored) {
        // Deliberately ignores interrupts: a worker that does not stop when asked.
      }
    }
  }

  /**
   * Counts the tuples it receives (selected counts of {@code scope} times multiplicity), records
   * every value of chunk 0 slot 0 at selected positions when {@code record} is set, and logs its
   * combines and its finalize.
   */
  static final class CountingSink implements PhysicalOperator {
    final int id;
    final PhysicalOperator child;
    final int[] scope;
    final boolean record;
    final Events events;

    CountingSink(int id, PhysicalOperator child, int[] scope, boolean record, Events events) {
      this.id = id;
      this.child = child;
      this.scope = scope;
      this.record = record;
      this.events = events;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.RESULT_COLLECTOR;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public boolean isSink() {
      return true;
    }

    static final class Shared implements OperatorSharedState {
      final AtomicLong tuples = new AtomicLong();
      final AtomicInteger finalizes = new AtomicInteger();
      final List<Long> values = Collections.synchronizedList(new ArrayList<>());
      final List<String> forms = Collections.synchronizedList(new ArrayList<>());
      final List<Long> secondSelected = Collections.synchronizedList(new ArrayList<>());
      Events events;

      @Override
      public void finalizeState() {
        finalizes.incrementAndGet();
        if (events != null) {
          events.add("finalize");
        }
      }
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      Shared shared = new Shared();
      shared.events = events;
      return shared;
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      Shared shared = (Shared) worker.execution().sharedState(id);
      DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
      io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor cursor =
          new io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor();
      return new Sink() {
        private long tuples;

        @Override
        public void execute() {
          while (input.getNextTuple()) {
            tuples += SelectionEdits.tupleCount(chunks, scope, worker.resultSet().multiplicity());
            if (record) {
              DataChunk chunk = chunks[0];
              shared.forms.add(
                  chunk.state().domainState() + "/" + chunk.state().selection().form());
              if (chunks.length > 1) {
                shared.secondSelected.add(chunks[1].state().selection().selectedCount());
              }
              VectorView view = chunk.vector(0).view();
              cursor.reset(chunk.state().selection());
              for (int position = cursor.next(); position >= 0; position = cursor.next()) {
                for (long copy = 0; copy < worker.resultSet().multiplicity(); copy++) {
                  shared.values.add(view.getLong(position));
                }
              }
            }
          }
        }

        @Override
        public void combine() {
          shared.tuples.addAndGet(tuples);
          if (events != null) {
            events.add("combine:" + worker.workerIndex());
          }
        }

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "counting sink";
    }
  }

  static int capacity() {
    return Limits.DEFAULT_VECTOR_CAPACITY;
  }
}
