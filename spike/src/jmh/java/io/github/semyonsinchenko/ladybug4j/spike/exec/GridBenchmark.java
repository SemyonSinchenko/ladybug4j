package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.Arena;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Time per batch of one grid cell under one variant and kernel form. The annotation defaults are
 * the local smoke scope; the session passes every {@link Grid#CELLS} cell with its applicable
 * variants ({@link GridPlan}). Before any measurement the setup checks the variant against the row
 * reference on the first batches, so a wrong variant fails instead of producing a number. An
 * overflowing batch (the error-order cells) counts as one evaluated batch.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(jvmArgsAppend = {"--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED"})
public class GridBenchmark {
  private static final int CHECKED_BATCHES = 2;

  @Param({"filter:INT64:d2:s10:n0:all:cache:e0", "arith:DOUBLE:d2:s100:n10:bits:cache:e0"})
  public String cell;

  @Param({"INTERPRETER", "FUSED", "FUSED_VECTOR", "FUSED_CLASSFILE"})
  public Variant variant;

  @Param({"CALL"})
  public KernelForm form;

  private Arena arena;
  private Batch[] batches;
  private Evaluator evaluator;
  private Output output;
  private int cursor;

  @Setup(Level.Trial)
  public void setUp() {
    arena = Arena.ofShared();
    Grid.Dataset data = Grid.build(cell, arena);
    if (!variant.supports(data.stage())) {
      throw new IllegalArgumentException(variant + " has no form for " + cell);
    }
    batches = data.batches();
    Column out =
        data.stage().kind() == Stage.Kind.PROJECT
            ? Column.allocate(
                arena, data.stage().expr().type(), data.stage().expr().scale(), 0, Grid.BATCH_ROWS)
            : null;
    output = new Output(Grid.BATCH_ROWS, out);
    evaluator = variant.compile(data.stage(), form, arena, Grid.BATCH_ROWS);
    ReferenceCheck.check(data.stage(), evaluator, batches, output, CHECKED_BATCHES);
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    arena.close();
  }

  @Benchmark
  public int batch() {
    Batch batch = batches[cursor];
    cursor = cursor + 1 == batches.length ? 0 : cursor + 1;
    try {
      return evaluator.run(batch, output);
    } catch (EvaluationException overflow) {
      return -overflow.row();
    }
  }
}
