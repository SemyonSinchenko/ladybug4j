package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;

/**
 * One aggregate of an aggregate sink as a generated update stage sees it (change 136): its kind,
 * the value type it reads, where its state columns sit in an entry, and whether it is {@code
 * DISTINCT}, which the update skips because the distinct tables apply it at the merge.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 *
 * @param kind the aggregate function
 * @param valueType the value type {@code SUM}, {@code AVG}, {@code MIN} and {@code MAX} read, null
 *     for {@code COUNT_STAR} and {@code COUNT}
 * @param first the state bytes of an entry before the first state column
 * @param second the state bytes before the second state column, or -1 when there is none
 * @param distinct whether the aggregate is {@code DISTINCT}
 */
public record AggregateStep(
    AggregateKind kind, KeyType valueType, int first, int second, boolean distinct) {}
