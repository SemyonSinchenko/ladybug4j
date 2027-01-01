package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterSignature;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.StageBackend;
import io.github.semyonsinchenko.ladybug4j.processor.result.RetainedChunks;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicateOrders;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A prepared read-only statement: its text, its parsed form, the parameter values it was prepared
 * with, and its newest planned form, executable any number of times through {@link
 * Connection#execute}, also from several connections at once.
 *
 * <p>A planned form is the physical plan and the code generation state of its expression-stage
 * regions for one parameter signature: the parameter names with the types of their values. An
 * execution whose values have the planned signature reuses the form without binding or planning; an
 * execution with another signature takes the database plan cache's form for it or binds and plans
 * again, an execution of a statement whose {@code SKIP}/{@code LIMIT} reads a parameter value
 * always binds and plans again, and either stores its form as the newest (the last writer wins when
 * executions with different signatures run concurrently). A statement prepared without a value for
 * every parameter has no planned form until its first execution with complete values.
 *
 * <p>Native counterpart: {@code src/include/main/prepared_statement.h}. Unlike native, a value an
 * execution omits falls back to the prepare-time value, never to the previous execution's.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}) apart from the newest planned form,
 * which is published atomically; it holds no execution state. A planned form's code generation
 * state counts executions and compiles once, as its mode requires.
 */
public final class PreparedStatement {

  /**
   * One physical plan with its code generation state, for one parameter signature and zone, with
   * the bound statement and the planner statistics it was optimized with, which a plan cache hit
   * re-collects and compares; both {@code null} for a statement over an already mapped plan. {@code
   * adaptive} is the one-row split an execution re-plans at, or {@code null}.
   */
  record Planned(
      ParameterSignature signature,
      boolean valueDependent,
      PhysicalPlan plan,
      StageBackend.Prepared stages,
      String timeZone,
      BoundStatement bound,
      PlannerStatistics statistics,
      AdaptivePlans.Split adaptive) {}

  /** The statements an execution derives from one split: its prefix and its re-planned rest. */
  record Derived(AdaptivePlans.Split split, PreparedStatement prefix, PreparedStatement rest) {}

  private final long statementId;
  private final String query;
  private final RegularQuery parsed;
  private final QueryParameters defaults;
  private final AtomicReference<Planned> newest;
  private final AtomicInteger plannings = new AtomicInteger();
  // Executions so far, and the retained-chunk cache opened at the second one.
  private final AtomicInteger executions = new AtomicInteger();
  private volatile RetainedChunks retained;
  // The statements derived from the newest split; replaced when a re-plan yields another split.
  private final AtomicReference<Derived> derived = new AtomicReference<>();
  // The measured predicate orders of this statement's scans, kept across its executions.
  private final ScanPredicateOrders scanPredicateOrders = new ScanPredicateOrders();

  PreparedStatement(
      long statementId,
      String query,
      RegularQuery parsed,
      QueryParameters defaults,
      Planned planned) {
    this.statementId = statementId;
    this.query = query;
    this.parsed = parsed;
    this.defaults = defaults;
    this.newest = new AtomicReference<>(planned);
    if (planned != null) {
      plannings.incrementAndGet();
    }
  }

  /**
   * The cache this statement's next execution keeps its worker chunks in: null for the first
   * execution, so a statement run once retains nothing; opened from {@code registry} at the second,
   * and again if the registry released it.
   */
  /** The cache this statement's executions retain chunks in, or null before its second one. */
  RetainedChunks retainedCache() {
    return retained;
  }

  /** The measured predicate orders of this statement's scans. */
  ScanPredicateOrders scanPredicateOrders() {
    return scanPredicateOrders;
  }

  RetainedChunks retainedChunks(RetainedChunkRegistry registry) {
    if (executions.incrementAndGet() < 2) {
      return null;
    }
    RetainedChunks cache = retained;
    if (cache != null && !cache.isReleased()) {
      registry.touch(cache);
      return cache;
    }
    synchronized (this) {
      cache = retained;
      if (cache == null || cache.isReleased()) {
        cache = registry.open(statementId);
        retained = cache;
      }
      return cache;
    }
  }

  /** The prepared text. */
  public String query() {
    return query;
  }

  /**
   * The newest physical plan.
   *
   * @throws BinderException with native's missing-parameter message when the statement has not been
   *     planned yet because a parameter had no value
   */
  public PhysicalPlan plan() {
    return planned().plan();
  }

  /**
   * The physical explanation of the newest plan: pipelines, operators, and generated-block regions.
   * It is identical with code generation on or off.
   *
   * @throws BinderException as {@link #plan()} does
   */
  public String explain() {
    return plan().explain();
  }

  /**
   * The code generation report of the newest plan: per pipeline and region, its operators, row
   * domains, vector blocks and scalar islands with their nodes and species, selection handling,
   * materialized values, status or fallback reason, cache status, class size in bytes, and render
   * and compile times on lines of their own starting with {@code time}.
   *
   * @throws BinderException as {@link #plan()} does
   */
  public String explainCodegen() {
    return planned().stages().explain();
  }

  /**
   * Each region's code generation status in the newest plan by its first operator ID: {@code
   * GENERATED}, {@code NOT_COMPILED}, or its fallback reason.
   *
   * @throws BinderException as {@link #plan()} does
   */
  public Map<Integer, String> codegenStatus() {
    return planned().stages().regionStatus();
  }

  /** The database-assigned statement ID that this statement's JFR events carry. */
  long statementId() {
    return statementId;
  }

  /** The parsed statement, or {@code null} for a statement built over an already mapped plan. */
  RegularQuery parsed() {
    return parsed;
  }

  /** The values the statement was prepared with. */
  QueryParameters defaults() {
    return defaults;
  }

  /** The parameter names in source order of first occurrence. */
  List<String> parameterNames() {
    return parsed == null ? List.of() : parsed.parameterNames();
  }

  /** The newest planned form, or {@code null} before the first complete execution. */
  Planned newest() {
    return newest.get();
  }

  /** Publishes {@code planned} as the newest form. */
  void publish(Planned planned) {
    plannings.incrementAndGet();
    newest.set(planned);
  }

  /**
   * The prefix and rest statements of {@code split}, created by {@code create} on first use and
   * kept while the split stays the newest, so their plans and code generation state are reused.
   */
  Derived derived(AdaptivePlans.Split split, java.util.function.Supplier<Derived> create) {
    Derived current = derived.get();
    if (current != null && current.split() == split) {
      return current;
    }
    Derived created = create.get();
    derived.set(created);
    return created;
  }

  /** How many times the statement was bound and planned, for tests of plan reuse. */
  int plannings() {
    return plannings.get();
  }

  private Planned planned() {
    Planned planned = newest.get();
    if (planned == null) {
      // Prepared without every value: no plan yet, so the missing-parameter error is the answer.
      Binder.requireParameterValues(parsed, defaults.toParameterValues());
      throw new IllegalStateException("a statement without a plan has an unbound parameter");
    }
    return planned;
  }

  StageBackend.Prepared stages() {
    return planned().stages();
  }
}
