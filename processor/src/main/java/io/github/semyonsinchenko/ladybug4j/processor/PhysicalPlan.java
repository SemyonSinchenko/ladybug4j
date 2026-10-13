package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Physical plan produced by the mapper after optimization.
 *
 * <p>Native counterpart: the physical plan structures of {@code src/include/processor}. The plan is
 * fixed once the mapper has decomposed it; execution never re-plans mid-run.
 *
 * <p>Lifetime: fixed for the execution it drives ({@code IMMUTABLE_PLAN}).
 */
public interface PhysicalPlan {}
