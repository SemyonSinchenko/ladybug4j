package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Maps optimized logical plans to physical plans and pipelines.
 *
 * <p>Native counterpart: the mapper surface of {@code src/processor}. Mapping is a real boundary:
 * no code-generation substitute exists for it, and generated stages appear only inside an already
 * mapped pipeline.
 *
 * <p>Lifetime: the mapping input and its output are fixed once produced ({@code IMMUTABLE_PLAN}).
 */
public interface PhysicalMapper {}
