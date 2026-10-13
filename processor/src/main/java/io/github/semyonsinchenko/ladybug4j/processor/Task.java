package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * One unit of pipeline execution run by a worker.
 *
 * <p>Native counterpart: the task surface of {@code src/processor}. A task retains every buffer it
 * publishes to another thread before publishing work.
 *
 * <p>Lifetime: task state is owned by one worker for the duration of its task ({@code
 * WORKER_LOCAL}).
 */
public interface Task {}
