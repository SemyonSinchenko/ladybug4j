package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The located physical contract of a relationship-table count: native {@code CountRelTable} ({@code
 * src/processor/operator/scan/count_rel_table.cpp}). Implemented by stage 22. Until then the mapper
 * rejects a plan containing it with this contract's stable diagnostic, before a snapshot is
 * acquired, a buffer is allocated, or a task is scheduled.
 *
 * <p>Lifetime: no instances; mapping-time diagnostic only.
 */
public final class CountRelTable {

  private CountRelTable() {}

  /** The stable unsupported-feature failure, with {@code detail} naming the plan operator. */
  public static UnsupportedFeatureException reject(String detail) {
    return Placeholder.fail(ProcessorContracts.COUNT_REL_TABLE, detail);
  }
}
