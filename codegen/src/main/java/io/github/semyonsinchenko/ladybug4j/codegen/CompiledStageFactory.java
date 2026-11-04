package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

/**
 * A compiled generated class and its constructor: what the stage cache holds. It holds no
 * constants, frames, or buffers; an instance bound to one statement's constants is created per
 * prepared statement. A class defined as a hidden class keeps no loader of its own, so an evicted
 * factory's class becomes collectable once no statement uses it; the loader-per-stage fallback for
 * a compiler output with several classes keeps its loader reachable the same way.
 *
 * @param sourceChars the rendered source length
 * @param renderNanos the rendering time
 * @param compileNanos the Janino compile and load time
 * @param form how the class was defined
 */
record CompiledStageFactory(
    Class<?> type,
    Constructor<?> constructor,
    int sourceChars,
    long renderNanos,
    long compileNanos,
    Form form) {

  /** How a generated class was defined. */
  enum Form {
    /** One class defined through {@code Lookup.defineHiddenClass}, without a loader of its own. */
    HIDDEN,
    /** Several classes loaded by Janino's own class loader, one loader per stage. */
    LOADER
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
