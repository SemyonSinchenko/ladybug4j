package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.ReadOnlyTransaction;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Smoke case: one single-worker execution per operation of {@code source -> skip 100 -> limit ->
 * discarding sink} over 512 constant batches of {@code INT64} values, with a limit that is never
 * reached ({@code unreached}) or reached in the last batch ({@code lastBatch}). Every batch pays
 * the early-completion read of each streaming operator; the GC profiler reports B/op. A smoke
 * measurement, not a benchmark conclusion.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class SkipLimitBenchmark {

  private static final int BATCHES = 512;
  private static final int ROWS = Limits.DEFAULT_VECTOR_CAPACITY;
  private static final long SKIP = 100;

  @Param({"unreached", "lastBatch"})
  public String shape;

  private PhysicalPlan plan;
  private MemoryGovernor governor;
  private TaskScheduler scheduler;
  private Path file;
  private PageFile pages;

  @Setup(Level.Trial)
  public void open() throws IOException {
    long total = (long) BATCHES * ROWS;
    plan = plan(shape.equals("lastBatch") ? total - SKIP - ROWS / 2 : Long.MAX_VALUE / 2);
    governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    scheduler = TaskScheduler.create(1);
    file = Files.createTempFile("ladybug4j-skip-limit-benchmark", ".db");
    Files.write(file, new byte[NativeFormat.PAGE_SIZE]);
    Files.setLastModifiedTime(
        file, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)));
    pages = PageFile.open(file);
  }

  @TearDown(Level.Trial)
  public void close() throws IOException {
    scheduler.close();
    pages.close();
    Files.deleteIfExists(file);
  }

  @Benchmark
  public long skipLimit() {
    try (MemoryScope scope = MemoryScope.create("skip-limit-benchmark", ScopeRole.QUERY)) {
      ExecutionContext context =
          ExecutionContext.create(
              ReadOnlyTransaction.open(pages.acquireQuerySnapshot()),
              governor,
              scope,
              ExecutionOptions.withThreads(1));
      context.start(plan);
      try {
        for (Pipeline pipeline : plan.pipelines()) {
          new Task(plan, pipeline, context).run(scheduler);
        }
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
      return context.profile().get(QueryProfile.Metric.OUTPUT_ROWS, 2);
    }
  }

  private PhysicalPlan plan(long limit) {
    ResultSetDescriptor descriptor =
        new ResultSetDescriptor(
            List.of(
                new ResultSetDescriptor.ChunkDescriptor(
                    false, false, List.of("v"), List.of(LogicalTypeId.INT64), false)));
    Source source = new Source(0);
    Skip skip = new Skip(1, source, SKIP, new int[] {0}, 0);
    Limit cut = new Limit(2, skip, limit, new int[] {0}, 0);
    Discard discard = new Discard(3, cut);
    List<PhysicalOperator> operators = List.of(source, skip, cut, discard);
    Pipeline pipeline = new Pipeline(0, operators, List.of(), descriptor, List.of());
    return new PhysicalPlan(discard, List.of(pipeline), operators, List.of("v"));
  }

  /** Emits {@code BATCHES} batches of one unflat INT64 chunk whose values are written once. */
  private final class Source implements PhysicalOperator {
    private final int id;

    Source(int id) {
      this.id = id;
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
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      DataChunk chunk = worker.chunk(0);
      ValueVector[] vectors =
          VectorLayouts.install(
              chunk, List.of(VectorLayout.fixedWidth(8, true)), worker.governor(), worker.scope());
      // Written once: skip and limit read no values, and a reset keeps the vector's data, so no
      // write view is opened per batch.
      VectorView out = vectors[0].openWriteView(0, ROWS);
      for (int i = 0; i < ROWS; i++) {
        out.setLong(i, i);
      }
      AtomicInteger next = new AtomicInteger();
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          if (next.getAndIncrement() >= BATCHES) {
            return false;
          }
          chunk.reset(ROWS);
          chunk.selectAll(ROWS);
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "constant INT64 batches";
    }
  }

  /** A sink that pulls its input and keeps nothing. */
  private static final class Discard implements PhysicalOperator {
    private final int id;
    private final PhysicalOperator child;

    Discard(int id, PhysicalOperator child) {
      this.id = id;
      this.child = child;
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

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new Sink() {
        @Override
        public void execute() {
          while (input.getNextTuple()) {
            // The scan's profile counts the rows.
          }
        }

        @Override
        public void combine() {}

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "discard";
    }
  }
}
