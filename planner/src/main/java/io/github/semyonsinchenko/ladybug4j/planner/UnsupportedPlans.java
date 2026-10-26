package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * Natively plannable constructs the read-only planner does not plan yet: optional match, recursive
 * and shortest paths, subqueries, multi-part queries, {@code UNWIND}, {@code UNION}, table
 * functions, DDL, and writes; and representable plan kinds no stage executes yet: non-inner joins,
 * optional accumulates, path and node-ID-list mask keys, recursive and GDS mask targets, forced
 * build-to-probe SIP, and secondary index scans. {@link #reject(String)} raises the stable
 * diagnostic, naming the construct, before any plan is produced or accepted.
 */
public final class UnsupportedPlans {

  private UnsupportedPlans() {}

  /** Throws the stable diagnostic for {@code construct}; never returns. */
  public static UnsupportedFeatureException reject(String construct) {
    throw Placeholder.fail(PlannerContracts.UNSUPPORTED_PLANS, construct);
  }
}
