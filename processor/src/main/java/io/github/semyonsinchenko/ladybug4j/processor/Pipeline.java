package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * One pipeline of the decomposed physical plan.
 *
 * <p>Native counterpart: the pipeline surface of {@code src/processor}. Pipeline boundaries are
 * distinct from generated-block boundaries and task boundaries.
 *
 * <p>Lifetime: pipeline structure is fixed in the physical plan ({@code IMMUTABLE_PLAN}); runtime
 * pipeline state lives for one execution and is shared across its workers ({@code
 * EXECUTION_GLOBAL}).
 */
public interface Pipeline {}
