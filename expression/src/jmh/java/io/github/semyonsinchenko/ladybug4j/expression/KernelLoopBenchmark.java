package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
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
 * Change 124.9 Phase 1: one 2048-row batch of an interpreted kernel over the design's grid - shape,
 * input selection form, selectivity (the share of input rows the selection keeps, and the share of
 * them the filter passes), and null share. {@code x < c} runs as a filter, {@code x + y} and Kleene
 * {@code a AND b} as evaluations. Change 135.18 adds the per-row shapes: a string equality and
 * {@code CONTAINS} against a constant and an internal-ID equality, all as filters. Run the same
 * class on HEAD and on the change for the current and the new loop shapes. A smoke measurement, not
 * a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class KernelLoopBenchmark {

  private static final int ROWS = 2048;

  @Param({"lt-filter", "add", "and", "eq-string", "contains", "id-eq"})
  public String shape;

  @Param({"ALL", "INDEXED", "BITMASK"})
  public String form;

  @Param({"0.5", "10", "50", "95"})
  public double selectivity;

  @Param({"0", "10"})
  public int nulls;

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunk chunk;
  private SelectionVector selection;
  private int selected;
  private ExpressionEvaluator evaluator;

  @Setup(Level.Trial)
  public void open() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("bench", ScopeRole.WORKER);
    chunk = DataChunk.create(ROWS, governor, scope);
    Random random = new Random(1249);
    Long[] x = new Long[ROWS];
    Long[] y = new Long[ROWS];
    Boolean[] a = new Boolean[ROWS];
    Boolean[] b = new Boolean[ROWS];
    String[] strings = new String[ROWS];
    long[] tableIds = new long[ROWS];
    long[] offsets = new long[ROWS];
    long[] otherOffsets = new long[ROWS];
    for (int i = 0; i < ROWS; i++) {
      x[i] = random.nextInt(100) < nulls ? null : (long) random.nextInt(100_000);
      y[i] = random.nextInt(100) < nulls ? null : (long) random.nextInt(100_000);
      a[i] = random.nextInt(100) < nulls ? null : random.nextDouble() * 100 < selectivity;
      b[i] = random.nextInt(100) < nulls ? null : random.nextBoolean();
      // Short inline and long values; `selectivity` percent equal the constant or contain "key".
      boolean hit = random.nextDouble() * 100 < selectivity;
      strings[i] =
          random.nextInt(100) < nulls
              ? null
              : hit
                  ? "key"
                  : (random.nextBoolean() ? "v" : "a longer value ") + random.nextInt(1000);
      tableIds[i] = random.nextInt(2);
      offsets[i] = random.nextInt(1000);
      otherOffsets[i] = hit ? offsets[i] : offsets[i] + 1;
    }
    chunk.setVector(0, TestVectors.int64(chunk.state(), governor, scope, x));
    chunk.setVector(1, TestVectors.int64(chunk.state(), governor, scope, y));
    chunk.setVector(2, TestVectors.bools(chunk.state(), governor, scope, a));
    chunk.setVector(3, TestVectors.bools(chunk.state(), governor, scope, b));
    chunk.setVector(4, TestVectors.strings(chunk.state(), governor, scope, strings));
    chunk.setVector(5, TestVectors.ids(chunk.state(), governor, scope, tableIds, offsets));
    chunk.setVector(6, TestVectors.ids(chunk.state(), governor, scope, tableIds, otherOffsets));
    SelectionForm selectionForm = SelectionForm.valueOf(form);
    List<Integer> positions = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      if (selectionForm == SelectionForm.ALL || random.nextDouble() * 100 < selectivity) {
        positions.add(i);
      }
    }
    if (positions.isEmpty()) {
      positions.add(0);
    }
    selected = positions.size();
    selection =
        selectionForm == SelectionForm.ALL
            ? null
            : TestVectors.selection(
                selectionForm,
                positions.stream().mapToInt(Integer::intValue).toArray(),
                ROWS,
                governor,
                scope);
    ExpressionDescription description =
        switch (shape) {
          // The constant passes `selectivity` percent of the uniform values.
          case "lt-filter" ->
              call(
                  "LESS_THAN",
                  ref(LogicalTypeId.INT64, 0),
                  new ExpressionDescription.Literal(
                      LogicalTypeId.INT64, (long) (selectivity * 1000), source("c")));
          case "add" -> call("+", ref(LogicalTypeId.INT64, 0), ref(LogicalTypeId.INT64, 1));
          case "and" -> call("AND", ref(LogicalTypeId.BOOL, 2), ref(LogicalTypeId.BOOL, 3));
          case "eq-string" -> call("EQUALS", ref(LogicalTypeId.STRING, 4), string("key"));
          case "contains" -> call("CONTAINS", ref(LogicalTypeId.STRING, 4), string("key"));
          case "id-eq" ->
              call("EQUALS", ref(LogicalTypeId.INTERNAL_ID, 5), ref(LogicalTypeId.INTERNAL_ID, 6));
          default -> throw new IllegalArgumentException(shape);
        };
    reselect();
    evaluator = ExpressionEvaluators.create(description, List.of(chunk), governor, scope);
  }

  private void reselect() {
    if (selection == null) {
      chunk.selectAll(ROWS);
    } else {
      chunk.setSelection(selection);
      chunk.setCount(selected);
    }
  }

  private static ExpressionDescription string(String value) {
    return new ExpressionDescription.Literal(
        LogicalTypeId.STRING, new Utf8ConstantPool().encode(value), source(value));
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
    evaluator.close();
    if (selection != null) {
      selection.close();
    }
    chunk.close();
    scope.close();
  }

  @Benchmark
  public boolean batch() {
    reselect();
    if (!shape.equals("add") && !shape.equals("and")) {
      return evaluator.select(chunk);
    }
    evaluator.evaluate();
    return true;
  }
}
