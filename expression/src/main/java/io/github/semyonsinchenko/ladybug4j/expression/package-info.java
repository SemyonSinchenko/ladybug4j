/**
 * Scalar vector expression evaluation: the semantic oracle and complete fallback of generated
 * stages.
 *
 * <p>Native counterpart: {@code src/expression_evaluator} and {@code src/include/
 * expression_evaluator} of Ladybug {@code v0.22.1}; the roadmap renames this layer to {@code
 * expression}. Immutable {@link
 * io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription descriptions} are shared by
 * workers; each worker builds its own evaluators with {@link
 * io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators#create}. Literal, reference,
 * and function evaluators are implemented over selected {@code ValueVector} batches; the other
 * native evaluator families are placeholders. Kernels are package-private, one per function family,
 * and dispatch once per batch.
 */
package io.github.semyonsinchenko.ladybug4j.expression;
