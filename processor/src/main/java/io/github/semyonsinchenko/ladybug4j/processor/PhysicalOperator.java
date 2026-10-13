package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Root contract of every physical operator.
 *
 * <p>Native counterpart: {@code src/include/processor/operator/physical_operator.h}. Operators own
 * worker-local and shared state explicitly through {@link OperatorLocalState} and {@link
 * OperatorSharedState}; no hidden singletons and no global mutable state.
 *
 * <p>Lifetime: the operator definition is fixed in the physical plan ({@code IMMUTABLE_PLAN}); its
 * runtime state is either worker-local for one task ({@code WORKER_LOCAL}) or execution-shared for
 * one execution ({@code EXECUTION_GLOBAL}).
 */
public interface PhysicalOperator {}
