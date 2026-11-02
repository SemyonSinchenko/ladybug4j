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
 * Cold path, part 1: generation and compile cost of one stage per backend, from the typed stage to
 * a usable evaluator (analysis, emission, Janino or ClassFile compilation, class definition, and
 * instantiation). Every invocation defines a new class; Janino classes go into their own loader and
 * hidden classes are unloadable, so steady state includes reclaiming them. The interpreter has no
 * per-query compile step and is not a backend here.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(jvmArgsAppend = {"--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED"})
public class CompileBenchmark {
  @Param({"filter:DOUBLE:d4:s10:n0:all:cache:e0"})
  public String cell;

  @Param({"FUSED", "FUSED_VECTOR", "FUSED_CLASSFILE"})
  public Variant variant;

  private Arena arena;
  private Stage stage;

  @Setup(Level.Trial)
  public void setUp() {
    arena = Arena.ofShared();
    stage = Grid.build(cell, arena, 1L << 20, 0, Grid.BATCH_ROWS).stage();
    if (variant == Variant.INTERPRETER || !variant.supports(stage)) {
      throw new IllegalArgumentException(variant + " is not a compile backend for " + cell);
    }
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    arena.close();
  }

  @Benchmark
  public Evaluator compile() {
    return variant.compile(stage, KernelForm.CALL, arena, Grid.BATCH_ROWS);
  }
}
