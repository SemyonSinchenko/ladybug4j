package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.Arena;

/**
 * The execution variants of change 104. Variant 5 of the proposal is {@link #INTERPRETER} and
 * {@link #FUSED} run under {@code -XX:-UseSuperWord}; it is a JVM flag of the session, not code.
 */
public enum Variant {
  /** Variant 1: the tuned vectorized interpreter. */
  INTERPRETER,
  /**
   * Variant 2: one fused plain-Java loop per stage, compiled by javac in memory ({@link
   * SourceCompiler}).
   */
  FUSED,
  /** Variant 3: variant 2 with Vector API blocks where {@link JavaEmitter#vectorizable} holds. */
  FUSED_VECTOR,
  /** Variant 4: variant 2's loop as ClassFile API bytecode in a hidden class. */
  FUSED_CLASSFILE,
  /**
   * Variants 2 and 3 in one class, choosing vector blocks or the scalar loop per batch from the
   * selected fraction: the per-batch switching case of the adaptivity sweeps.
   */
  ADAPTIVE;

  private static int nextClassId;

  /** Whether the variant has its own form for the stage (otherwise it is not measured on it). */
  public boolean supports(Stage stage) {
    return switch (this) {
      case INTERPRETER, FUSED -> true;
      case FUSED_VECTOR, ADAPTIVE -> JavaEmitter.vectorizable(stage);
      case FUSED_CLASSFILE -> stage.driver() == Stage.Driver.ROWS;
    };
  }

  /**
   * Compiles the stage. {@code form} selects the kernel form of the Java-source variants; the
   * bytecode variant always calls the kernels. The interpreter allocates its intermediate vectors
   * in {@code arena}, sized for batches of up to {@code capacity} rows.
   */
  public Evaluator compile(Stage stage, KernelForm form, Arena arena, int capacity) {
    return switch (this) {
      case INTERPRETER -> new Interpreter(stage, form, arena, capacity);
      case FUSED, FUSED_VECTOR, ADAPTIVE -> {
        StagePlan plan = new StagePlan(stage);
        yield new FusedEvaluator(
            plan, compileJava(plan, form, this == FUSED_VECTOR, this == ADAPTIVE));
      }
      case FUSED_CLASSFILE -> {
        StagePlan plan = new StagePlan(stage);
        yield new FusedEvaluator(plan, BytecodeEmitter.define(plan));
      }
    };
  }

  /** Emits and compiles one fused Java class under a fresh name. */
  static FusedStage compileJava(
      StagePlan plan, KernelForm form, boolean vectorBlocks, boolean adaptive) {
    String name = "Fused" + classId();
    return SourceCompiler.compile(name, JavaEmitter.emit(plan, name, form, vectorBlocks, adaptive));
  }

  private static synchronized int classId() {
    return nextClassId++;
  }
}
