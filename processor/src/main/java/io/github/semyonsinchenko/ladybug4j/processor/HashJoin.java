package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The located physical contract of an ID-keyed hash join: native {@code HashJoinBuild} and {@code
 * HashJoinProbe} ({@code src/processor/operator/hash_join}). Implemented by stage 20. Until then
 * the mapper rejects a plan containing it with this contract's stable diagnostic, before a snapshot
 * is acquired, a buffer is allocated, or a task is scheduled.
 *
 * <p>Lifetime: no instances; mapping-time diagnostic only.
 */
public final class HashJoin {

  private HashJoin() {}

  /** The stable unsupported-feature failure, with {@code detail} naming the plan operator. */
  public static UnsupportedFeatureException reject(String detail) {
    return Placeholder.fail(ProcessorContracts.HASH_JOIN, detail);
  }
}
