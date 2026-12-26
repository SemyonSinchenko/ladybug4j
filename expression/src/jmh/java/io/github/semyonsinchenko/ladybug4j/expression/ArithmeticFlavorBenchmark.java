package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.kernel.VectorArithmetic;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;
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
 * Upper bound of vector and per-word overflow flavors: one 2048-row batch of nullable {@code INT64}
 * or {@code DOUBLE} {@code +}, {@code -} or {@code *} of two unflat columns, by the interpreter
 * kernel ({@code interpreter}), by a plain scalar word loop that reads every lane and collects
 * overflow flags per 64-row word, checking them once per word against the selected valid lanes
 * ({@code wordFlags}), by a Vector API loop doing the same with lane masks ({@code vector}), and by
 * the interpreter's vector flavor itself ({@code shipped}, exact multiply check and NaN rule
 * included). Where the flavor is on (512-bit species), {@code interpreter} runs it too. The hand
 * loops write values and the result validity words; they raise nothing (the data never overflows)
 * but compute the check. A bound for a decision record, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ArithmeticFlavorBenchmark {

  private static final int ROWS = 2048;
  private static final int WORDS = ROWS / 64;
  private static final ValueLayout.OfLong LONG = NativeLayouts.LE_LONG;
  private static final ValueLayout.OfDouble DOUBLE =
      ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;
  private static final VectorSpecies<Double> DOUBLES = DoubleVector.SPECIES_PREFERRED;
  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  @Param({"INT64", "DOUBLE"})
  public String type;

  @Param({"add", "sub", "mul"})
  public String op;

  @Param({"ALL", "BITMASK"})
  public String form;

  @Param({"0", "10"})
  public int nulls;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunk chunk;
  private SelectionVector selection;
  private int selected;
  private ExpressionEvaluator evaluator;

  private Arena arena;
  private MemorySegment left;
  private MemorySegment right;
  private MemorySegment leftValid;
  private MemorySegment rightValid;
  private MemorySegment selectionWords;
  private MemorySegment out;
  private MemorySegment outValid;
  private boolean doubles;
  private int opCode;

  @Setup(Level.Trial)
  public void open() {
    doubles = type.equals("DOUBLE");
    opCode =
        switch (op) {
          case "add" -> 0;
          case "sub" -> 1;
          default -> 2;
        };
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("bench", ScopeRole.WORKER);
    chunk = DataChunk.create(ROWS, governor, scope);
    arena = Arena.ofConfined();
    left = arena.allocate(ROWS * 8L, 64);
    right = arena.allocate(ROWS * 8L, 64);
    out = arena.allocate(ROWS * 8L, 64);
    leftValid = arena.allocate(WORDS * 8L, 64);
    rightValid = arena.allocate(WORDS * 8L, 64);
    outValid = arena.allocate(WORDS * 8L, 64);
    selectionWords = arena.allocate(WORDS * 8L, 64);
    Random random = new Random(81);
    Long[] x = new Long[ROWS];
    Long[] y = new Long[ROWS];
    Double[] dx = new Double[ROWS];
    Double[] dy = new Double[ROWS];
    for (int i = 0; i < ROWS; i++) {
      boolean nullX = random.nextInt(100) < nulls;
      boolean nullY = random.nextInt(100) < nulls;
      long a = random.nextInt(100_000);
      long b = random.nextInt(100_000);
      x[i] = nullX ? null : a;
      y[i] = nullY ? null : b;
      dx[i] = nullX ? null : a / 7.0;
      dy[i] = nullY ? null : b / 7.0;
      if (doubles) {
        left.setAtIndex(DOUBLE, i, a / 7.0);
        right.setAtIndex(DOUBLE, i, b / 7.0);
      } else {
        left.setAtIndex(LONG, i, a);
        right.setAtIndex(LONG, i, b);
      }
      setBit(leftValid, i, !nullX);
      setBit(rightValid, i, !nullY);
    }
    LogicalTypeId id = doubles ? LogicalTypeId.DOUBLE : LogicalTypeId.INT64;
    chunk.setVector(
        0,
        doubles
            ? TestVectors.int64(chunk.state(), governor, scope, bits(dx))
            : TestVectors.int64(chunk.state(), governor, scope, x));
    chunk.setVector(
        1,
        doubles
            ? TestVectors.int64(chunk.state(), governor, scope, bits(dy))
            : TestVectors.int64(chunk.state(), governor, scope, y));
    SelectionForm selectionForm = SelectionForm.valueOf(form);
    List<Integer> positions = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      boolean keep = selectionForm == SelectionForm.ALL || random.nextBoolean();
      setBit(selectionWords, i, keep);
      if (keep) {
        positions.add(i);
      }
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
    String name =
        switch (op) {
          case "add" -> "+";
          case "sub" -> "-";
          default -> "*";
        };
    List<LogicalTypeId> types = List.of(id, id);
    FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().matchScalar(types);
    SourceRef source = new SourceRef(0, 1, 1, 0, name);
    ExpressionDescription description =
        new ExpressionDescription.Function(
            overload,
            KernelDescriptors.forOverload(overload).orElseThrow(),
            List.of(
                new ExpressionDescription.Reference(id, new DataPos(0, 0), source),
                new ExpressionDescription.Reference(id, new DataPos(0, 1), source)),
            overload.returnType(),
            source);
    reselect();
    evaluator = ExpressionEvaluators.create(description, List.of(chunk), governor, scope);
  }

  /** The raw bits of each value, as a {@code DOUBLE} column stores them. */
  private static Long[] bits(Double[] values) {
    Long[] bits = new Long[values.length];
    for (int i = 0; i < values.length; i++) {
      bits[i] = values[i] == null ? null : Double.doubleToRawLongBits(values[i]);
    }
    return bits;
  }

  private static void setBit(MemorySegment words, int position, boolean value) {
    long word = words.getAtIndex(LONG, position >>> 6);
    long bit = 1L << (position & 63);
    words.setAtIndex(LONG, position >>> 6, value ? word | bit : word & ~bit);
  }

  private void reselect() {
    if (selection == null) {
      chunk.selectAll(ROWS);
    } else {
      chunk.setSelection(selection);
      chunk.setCount(selected);
    }
  }

  @TearDown(Level.Trial)
  public void close() {
    evaluator.close();
    if (selection != null) {
      selection.close();
    }
    chunk.close();
    scope.close();
    arena.close();
  }

  @Benchmark
  public boolean interpreter() {
    reselect();
    evaluator.evaluate();
    return true;
  }

  @Benchmark
  public long wordFlags() {
    boolean all = selection == null;
    long failures = 0;
    for (int w = 0; w < WORDS; w++) {
      long lanes = all ? -1L : selectionWords.getAtIndex(LONG, w);
      long valid = leftValid.getAtIndex(LONG, w) & rightValid.getAtIndex(LONG, w) & lanes;
      long overflow = doubles ? doubleWord(w) : longWord(w);
      failures |= overflow & valid;
      outValid.setAtIndex(LONG, w, valid);
    }
    if (failures != 0) {
      throw new ArithmeticException("overflow");
    }
    return failures;
  }

  private long longWord(int w) {
    long flags = 0;
    int base = w << 6;
    switch (opCode) {
      case 0 -> {
        for (int lane = 0; lane < 64; lane++) {
          long a = left.getAtIndex(LONG, base + lane);
          long b = right.getAtIndex(LONG, base + lane);
          long r = a + b;
          out.setAtIndex(LONG, base + lane, r);
          flags |= (((a ^ r) & (b ^ r)) >>> 63) << lane;
        }
      }
      case 1 -> {
        for (int lane = 0; lane < 64; lane++) {
          long a = left.getAtIndex(LONG, base + lane);
          long b = right.getAtIndex(LONG, base + lane);
          long r = a - b;
          out.setAtIndex(LONG, base + lane, r);
          flags |= (((a ^ b) & (a ^ r)) >>> 63) << lane;
        }
      }
      default -> {
        for (int lane = 0; lane < 64; lane++) {
          long a = left.getAtIndex(LONG, base + lane);
          long b = right.getAtIndex(LONG, base + lane);
          long r = a * b;
          out.setAtIndex(LONG, base + lane, r);
          flags |= (Math.multiplyHigh(a, b) != (r >> 63) ? 1L : 0L) << lane;
        }
      }
    }
    return flags;
  }

  private long doubleWord(int w) {
    int base = w << 6;
    for (int lane = 0; lane < 64; lane++) {
      double a = left.getAtIndex(DOUBLE, base + lane);
      double b = right.getAtIndex(DOUBLE, base + lane);
      double r =
          switch (opCode) {
            case 0 -> a + b;
            case 1 -> a - b;
            default -> a * b;
          };
      out.setAtIndex(DOUBLE, base + lane, r);
    }
    return 0L;
  }

  @Benchmark
  public long vector() {
    boolean all = selection == null;
    long failures = 0;
    for (int w = 0; w < WORDS; w++) {
      long lanes = all ? -1L : selectionWords.getAtIndex(LONG, w);
      long valid = leftValid.getAtIndex(LONG, w) & rightValid.getAtIndex(LONG, w) & lanes;
      long overflow = doubles ? doubleVectorWord(w) : longVectorWord(w);
      failures |= overflow & valid;
      outValid.setAtIndex(LONG, w, valid);
    }
    if (failures != 0) {
      throw new ArithmeticException("overflow");
    }
    return failures;
  }

  /** The flavor the interpreter's dense loops run on whole words ({@code VectorArithmetic}). */
  @Benchmark
  public long shipped() {
    boolean all = selection == null;
    long failures = 0;
    for (int w = 0; w < WORDS; w++) {
      long lanes = all ? -1L : selectionWords.getAtIndex(LONG, w);
      long valid = leftValid.getAtIndex(LONG, w) & rightValid.getAtIndex(LONG, w) & lanes;
      long at = (long) (w << 6) << 3;
      long overflow = 0L;
      if (doubles) {
        switch (opCode) {
          case 0 -> VectorArithmetic.addDoubleWord(left, at, right, at, out, at);
          case 1 -> VectorArithmetic.subtractDoubleWord(left, at, right, at, out, at);
          default -> VectorArithmetic.multiplyDoubleWord(left, at, right, at, out, at);
        }
      } else {
        overflow = VectorArithmetic.int64Word(left, at, right, at, out, at, opCode);
      }
      failures |= overflow & valid;
      outValid.setAtIndex(LONG, w, valid);
    }
    if (failures != 0) {
      throw new ArithmeticException("overflow");
    }
    return failures;
  }

  private long longVectorWord(int w) {
    long flags = 0;
    int step = LONGS.length();
    long base = (long) (w << 6) << 3;
    for (int lane = 0; lane < 64; lane += step) {
      long at = base + ((long) lane << 3);
      LongVector a = LongVector.fromMemorySegment(LONGS, left, at, ByteOrder.LITTLE_ENDIAN);
      LongVector b = LongVector.fromMemorySegment(LONGS, right, at, ByteOrder.LITTLE_ENDIAN);
      VectorMask<Long> overflow;
      LongVector r;
      switch (opCode) {
        case 0 -> {
          r = a.add(b);
          overflow =
              a.lanewise(VectorOperators.XOR, r)
                  .and(b.lanewise(VectorOperators.XOR, r))
                  .compare(VectorOperators.LT, 0L);
        }
        case 1 -> {
          r = a.sub(b);
          overflow =
              a.lanewise(VectorOperators.XOR, b)
                  .and(a.lanewise(VectorOperators.XOR, r))
                  .compare(VectorOperators.LT, 0L);
        }
        default -> {
          r = a.mul(b);
          // Both magnitudes below 2^31 cannot overflow; any other lane is a candidate, which a
          // real kernel would re-check exactly. The data here never has one.
          overflow = a.abs().or(b.abs()).compare(VectorOperators.GE, 1L << 31);
        }
      }
      r.intoMemorySegment(out, at, ByteOrder.LITTLE_ENDIAN);
      flags |= overflow.toLong() << lane;
    }
    return flags;
  }

  private long doubleVectorWord(int w) {
    int step = DOUBLES.length();
    long base = (long) (w << 6) << 3;
    for (int lane = 0; lane < 64; lane += step) {
      long at = base + ((long) lane << 3);
      DoubleVector a = DoubleVector.fromMemorySegment(DOUBLES, left, at, ByteOrder.LITTLE_ENDIAN);
      DoubleVector b = DoubleVector.fromMemorySegment(DOUBLES, right, at, ByteOrder.LITTLE_ENDIAN);
      DoubleVector r =
          switch (opCode) {
            case 0 -> a.add(b);
            case 1 -> a.sub(b);
            default -> a.mul(b);
          };
      r.intoMemorySegment(out, at, ByteOrder.LITTLE_ENDIAN);
    }
    return 0L;
  }
}
