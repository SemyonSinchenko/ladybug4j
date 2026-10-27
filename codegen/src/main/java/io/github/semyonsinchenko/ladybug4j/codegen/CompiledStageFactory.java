package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

/**
 * A compiled generated class and its constructor: what the stage cache holds. It holds no
 * constants, frames, or buffers; an instance bound to one statement's constants is created per
 * prepared statement. The class keeps its own class loader reachable, so an evicted factory's
 * loader becomes collectable once no statement uses it.
 *
 * @param sourceChars the rendered source length
 * @param renderNanos the rendering time
 * @param compileNanos the Janino compile and load time
 */
record CompiledStageFactory(
    Class<?> type,
    Constructor<?> constructor,
    int sourceChars,
    long renderNanos,
    long compileNanos) {

  /** A stage instance over {@code constants}. */
  CompiledStage create(StageConstants constants) {
    try {
      return (CompiledStage) constructor.newInstance(constants);
    } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException("cannot instantiate generated stage " + type.getName(), e);
    }
  }
}
