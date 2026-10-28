package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import java.util.Map;

/**
 * A prepared read-only statement: its text, its immutable physical plan, and the code generation
 * state of its expression-stage regions, executable any number of times through {@link
 * Connection#execute}, also from several connections at once.
 *
 * <p>Native counterpart: {@code src/include/main/prepared_statement.h}.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}); it holds no execution state. Its code
 * generation state counts executions and compiles once, as its mode requires.
 */
public final class PreparedStatement {

  private final long statementId;
  private final String query;
  private final PhysicalPlan plan;
  private final StatementStages stages;

  PreparedStatement(long statementId, String query, PhysicalPlan plan, StatementStages stages) {
    this.statementId = statementId;
    this.query = query;
    this.plan = plan;
    this.stages = stages;
  }

  /** The prepared text. */
  public String query() {
    return query;
  }

  /** The physical plan. */
  public PhysicalPlan plan() {
    return plan;
  }

  /**
   * The physical explanation: pipelines, operators, and generated-block regions. It is identical
   * with code generation on or off.
   */
  public String explain() {
    return plan.explain();
  }

  /**
   * The code generation report: per pipeline and region, its operators, row domains, vector blocks
   * and scalar islands with their nodes and species, string paths, selection handling, materialized
   * values, status or fallback reason, cache status, source size, and render and compile times on
   * lines of their own starting with {@code time}.
   */
  public String explainCodegen() {
    return stages.explain();
  }

  /**
   * Each region's code generation status by its first operator ID: {@code GENERATED}, {@code
   * NOT_COMPILED}, or its fallback reason.
   */
  public Map<Integer, String> codegenStatus() {
    return stages.regionStatus();
  }

  /** The database-assigned statement ID that this statement's JFR events carry. */
  long statementId() {
    return statementId;
  }

  StatementStages stages() {
    return stages;
  }
}
