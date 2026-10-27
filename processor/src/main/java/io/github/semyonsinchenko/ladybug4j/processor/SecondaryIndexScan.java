package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The located physical contract of a secondary-index node scan: native {@code IndexLookup} over a
 * secondary index ({@code src/processor/operator/index_lookup.cpp}). Implemented by no stage yet;
 * the logical plan validator rejects it before mapping. Until then the mapper rejects a plan
 * containing it with this contract's stable diagnostic, before a snapshot is acquired, a buffer is
 * allocated, or a task is scheduled.
 *
 * <p>Lifetime: no instances; mapping-time diagnostic only.
 */
public final class SecondaryIndexScan {

  private SecondaryIndexScan() {}

  /** The stable unsupported-feature failure, with {@code detail} naming the plan operator. */
  public static UnsupportedFeatureException reject(String detail) {
    return Placeholder.fail(ProcessorContracts.SECONDARY_INDEX_SCAN, detail);
  }
}
