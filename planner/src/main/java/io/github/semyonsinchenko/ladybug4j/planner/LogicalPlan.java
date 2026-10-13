package io.github.semyonsinchenko.ladybug4j.planner;

/**
 * Logical plan root: the operator tree produced for one bound statement before optimization.
 *
 * <p>Native counterpart: {@code src/include/planner/operator/logical_plan.h}. Plan construction and
 * join-order enumeration are later-stage work; this contract is name-level only.
 *
 * <p>Lifetime: a logical plan is immutable plan state once produced ({@code IMMUTABLE_PLAN}).
 */
public interface LogicalPlan {}
