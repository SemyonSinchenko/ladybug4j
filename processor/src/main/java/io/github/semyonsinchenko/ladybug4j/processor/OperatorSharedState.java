package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Execution-shared operator state.
 *
 * <p>Native counterpart: {@code SharedState} in {@code
 * src/include/processor/operator/physical_operator.h}. Cross-thread publication happens only
 * through scheduler state or queues.
 *
 * <p>Lifetime: lives for one execution and is shared across its workers ({@code EXECUTION_GLOBAL}).
 */
public interface OperatorSharedState {}
