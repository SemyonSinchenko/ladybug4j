package io.github.semyonsinchenko.ladybug4j.planner;

/**
 * Logical operator root: one node of the operator tree a logical plan is built from.
 *
 * <p>Native counterpart: {@code src/include/planner/operator/logical_operator.h} and its {@code
 * logical_*} subclasses. Operator semantics are later-stage work; this contract is name-level only.
 *
 * <p>Lifetime: a logical operator is immutable plan state once its plan is produced ({@code
 * IMMUTABLE_PLAN}).
 */
public interface LogicalOperator {}
