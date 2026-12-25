package io.github.semyonsinchenko.ladybug4j.processor.accumulate;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.processor.ProcessorContracts;

/**
 * The stable diagnostic of an accumulate the mapper cannot run: one whose payload type has no
 * vector layout. Regular and unmarked optional accumulates map with payloads in any groups (changes
 * 115 and 116) and store factorized tuples when their payloads lie in several groups ({@link
 * FactorizedTable}). The mapper rejects an unsupported payload with this contract's diagnostic
 * before a snapshot is acquired, a buffer is allocated, or a task is scheduled.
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
