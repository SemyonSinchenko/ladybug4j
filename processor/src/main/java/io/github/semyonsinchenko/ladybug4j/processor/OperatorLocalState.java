package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Worker-local operator state.
 *
 * <p>Native counterpart: {@code LocalState} in {@code
 * src/include/processor/operator/physical_operator.h}. One worker writes an output region at a
 * time.
 *
 * <p>Lifetime: owned by one worker thread for the duration of its task ({@code WORKER_LOCAL}).
 */
public interface OperatorLocalState {}
