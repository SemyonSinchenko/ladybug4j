package io.github.semyonsinchenko.ladybug4j.codegen;

/**
 * What the {@link CompileService} compiles in the background: an adaptive region, or one class of
 * an adaptive operator stage (change 136). The service deduplicates targets by {@link #key()},
 * calls {@link #emitAndDefine} on a compile thread, and reports the outcome to every target waiting
 * for that key.
 *
 * <p>Lifetime: one prepared statement; thread-safe.
 */
interface CompileTarget {

  /** The stage cache key the target's class is cached under. */
  StageCacheKey key();

  /** The compile thread started the target's request; called under the service lock. */
  void compiling();

  /** Emits and defines the target's class; on a compile thread. */
  StageCompiler.Outcome emitAndDefine(CodegenOptions options);

  /** Publishes a finished compilation, once per request of this target. */
  void finished(StageCompiler.Outcome outcome, long queueWaitNanos, StageCache.Status status);

  /** A rejected request (full queue): the target stays interpreted and may request again later. */
  void rejected();

  /** A cancelled request: the target returns to idle with its measured time kept. */
  void cancelledRequest();

  /** Fills the operator, pipeline and outcome fields of the JFR compile event of its request. */
  void describe(RegionCompileEvent event);
}
