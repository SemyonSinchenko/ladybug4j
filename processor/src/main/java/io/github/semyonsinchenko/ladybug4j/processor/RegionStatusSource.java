package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * The live code generation state of one region as production ends, read by {@link ExecutionContext}
 * to overwrite the execution-start snapshot of {@link StageBindings#reports()}. A code generation
 * backend implements it per region and publishes it through {@link StageBindings#live()}; the
 * processor never depends on the backend.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: one region of one prepared statement ({@code IMMUTABLE_PLAN}); read without
 * synchronization once production ended.
 */
public interface RegionStatusSource {

  /** The region's current status: a compilation mode state name or a fallback reason. */
  String status();

  /** The nanoseconds the last compilation of the region took; zero before one finished. */
  long compileNanos();

  /** The nanoseconds the last compilation of the region waited in its queue; zero if none did. */
  long queueWaitNanos();
}
