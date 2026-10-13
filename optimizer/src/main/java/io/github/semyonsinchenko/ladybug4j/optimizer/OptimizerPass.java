package io.github.semyonsinchenko.ladybug4j.optimizer;

/**
 * One optimizer rewrite pass over a logical plan.
 *
 * <p>Native counterpart: the pass surface of {@code src/include/optimizer}, one {@code
 * *_optimizer.h} header per pass behind {@code optimizer.h}. Pass behavior is later-stage work;
 * this contract is name-level only.
 *
 * <p>Lifetime: pass configuration is immutable plan/configuration state ({@code IMMUTABLE_PLAN}).
 */
public interface OptimizerPass {}
