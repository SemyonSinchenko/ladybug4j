package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The located physical contract of an accumulate whose payloads include an unflat group, or a
 * non-regular accumulate: native {@code ResultCollector} over a factorized table with unflat
 * columns and its one-row-per-tuple {@code FTableScan} ({@code
 * src/processor/map/map_accumulate.cpp}). Only the probe-to-build SIP of benchmark query 30 needs
 * it, and that plan also needs an intersect, so it is not implemented. The mapper rejects a plan
 * containing it with this contract's stable diagnostic, before a snapshot is acquired, a buffer is
 * allocated, or a task is scheduled.
 *
 * <p>Lifetime: no instances; mapping-time diagnostic only.
 */
public final class FactorizedAccumulate {

  private FactorizedAccumulate() {}

  /** The stable unsupported-feature failure, with {@code detail} naming the plan operator. */
  public static UnsupportedFeatureException reject(String detail) {
    return Placeholder.fail(ProcessorContracts.FACTORIZED_ACCUMULATE, detail);
  }
}
