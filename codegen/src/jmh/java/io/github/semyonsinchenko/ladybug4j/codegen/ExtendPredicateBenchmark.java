package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.ScanPredicateStage;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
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
 * Change 135.16 depth ladder: one owned extend predicate stage evaluated over one decoded window of
 * {@code window} rows per operation, the way {@code ScanPredicateFilter.filter} calls it: rows
 * {@code [0, window)} of the scan chunk under an {@code ALL} selection, kept positions written to
 * an {@code int[]}. {@code interpreted} runs the build-time kernels through the expression
 * evaluator and reads the kept rows from its published selection; {@code generated} binds the stage
 * frame and runs the fused stage of the change 105 emitter ({@link GeneratedScanPredicate}). The
 * predicates are error-free single conjuncts over a {@code DOUBLE x} in {@code [0, 100)} and an
 * {@code INT64 w} in {@code [0, 1000)}, one in twelve of each null; {@code pass} is the share of
 * non-null rows each keeps (about; the thresholds below are derived from it as {@code p}), and
 * {@code depth} is the height of the expression tree:
 *
 * <ul>
 *   <li>1: {@code x < 100p}
 *   <li>2: {@code x * 2.0 < 200p}
 *   <li>4: {@code x * 2.0 + 1.0 < 200q + 1 OR w < 1000q} with {@code q = 1 - sqrt(1 - p)}
 *   <li>8: {@code (((x * 2.0 + 1.0) * 0.5 - 3.0) * 1.5 < 150a - 3.75 AND w > 1000(1 - a)) OR x >
 *       100(1 - p/2)} with {@code a = sqrt(p/2)}
 * </ul>
 *
 * A smoke measurement unless run with the {@code full} preset on the gate host.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ExtendPredicateBenchmark {

  @Param({"1", "2", "4", "8"})
  public int depth;

  @Param({"16", "64", "256", "1024", "2048"})
  public int window;

  @Param({"interpreted", "generated"})
  public String backend;

  @Param({"10", "50", "90"})
  public int pass;

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final int ROWS = 2048;

  private RegionHarness.Bench bench;
  private DataChunk chunk;
  private ExpressionEvaluator evaluator;
  private ScanPredicateStage kernel;
  private final SelectionCursor cursor = new SelectionCursor();
  private final int[] kept = new int[ROWS];

  @Setup(Level.Trial)
  public void open() {
    List<RegionHarness.ChunkSpec> chunks =
        List.of(
            new RegionHarness.ChunkSpec(
                false, List.of(LogicalTypeId.DOUBLE, LogicalTypeId.INT64), List.of(), false));
    Random random = new Random(13516);
    Object[][] values = new Object[2][ROWS];
    for (int row = 0; row < ROWS; row++) {
      values[0][row] = random.nextInt(12) == 0 ? null : random.nextDouble() * 100;
      values[1][row] = random.nextInt(12) == 0 ? null : (long) random.nextInt(1000);
    }
    RegionHarness.ChunkBatch batch =
        new RegionHarness.ChunkBatch(ROWS, 0, SelectionForm.ALL, new int[0], 0, values);
    ExpressionDescription predicate = predicate(depth, pass / 100.0);
    ExpressionStageRegion region =
        new ExpressionStageRegion(
            List.of(1),
            List.of(new DataPos(0, 0), new DataPos(0, 1)),
            List.of(),
            List.of(new ExpressionStageRegion.FilterStep(1, predicate, 0, List.of(0))),
            Set.of());
    bench =
        RegionHarness.bench(
            new RegionHarness.Spec(
                region, chunks, List.of(new RegionHarness.Batch(List.of(batch))), List.of()),
            0);
    WorkerContext worker = bench.worker();
    chunk = worker.chunk(0);
    if (backend.equals("interpreted")) {
      evaluator =
          ExpressionEvaluators.create(
              predicate, worker.chunks(), worker.parameters(), worker.governor(), worker.scope());
      return;
    }
    GeneratedRegionStage stage =
        (GeneratedRegionStage)
            new CodegenBackend(CodegenOptions.defaults())
                .compile(region)
                .orElseThrow(() -> new IllegalStateException("depth " + depth + " not generated"));
    kernel = GeneratedScanPredicate.factory(stage).create(worker);
  }

  private static ExpressionDescription predicate(int depth, double p) {
    double q = 1 - Math.sqrt(1 - p);
    double a = Math.sqrt(p / 2);
    return switch (depth) {
      case 1 -> call("LESS_THAN", x(), real(100 * p));
      case 2 -> call("LESS_THAN", call("*", x(), real(2.0)), real(200 * p));
      case 4 ->
          call(
              "OR",
              call("LESS_THAN", call("+", call("*", x(), real(2.0)), real(1.0)), real(200 * q + 1)),
              call("LESS_THAN", w(), integer(Math.round(1000 * q))));
      case 8 ->
          call(
              "OR",
              call(
                  "AND",
                  call(
                      "LESS_THAN",
                      call(
                          "*",
                          call(
                              "-",
                              call("*", call("+", call("*", x(), real(2.0)), real(1.0)), real(0.5)),
                              real(3.0)),
                          real(1.5)),
                      real(150 * a - 3.75)),
                  call("GREATER_THAN", w(), integer(Math.round(1000 * (1 - a))))),
              call("GREATER_THAN", x(), real(100 * (1 - p / 2))));
      default -> throw new IllegalArgumentException("depth " + depth + " is not 1, 2, 4 or 8");
    };
  }

  private static SourceRef source(String text) {
    return new SourceRef(0, text.length(), 1, 0, text);
  }

  private static ExpressionDescription x() {
    return new ExpressionDescription.Reference(
        LogicalTypeId.DOUBLE, new DataPos(0, 0), source("x"));
  }

  private static ExpressionDescription w() {
    return new ExpressionDescription.Reference(LogicalTypeId.INT64, new DataPos(0, 1), source("w"));
  }

  private static ExpressionDescription real(double value) {
    return new ExpressionDescription.Literal(LogicalTypeId.DOUBLE, value, source("r"));
  }

  private static ExpressionDescription integer(long value) {
    return new ExpressionDescription.Literal(LogicalTypeId.INT64, value, source("i"));
  }

  private static ExpressionDescription call(String name, ExpressionDescription... children) {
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

  @TearDown(Level.Trial)
  public void close() {
    if (kernel != null) {
      kernel.close();
    }
    if (evaluator != null) {
      evaluator.close();
    }
    bench.close();
  }

  /** One window, as the scan presents it: rows {@code [0, window)} at base 0 under {@code ALL}. */
  @Benchmark
  public int filterOneWindow() {
    chunk.selectAll(window);
    chunk.vector(0).setBaseAndCount(0, window);
    chunk.vector(1).setBaseAndCount(0, window);
    if (kernel != null) {
      return kernel.filter(chunk, 0, window, kept, 0);
    }
    int passing = 0;
    if (evaluator.select(chunk)) {
      SelectionVector selection = chunk.state().selection();
      // ScanPredicateFilter.keptRows: one bulk copy of an INDEXED selection's positions.
      if (selection.form() == SelectionForm.INDEXED) {
        passing = (int) selection.selectedCount();
        MemorySegment.copy(selection.positionsSegment(), NativeLayouts.LE_INT, 0, kept, 0, passing);
        return passing;
      }
      cursor.reset(selection);
      for (int position = cursor.next(); position >= 0; position = cursor.next()) {
        kept[passing++] = position;
      }
    }
    return passing;
  }
}
