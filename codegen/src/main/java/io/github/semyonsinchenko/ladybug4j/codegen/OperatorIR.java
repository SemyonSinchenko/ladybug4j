package io.github.semyonsinchenko.ladybug4j.codegen;

/**
 * The validated description of one class of a generated operator stage (change 136): a key hash
 * ({@link OperatorStageIR}) or an aggregate update ({@link AggregateUpdateIR}). Its canonical text
 * starts the stage cache key.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
sealed interface OperatorIR permits OperatorStageIR, AggregateUpdateIR, TopKIR {

  /** The canonical text the stage cache key starts with. */
  String canonical();
}
