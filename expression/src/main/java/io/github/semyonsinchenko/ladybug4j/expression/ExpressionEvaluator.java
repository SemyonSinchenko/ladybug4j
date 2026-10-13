package io.github.semyonsinchenko.ladybug4j.expression;

/**
 * The scalar/vector evaluator-oracle contract.
 *
 * <p>Native counterpart: {@code src/include/expression_evaluator}. Evaluators are worker-local
 * execution state, owned by one worker thread for the duration of its task. Scalar evaluation is
 * the semantic oracle and complete fallback for every generated operation. Evaluation semantics
 * arrive in later stages, so the contract is a placeholder.
 */
public interface ExpressionEvaluator {}
