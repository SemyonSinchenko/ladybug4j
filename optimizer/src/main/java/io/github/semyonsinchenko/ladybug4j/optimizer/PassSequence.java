package io.github.semyonsinchenko.ladybug4j.optimizer;

/**
 * The fixed ordered sequence of rewrite passes the optimizer applies to a logical plan.
 *
 * <p>Native counterpart: {@code src/include/optimizer/optimizer.h}, which runs the rewrite passes
 * in a fixed order. The concrete pass order is later-stage work; this contract is name-level only.
 *
 * <p>Lifetime: the ordered pass sequence is immutable optimizer configuration ({@code
 * IMMUTABLE_PLAN}).
 */
public interface PassSequence {}
