package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

/**
 * A defined generated class and its constructor: what the stage cache holds. It holds no constants,
 * frames, or buffers; an instance bound to one statement's constants is created per prepared
 * statement. The class is a hidden class without a loader of its own, so an evicted factory's class
 * becomes collectable once no statement uses it.
 *
 * @param classBytes the size of the class file in bytes
 * @param renderNanos the bytecode emission time
 * @param compileNanos the constant-pool check, hidden-class definition and audit time
 * @param nodesPerRun the node cap per run of the partition the class was emitted for; a region
 *     binds the class with its partition under this cap
 */
record CompiledStageFactory(
    Class<?> type,
    Constructor<?> constructor,
    int classBytes,
    long renderNanos,
    long compileNanos,
    int nodesPerRun) {

  /** An operator stage instance; operator stages have no constants. */
  CompiledOperatorStage createOperator() {
    try {
      return (CompiledOperatorStage)
          constructor.newInstance(new StageConstants(java.util.List.of()));
    } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException("cannot instantiate generated stage " + type.getName(), e);
    }
  }

  /** A stage instance over {@code constants}. */
  CompiledStage create(StageConstants constants) {
    try {
      return (CompiledStage) constructor.newInstance(constants);
    } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException("cannot instantiate generated stage " + type.getName(), e);
    }
  }
}
