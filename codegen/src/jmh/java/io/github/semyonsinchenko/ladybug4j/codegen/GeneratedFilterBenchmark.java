package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import java.nio.charset.StandardCharsets;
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
 * Smoke case: one 2048-row batch of a benchmark filter region per operation, on the region's scalar
 * operators or its generated stage. {@code contains-and-length} is q20's {@code c.content CONTAINS
 * "World War II" AND c.length > 1000}; {@code date} is q08's {@code p.birthday >
 * DATE("1990-01-01")}, folded to a date literal by the optimizer. Each operation reinstalls the
 * input selection first. {@code int64-lt} is {@code x < 1000} over values 0-1999, the
 * compare-to-bitmask flavor's grid cell; {@code generated-scalar} is the generated stage in the
 * forced scalar mode, without the flavor, and {@code nulls} is the share of null rows in percent. A
 * smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class GeneratedFilterBenchmark {

  @Param({"contains-and-length", "date", "int64-lt"})
  public String filter;

  @Param({"ALL", "BITMASK-10", "BITMASK-25", "BITMASK-50"})
  public String selection;

  @Param({"scalar", "generated", "generated-scalar"})
  public String backend;

  @Param({"0"})
  public int nulls;

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final String[] WORDS = {"World War II", "peace", "war", "World", "II", "x"};

  private RegionHarness.Bench bench;
  private OperatorLocalState state;

  @Setup(Level.Trial)
  public void open() {
    List<RegionHarness.ChunkSpec> chunks =
        List.of(
            new RegionHarness.ChunkSpec(
                false,
                List.of(LogicalTypeId.INT64, LogicalTypeId.STRING, LogicalTypeId.DATE),
                List.of(),
                false));
    Random random = new Random(20);
    int rows = 2048;
    Object[][] values = new Object[3][rows];
    for (int row = 0; row < rows; row++) {
      values[0][row] = (long) random.nextInt(2000);
      StringBuilder text = new StringBuilder();
      for (int word = 0; word < 12; word++) {
        text.append(WORDS[random.nextInt(WORDS.length)]).append(' ');
      }
      values[1][row] = text.toString().getBytes(StandardCharsets.UTF_8);
      values[2][row] = 5000 + random.nextInt(20000);
      if (nulls > 0 && random.nextInt(100) < nulls) {
        values[0][row] = null;
        values[2][row] = null;
      }
    }
    SelectionForm form = selection.equals("ALL") ? SelectionForm.ALL : SelectionForm.BITMASK;
    int percent = selection.equals("ALL") ? 100 : Integer.parseInt(selection.substring(8));
    List<Integer> positions = new ArrayList<>();
    for (int row = 0; row < rows; row++) {
      if (random.nextInt(100) < percent) {
        positions.add(row);
      }
    }
    RegionHarness.ChunkBatch batch =
        new RegionHarness.ChunkBatch(
            rows, 0, form, positions.stream().mapToInt(Integer::intValue).toArray(), 0, values);
    ExpressionStageRegion region = region();
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region, chunks, List.of(new RegionHarness.Batch(List.of(batch))), List.of());
    bench = RegionHarness.bench(spec, 0);
    if (backend.equals("scalar")) {
      state = bench.scalarState(bench.input(Long.MAX_VALUE));
      return;
    }
    CodegenOptions options =
        new CodegenOptions(
            CodegenOptions.Mode.EAGER,
            2,
            8,
            CodegenOptions.HUGE_METHOD_LIMIT,
            java.time.Duration.ofSeconds(30),
            false,
            backend.equals("generated-scalar")
                ? CodegenOptions.Fault.SCALAR_FLAVORS
                : CodegenOptions.Fault.NONE,
            CodegenOptions.DEFAULT_ADAPTIVE_TIME_BUDGET,
            1,
            16,
            CodegenOptions.WarmUp.RUNS,
            false);
    state =
        new CodegenBackend(options)
            .compile(region)
            .orElseThrow()
            .createLocalState(bench.worker(), bench.input(Long.MAX_VALUE));
  }

  private ExpressionStageRegion region() {
    ExpressionDescription predicate =
        filter.equals("int64-lt")
            ? call(
                "LESS_THAN",
                ref(LogicalTypeId.INT64, 0),
                new ExpressionDescription.Literal(LogicalTypeId.INT64, 1000L, source("l")))
            : filter.equals("date")
                ? call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.DATE, 2),
                    new ExpressionDescription.Literal(LogicalTypeId.DATE, 7305, source("d")))
                : call(
                    "AND",
                    call(
                        "CONTAINS",
                        ref(LogicalTypeId.STRING, 1),
                        new ExpressionDescription.Literal(
                            LogicalTypeId.STRING,
                            new Utf8ConstantPool().encode("World War II"),
                            source("s"))),
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0),
                        new ExpressionDescription.Literal(
                            LogicalTypeId.INT64, 1000L, source("l"))));
    return new ExpressionStageRegion(
        List.of(1),
        List.of(),
        List.of(),
        List.of(new ExpressionStageRegion.FilterStep(1, predicate, 0, List.of(0))),
        Set.of());
  }

  private static SourceRef source(String text) {
    return new SourceRef(0, text.length(), 1, 0, text);
  }

  private static ExpressionDescription ref(LogicalTypeId type, int slot) {
    return new ExpressionDescription.Reference(type, new DataPos(0, slot), source("c" + slot));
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
    state.close();
    bench.close();
  }

  @Benchmark
  public boolean filterOneBatch() {
    bench.reselect();
    if (!state.getNextTuple()) {
      throw new IllegalStateException("every batch has survivors");
    }
    return true;
  }
}
