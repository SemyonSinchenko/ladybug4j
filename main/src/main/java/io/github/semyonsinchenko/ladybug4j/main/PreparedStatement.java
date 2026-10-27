package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;

/**
 * A prepared read-only statement: its text and its immutable physical plan, executable any number
 * of times through {@link Connection#execute}.
 *
 * <p>Native counterpart: {@code src/include/main/prepared_statement.h}.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}); it holds no execution state.
 */
public final class PreparedStatement {

  private final String query;
  private final PhysicalPlan plan;

  PreparedStatement(String query, PhysicalPlan plan) {
    this.query = query;
    this.plan = plan;
  }

  /** The prepared text. */
  public String query() {
    return query;
  }

  /** The physical plan. */
  public PhysicalPlan plan() {
    return plan;
  }

  /** The physical explanation: pipelines, operators, and generated-block regions. */
  public String explain() {
    return plan.explain();
  }
}
