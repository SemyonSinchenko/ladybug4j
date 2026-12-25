package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStage;

/**
 * The generated stages of one hash or simple aggregate sink: the hashing of its group keys and of
 * each {@code DISTINCT} aggregate's argument. A part without a generated form is {@code null}, and
 * the sink runs that part interpreted.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), as {@link OperatorStage}; closing it closes its
 * parts. Its factory is immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public interface AggregateStage extends OperatorStage {

  /** The group key hashing, or {@code null} for a sink without group keys or a nested key. */
  KeyHashStage groupKeys();

  /**
   * The argument hashing of {@code DISTINCT} aggregate {@code aggregate}, by its position among the
   * sink's aggregates, or {@code null} for an aggregate that is not {@code DISTINCT} or whose
   * argument is nested.
   */
  KeyHashStage distinctArgument(int aggregate);

  /**
   * Applies every non-{@code DISTINCT} aggregate to the {@code count} tuples whose state {@code
   * entries} points at, as the interpreted updates do, and returns {@code true}; or returns {@code
   * false}, touching nothing, when the stage has no generated update, and the sink updates
   * interpreted. Aggregate {@code a} reads {@code arguments[a]} ({@code null} for {@code
   * COUNT_STAR}) and weighs each tuple by {@code multiplicities[a]}. When {@code perTuple[a]} is
   * false it reads tuple {@code t}'s row {@code positions[a][t]}; when true its argument is a
   * factorized group outside the key group, and every tuple reduces the group's {@code selected[a]}
   * selected rows {@code positions[a][0, selected[a])}. Every position array is non-decreasing, as
   * selections are, so its last row is its largest.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException with
   *     the overflow the interpreted updates report for the batch
   */
  boolean update(
      AggregateEntries entries,
      int count,
      VectorView[] arguments,
      int[][] positions,
      boolean[] perTuple,
      int[] selected,
      long[] multiplicities);

  /**
   * Whether the sink verifies the generated update (verification mode): it runs the generated
   * update and the interpreted one from the same state on every batch, keeps the interpreted
   * result, and fails at the first difference.
   */
  default boolean verifies() {
    return false;
  }

  /** The verification failure naming this sink, with {@code detail}; on the failure path. */
  default RuntimeException verificationFailure(String detail) {
    return new IllegalStateException(detail);
  }
}
