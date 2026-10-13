package io.github.semyonsinchenko.ladybug4j.codegen;

/**
 * Typed, validated intermediate representation of one straight-line evaluator chain inside a single
 * already-mapped physical pipeline.
 *
 * <p>Generated source is produced only from validated stage IR: no user query text, identifiers, or
 * raw addresses are ever interpolated into generated Java. Stage IR is immutable plan-stage state,
 * fixed once built and shared read-only across compilation and execution.
 */
public interface StageIR {}
