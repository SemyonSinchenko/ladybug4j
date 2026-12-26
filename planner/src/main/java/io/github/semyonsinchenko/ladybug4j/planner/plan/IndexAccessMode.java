package io.github.semyonsinchenko.ladybug4j.planner.plan;

/**
 * The index a chosen primary-key scan was costed with: the native on-disk index, or the rebuilt
 * {@code I0} index. Planner-local because the planner cannot see storage; the physical mapper must
 * confirm that storage offers the recorded mode.
 */
public enum IndexAccessMode {
  NATIVE,
  REBUILT
}
