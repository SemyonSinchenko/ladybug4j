package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.processor.ProcessorContracts;

/**
 * The physical contract of the hash join: native {@code HashJoinBuild} and {@code HashJoinProbe}
 * ({@code src/processor/operator/hash_join}). Joins on node internal-ID keys, and left, mark and
 * count joins on scalar value keys whose probe and build types are equal, are mapped to {@link
 * HashJoinBuild} and {@link HashJoinProbe} over a {@link HashTable}. A join on a nested or
 * mismatched value key, or a shape native never plans, fails at mapping with this contract's stable
 * diagnostic, before a snapshot is acquired, a buffer is allocated, or a task is scheduled.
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
