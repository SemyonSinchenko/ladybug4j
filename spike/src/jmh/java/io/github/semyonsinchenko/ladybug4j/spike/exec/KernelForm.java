package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * How generated code applies a per-value kernel: {@link #CALL} invokes the static method of {@link
 * Kernels} (and {@link Mem}), the definition form under test; {@link #INLINE} spells the body out
 * in the generated source, the hand-inlined control of kill criterion K6.
 */
public enum KernelForm {
  CALL,
  INLINE
}
