package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The located physical contract of a non-regular accumulate: native {@code ResultCollector} for an
 * optional accumulate ({@code src/processor/map/map_accumulate.cpp}). A regular accumulate maps,
 * unflat payloads included (change 115). The mapper rejects a plan containing a non-regular one
 * with this contract's stable diagnostic, before a snapshot is acquired, a buffer is allocated, or
 * a task is scheduled.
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
