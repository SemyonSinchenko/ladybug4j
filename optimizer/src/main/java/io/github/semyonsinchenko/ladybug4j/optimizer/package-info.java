/**
 * The graph-aware optimizer (stage 17): cost-based join order from a statistics snapshot with the
 * native estimator and cost model, then the native rewrite passes in native order over immutable
 * plans: pushdown, factorization, SIP, top-k, and the direct relationship count, with a Ladybug4j
 * existence rewrite.
 *
 * <p>Native counterpart: {@code src/optimizer}, {@code src/include/optimizer}, and the estimator
 * and cost model of {@code src/planner/join_order} of Ladybug {@code v0.22.1}.
 */
package io.github.semyonsinchenko.ladybug4j.optimizer;
