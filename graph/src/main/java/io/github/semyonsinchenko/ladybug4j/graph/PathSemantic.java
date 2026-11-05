package io.github.semyonsinchenko.ladybug4j.graph;

/**
 * The variable-length path semantic applied while a path is enumerated. Immutable plan metadata
 * ({@code IMMUTABLE_PLAN}).
 */
public enum PathSemantic {
  WALK,
  TRAIL,
  ACYCLIC
}
