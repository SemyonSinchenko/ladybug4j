package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * The entry point of a generated class: one call per batch. Generated classes hold no state, no
 * buffers, and no ownership; everything arrives in {@link StageArgs}.
 */
public interface FusedStage {
  /** Evaluates the batch, records the first error row per failing node, and returns the count. */
  int run(StageArgs args);
}
