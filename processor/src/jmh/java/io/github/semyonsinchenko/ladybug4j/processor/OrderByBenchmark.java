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
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderByScan;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderBySink;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.ReadOnlyTransaction;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.SplittableRandom;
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
 * Smoke case: one single-worker execution per operation of {@code source -> order-by sink} then
 * {@code scan -> counting sink} over 1 048 576 pseudo-random {@code INT64} values in 512 batches,
 * as a full sort and as a top-10. The source writes precomputed values; the counting sink reads
 * nothing. The GC profiler reports B/op. A smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class OrderByBenchmark {

  private static final int BATCHES = 512;
  private static final int ROWS = Limits.DEFAULT_VECTOR_CAPACITY;

  @Param({"fullSort", "topTen"})
  public String shape;

  private long[][] values;
  private PhysicalPlan plan;
  private MemoryGovernor governor;
  private TaskScheduler scheduler;
  private Path file;
  private PageFile pages;

  @Setup(Level.Trial)
  public void open() throws IOException {
    SplittableRandom random = new SplittableRandom(45);
    values = new long[BATCHES][ROWS];
    for (long[] batch : values) {
      for (int i = 0; i < ROWS; i++) {
        batch[i] = random.nextLong();
      }
    }
    plan = plan(shape.equals("topTen"));
    governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    scheduler = TaskScheduler.create(1);
    file = Files.createTempFile("ladybug4j-order-by-benchmark", ".db");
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
  public long orderBy() {
    try (MemoryScope scope = MemoryScope.create("order-by-benchmark", ScopeRole.QUERY)) {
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

  private PhysicalPlan plan(boolean topTen) {
    VectorLayout layout = VectorLayout.fixedWidth(8, true);
    ResultSetDescriptor descriptor =
        new ResultSetDescriptor(
            List.of(
                new ResultSetDescriptor.ChunkDescriptor(
                    false, false, List.of("v"), List.of(LogicalTypeId.INT64), false)));
    Source source = new Source(0);
    OrderBySink sink =
        new OrderBySink(
            1,
            topTen ? PhysicalOperatorType.TOP_K : PhysicalOperatorType.ORDER_BY,
            source,
            "v",
            "v",
            new OrderKeys(List.of(ValueForm.FIXED_8), List.of(false), new int[] {0}),
            List.of(new DataPos(0, 0)),
            new OrderBySink.Columns(
                List.of(new DataPos(0, 0)), List.of(layout), List.of(), List.of(), 0),
            new int[] {0},
            0,
            topTen ? 10 : -1,
            false);
    OrderByScan scan =
        new OrderByScan(
            2,
            topTen ? PhysicalOperatorType.TOP_K_SCAN : PhysicalOperatorType.ORDER_BY_SCAN,
            sink,
            0,
            new int[0],
            0,
            topTen ? 10 : Long.MAX_VALUE,
            new int[] {0});
    Discard discard = new Discard(3, scan);
    Pipeline sinkPipeline =
        new Pipeline(0, List.of(source, sink), List.of(), descriptor, List.of());
    Pipeline scanPipeline =
        new Pipeline(1, List.of(scan, discard), List.of(sinkPipeline), descriptor, List.of());
    return new PhysicalPlan(
        discard,
        List.of(sinkPipeline, scanPipeline),
        List.of(source, sink, scan, discard),
        List.of("v"));
  }

  /** Writes the precomputed batches into one unflat INT64 chunk, one batch per pull. */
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
      AtomicInteger next = new AtomicInteger();
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          int batch = next.getAndIncrement();
          if (batch >= BATCHES) {
            return false;
          }
          chunk.reset(ROWS);
          VectorView out = vectors[0].openWriteView(0, ROWS);
          long[] data = values[batch];
          for (int i = 0; i < ROWS; i++) {
            out.setLong(i, data[i]);
          }
          chunk.selectAll(ROWS);
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "precomputed INT64 batches";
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
