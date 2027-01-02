package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Port of the native join-order DP of {@code plan_join_order.cpp} over one query graph: base node
 * and per-direction relationship scans, exact levels up to {@code MAX_LEVEL_TO_PLAN_EXACTLY} by
 * index-nested-loop extension, node-ID hash joins (several keys close a cycle), worst-case optimal
 * intersection, primary-key lookup joins when {@link LookupJoinEstimates} are supplied, and the
 * left-deep approximation above.
 *
 * <p>Native iterates hash containers and keeps plans by cost; Ladybug4j visits subgraphs and
 * neighbours in canonical bitset order and delegates retention to a {@link SubgraphPlanRetention}.
 * A statistics-free retention also seeds the reference plan's steps, which native never offers.
 * Packed extensions are not planned; native disables them by default. Trivial nodes are never
 * joined through their empty scan (see {@link SubqueryGraph}). Two departures let intersections
 * reach wide cyclic queries: each exact level plans its intersections before its inner joins, and
 * an intersection plans the build rooted at its bound node when retention kept only the other scan
 * direction.
 */
public final class JoinOrderEnumerator {

  /** Native {@code MAX_LEVEL_TO_PLAN_EXACTLY}. */
  public static final int MAX_LEVEL_TO_PLAN_EXACTLY = 7;

  /** Native {@code DPLevel::MAX_NUM_SUBGRAPH}, checked with {@code >}. */
  public static final int MAX_NUM_SUBGRAPH = 128;

  /** Native {@code PlannerKnobs::LOOKUP_JOIN_MAX_OUTER_CARDINALITY}, checked with {@code >}. */
  public static final long LOOKUP_JOIN_MAX_OUTER_CARDINALITY = 1024;

  /** Native {@code PlannerKnobs::LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH}, checked with {@code >}. */
  public static final int LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH = 2;

  /**
   * The fewest query variables (nodes plus relationships) a graph needs for the greedy bound: on
   * smaller graphs the greedy pass costs more candidates than the bound saves.
   */
  public static final int GREEDY_BOUND_MIN_VARIABLES = 7;

  private final PlanBuilder builder;
  private final SubqueryGraph.QueryGraphContext context;
  private final SubgraphPlanRetention retention;

  /** {@code null} when no lookup-join candidate is offered. */
  private final LookupJoinEstimates lookupEstimates;

  private final List<TreeMap<SubqueryGraph, RetainedPlans>> levels = new ArrayList<>();

  /**
   * Native {@code SubgraphPlans::maxCost} per subgraph, kept only with {@link #lookupEstimates}:
   * the highest cost of a plan retained under a new factorization key. Native never lowers it when
   * a cheaper plan replaces the costliest one. It gates lookup-join and hash-join candidates.
   */
  private final Map<SubqueryGraph, Long> maxCosts = new HashMap<>();

  private final int[] truncated;

  /** {@link #fingerprint} by plan identity, for this enumeration. */
  private final IdentityHashMap<LogicalOperator, Integer> fingerprints = new IdentityHashMap<>();

  /** Whether a greedy baseline plan bounds the enumeration (see {@link #run}). */
  private final boolean greedyBound;

  /** Whether this enumerator is the greedy pass: it keeps one subgraph per level from 2 on. */
  private final boolean greedy;

  /** Candidates costing more than this are pruned; {@code Long.MAX_VALUE} prunes nothing. */
  private long bound = Long.MAX_VALUE;

  /** Candidate plans built and offered to the DP table, by every pass of this enumeration. */
  private int candidates;

  /** Candidates pruned by the bound, built or skipped before building. */
  private int pruned;

  private JoinOrderEnumerator(
      PlanBuilder builder, SubgraphPlanRetention retention, LookupJoinEstimates lookupEstimates) {
    this(builder, retention, lookupEstimates, false, false);
  }

  private JoinOrderEnumerator(
      PlanBuilder builder,
      SubgraphPlanRetention retention,
      LookupJoinEstimates lookupEstimates,
      boolean greedyBound,
      boolean greedy) {
    this.builder = builder;
    this.context = builder.context();
    this.retention = retention;
    this.lookupEstimates = lookupEstimates;
    this.greedyBound = greedyBound;
    this.greedy = greedy;
    int maxLevel = context.graph().nodes().size() + context.graph().rels().size() + 1;
    for (int i = 0; i <= maxLevel; i++) {
      levels.add(new TreeMap<>());
    }
    this.truncated = new int[maxLevel + 1];
  }

  /**
   * The legal complete plans of every query graph of {@code statement}, in the planning order of
   * {@link Planner#referenceGraphPlans}: single queries, parts, reading clauses, graphs. Each plan
   * covers its graph and applies exactly the conjuncts the reference planner assigns to it.
   *
   * @throws PlannerException with the native message when a graph has no complete plan
   */
  public static List<EnumeratedPlans> enumerate(
      BoundStatement statement, SubgraphPlanRetention retention) {
    return enumerate(statement, retention, null);
  }

  /**
   * {@link #enumerate(BoundStatement, SubgraphPlanRetention)} that also offers the native {@code
   * v0.22.1} primary-key lookup-join candidate of every single-node join, decided by {@code
   * lookupEstimates} ({@code null} offers none).
   */
  public static List<EnumeratedPlans> enumerate(
      BoundStatement statement,
      SubgraphPlanRetention retention,
      LookupJoinEstimates lookupEstimates) {
    return enumerate(statement, retention, lookupEstimates, Set.of());
  }

  /**
   * {@link #enumerate(BoundStatement, SubgraphPlanRetention, LookupJoinEstimates)} with the
   * properties named in {@code withheld} (unique names) left out of every scan: the caller joins
   * them in above the chosen plans.
   */
  public static List<EnumeratedPlans> enumerate(
      BoundStatement statement,
      SubgraphPlanRetention retention,
      LookupJoinEstimates lookupEstimates,
      Set<String> withheld) {
    return enumerate(StatementPlanning.of(statement), retention, lookupEstimates, withheld, false);
  }

  /**
   * {@link #enumerate(BoundStatement, SubgraphPlanRetention, LookupJoinEstimates, Set)} over shared
   * planning inputs; {@code greedyBound} bounds each graph's enumeration by a greedy plan's cost
   * (see {@link #run}).
   */
  public static List<EnumeratedPlans> enumerate(
      StatementPlanning planning,
      SubgraphPlanRetention retention,
      LookupJoinEstimates lookupEstimates,
      Set<String> withheld,
      boolean greedyBound) {
    List<EnumeratedPlans> result = new ArrayList<>();
    for (NormalizedSingleQuery single : planning.query().singleQueries()) {
      Map<String, List<PropertyExpression>> properties =
          withhold(planning.properties(single), withheld);
      for (Planner.MatchPlanning match : planning.plannings(single)) {
        for (PlanBuilder graphBuilder :
            Planner.graphBuilders(match, properties, planning.valueNodes(single))) {
          result.add(
              new JoinOrderEnumerator(graphBuilder, retention, lookupEstimates, greedyBound, false)
                  .run());
        }
      }
    }
    return result;
  }

  /**
   * The legal complete plans of the query graphs of part {@code partIndex} of the first single
   * query of {@code statement}, in planning order. The join-order step enumerates part by part,
   * because a later part's correlated nodes are estimated with domains capped by the plan before
   * them.
   */
  public static List<EnumeratedPlans> enumeratePart(
      BoundStatement statement,
      int partIndex,
      SubgraphPlanRetention retention,
      LookupJoinEstimates lookupEstimates) {
    NormalizedSingleQuery single = Planner.supportedQuery(statement).singleQueries().getFirst();
    Map<String, List<PropertyExpression>> properties = PropertyCollector.collect(single);
    List<EnumeratedPlans> result = new ArrayList<>();
    for (Planner.MatchPlanning match : Planner.matchPlannings(single)) {
      if (match.partIndex() != partIndex) {
        continue;
      }
      for (PlanBuilder graphBuilder :
          Planner.graphBuilders(match, properties, PropertyCollector.valueNodes(single))) {
        result.add(new JoinOrderEnumerator(graphBuilder, retention, lookupEstimates).run());
      }
    }
    return result;
  }

  /**
   * The legal complete plans of the query graphs of match clause {@code clauseIndex} (in planning
   * order) of the first single query of {@code statement}. The join-order step enumerates clause by
   * clause, because a clause's correlated nodes are estimated with domains capped by the plan
   * before it.
   */
  public static List<EnumeratedPlans> enumerateClause(
      BoundStatement statement,
      int clauseIndex,
      SubgraphPlanRetention retention,
      LookupJoinEstimates lookupEstimates) {
    return enumerateClause(statement, clauseIndex, retention, lookupEstimates, Set.of());
  }

  /**
   * {@link #enumerateClause(BoundStatement, int, SubgraphPlanRetention, LookupJoinEstimates)} with
   * the properties named in {@code withheld} left out of every scan.
   */
  public static List<EnumeratedPlans> enumerateClause(
      BoundStatement statement,
      int clauseIndex,
      SubgraphPlanRetention retention,
      LookupJoinEstimates lookupEstimates,
      Set<String> withheld) {
    return enumerateClause(
        StatementPlanning.of(statement), clauseIndex, retention, lookupEstimates, withheld, false);
  }

  /**
   * {@link #enumerateClause(BoundStatement, int, SubgraphPlanRetention, LookupJoinEstimates, Set)}
   * over shared planning inputs; {@code greedyBound} as in {@link #enumerate(StatementPlanning,
   * SubgraphPlanRetention, LookupJoinEstimates, Set, boolean)}.
   */
  public static List<EnumeratedPlans> enumerateClause(
      StatementPlanning planning,
      int clauseIndex,
      SubgraphPlanRetention retention,
      LookupJoinEstimates lookupEstimates,
      Set<String> withheld,
      boolean greedyBound) {
    NormalizedSingleQuery single = planning.first();
    Map<String, List<PropertyExpression>> properties =
        withhold(planning.properties(single), withheld);
    Planner.MatchPlanning match = planning.plannings(single).get(clauseIndex);
    List<EnumeratedPlans> result = new ArrayList<>();
    for (PlanBuilder graphBuilder :
        Planner.graphBuilders(match, properties, planning.valueNodes(single))) {
      result.add(
          new JoinOrderEnumerator(graphBuilder, retention, lookupEstimates, greedyBound, false)
              .run());
    }
    return result;
  }

  private static Map<String, List<PropertyExpression>> withhold(
      Map<String, List<PropertyExpression>> properties, Set<String> withheld) {
    if (withheld.isEmpty()) {
      return properties;
    }
    Map<String, List<PropertyExpression>> result = new LinkedHashMap<>();
    properties.forEach(
        (variable, read) -> {
          List<PropertyExpression> kept = new ArrayList<>();
          for (PropertyExpression property : read) {
            if (!withheld.contains(property.uniqueName())) {
              kept.add(property);
            }
          }
          result.put(variable, List.copyOf(kept));
        });
    return result;
  }

  /**
   * Enumerates the graph. With the greedy bound (a cost model whose plan cost is at least the sum
   * of its children's costs, no recursive relationship, at least {@link
   * #GREEDY_BOUND_MIN_VARIABLES} variables), a greedy pass first plans the graph keeping only the
   * cheapest subgraph of each level; the cheapest cost of its complete plans bounds the exact pass,
   * which drops every candidate costing more and skips building a join whose children already cost
   * more together. The cheapest complete plan costs at most the bound, and so do its subplans, so
   * it is never pruned. A subgraph that lost a candidate to the bound has its maximum-cost gate
   * opened, so the gate rejects no candidate the unbounded gate could pass. A bounded pass that
   * finds no complete plan is rerun without the bound.
   */
  private EnumeratedPlans run() {
    if (!greedy && boundable()) {
      JoinOrderEnumerator baseline =
          new JoinOrderEnumerator(builder, retention, lookupEstimates, false, true);
      long greedyCost = Long.MAX_VALUE;
      try {
        for (LogicalOperator plan : baseline.runLevels().plans()) {
          greedyCost = Math.min(greedyCost, lookupEstimates.cost(plan));
        }
      } catch (PlannerException noPlan) {
        greedyCost = Long.MAX_VALUE;
      }
      bound = greedyCost;
      candidates = baseline.candidates;
      EnumeratedPlans result = null;
      try {
        result = runLevels();
      } catch (PlannerException noPlan) {
        // The bound left no complete plan within the caps; rerun below.
      }
      if (result == null) {
        JoinOrderEnumerator unbounded =
            new JoinOrderEnumerator(builder, retention, lookupEstimates, false, false);
        EnumeratedPlans rerun = unbounded.runLevels();
        result = rerun.withWork(candidates + unbounded.candidates, pruned);
      }
      return result;
    }
    return runLevels();
  }

  /** Whether the greedy bound applies to this graph; see {@link #run}. */
  private boolean boundable() {
    if (!greedyBound
        || lookupEstimates == null
        || context.graph().nodes().size() + context.graph().rels().size()
            < GREEDY_BOUND_MIN_VARIABLES) {
      return false;
    }
    // A recursive probe's cost is not its children's: native prices it by the build side.
    for (RelExpression rel : context.graph().rels()) {
      if (rel.isRecursive()) {
        return false;
      }
    }
    return true;
  }

  /** Whether the children of a join cost more than the bound together. */
  private boolean above(LogicalOperator first, LogicalOperator second) {
    if (bound == Long.MAX_VALUE) {
      return false;
    }
    long sum = lookupEstimates.cost(first) + lookupEstimates.cost(second);
    return sum > bound || sum < 0;
  }

  /**
   * Counts a candidate of {@code subgraph} lost to the bound. Retained, it might have raised the
   * subgraph's maximum cost, so the subgraph's gate is opened instead.
   */
  private void prune(SubqueryGraph subgraph) {
    pruned++;
    maxCosts.put(subgraph, Long.MAX_VALUE);
  }

  /** Whether {@code plan} costs more than the bound. */
  private boolean above(LogicalOperator plan) {
    return bound != Long.MAX_VALUE && lookupEstimates.cost(plan) > bound;
  }

  /**
   * The greedy pass: keeps only the subgraph of {@code level} with the cheapest retained plan, the
   * first such subgraph in subgraph order, or with a tie order the one whose plan it puts first.
   */
  private void keepCheapest(int level) {
    TreeMap<SubqueryGraph, RetainedPlans> entries = levels.get(level);
    Comparator<LogicalOperator> ties = retention.tieOrder().orElse(null);
    SubqueryGraph best = null;
    LogicalOperator bestPlan = null;
    long bestCost = Long.MAX_VALUE;
    for (Map.Entry<SubqueryGraph, RetainedPlans> entry : entries.entrySet()) {
      RetainedPlans retained = entry.getValue();
      for (int i = 0; i < retained.size(); i++) {
        long cost = retained.cost(i);
        LogicalOperator plan = retained.plans().get(i);
        if (best == null
            || cost < bestCost
            || (ties != null && cost == bestCost && ties.compare(plan, bestPlan) < 0)) {
          best = entry.getKey();
          bestPlan = plan;
          bestCost = cost;
        }
      }
    }
    if (best != null) {
      RetainedPlans kept = entries.get(best);
      entries.clear();
      entries.put(best, kept);
    }
  }

  private EnumeratedPlans runLevels() {
    QueryGraph graph = context.graph();
    if (retention.seedsReferencePlan()) {
      // The reference plan's steps are the first canonical plans of the subgraphs they cover.
      QueryGraphPlanner.plan(builder, this::add);
    }
    for (int nodePos = 0; nodePos < graph.nodes().size(); nodePos++) {
      // A correlated optional leg's correlated nodes are bound by one expressions-scan base plan
      // (native planCorrelatedExpressionsScan), never scanned.
      if (!builder.boundByExpressionsScan(graph.nodes().get(nodePos))) {
        add(SubqueryGraph.empty(context).withNode(nodePos), builder.nodeScan(nodePos));
      }
    }
    if (builder.hasCorrelatedBase()) {
      add(builder.correlatedSubgraph(), builder.correlatedBase());
    }
    for (int relPos = 0; relPos < graph.rels().size(); relPos++) {
      for (ExtendDirection direction : builder.relScanDirections(graph.rels().get(relPos))) {
        add(SubqueryGraph.empty(context).withRel(relPos), builder.relScan(relPos, direction));
      }
    }
    int maxLevel = levels.size() - 1;
    for (int level = 2; level < maxLevel; level++) {
      if (level > MAX_LEVEL_TO_PLAN_EXACTLY) {
        planInnerJoin(1, level - 1);
      } else {
        // Native plans each left level's intersections just before its inner joins, so the
        // one-relationship hash joins of a wide query fill the level and every intersection of
        // the level is rejected; intersections go first here.
        for (int leftLevel = 2; leftLevel <= level / 2; leftLevel++) {
          planWorstCaseOptimalJoin(leftLevel, level - leftLevel);
        }
        for (int leftLevel = 1; leftLevel <= level / 2; leftLevel++) {
          planInnerJoin(leftLevel, level - leftLevel);
        }
      }
      if (greedy) {
        keepCheapest(level);
      }
    }
    RetainedPlans complete = new RetainedPlans();
    for (TreeMap<SubqueryGraph, RetainedPlans> level : levels) {
      for (Map.Entry<SubqueryGraph, RetainedPlans> entry : level.entrySet()) {
        if (context.complete(entry.getKey())) {
          for (LogicalOperator plan : entry.getValue().plans()) {
            SubgraphPlanRetention.Candidate candidate =
                new SubgraphPlanRetention.Candidate(plan, plan.hashCode(), 0);
            if (!complete.containsDuplicate(candidate)) {
              PlanValidator.validateGraphPlan(plan, graph, builder.conjuncts());
              complete.add(candidate, 0);
            }
          }
        }
      }
    }
    List<Integer> truncatedPerLevel = new ArrayList<>();
    for (int count : truncated) {
      truncatedPerLevel.add(count);
    }
    if (complete.size() == 0) {
      boolean exceeded = truncatedPerLevel.stream().anyMatch(count -> count > 0);
      throw new PlannerException(
          exceeded
              ? "Runtime exception: Query planning exceeded the join enumeration limits. Try"
                  + " simplifying the MATCH pattern, splitting it into multiple query parts, or"
                  + " using a join hint."
              : "Runtime exception: Unable to construct a complete plan for the query graph.");
    }
    return new EnumeratedPlans(
        graph, complete.plans(), truncatedPerLevel, retainedSubgraphs(), candidates, pruned);
  }

  private List<EnumeratedPlans.RetainedSubgraph> retainedSubgraphs() {
    List<EnumeratedPlans.RetainedSubgraph> result = new ArrayList<>();
    QueryGraph graph = context.graph();
    for (int level = 0; level < levels.size(); level++) {
      for (Map.Entry<SubqueryGraph, RetainedPlans> entry : levels.get(level).entrySet()) {
        SubqueryGraph subgraph = entry.getKey();
        List<String> nodes = new ArrayList<>();
        for (int pos = 0; pos < graph.nodes().size(); pos++) {
          if (subgraph.hasNode(pos)) {
            nodes.add(graph.nodes().get(pos).uniqueName());
          }
        }
        List<String> rels = new ArrayList<>();
        for (int pos = 0; pos < graph.rels().size(); pos++) {
          if (subgraph.hasRel(pos)) {
            rels.add(graph.rels().get(pos).uniqueName());
          }
        }
        result.add(
            new EnumeratedPlans.RetainedSubgraph(level, nodes, rels, entry.getValue().plans()));
      }
    }
    return result;
  }

  // DP table.

  private List<LogicalOperator> plans(SubqueryGraph subgraph) {
    RetainedPlans retained = levels.get(subgraph.level()).get(subgraph);
    return retained == null ? List.of() : retained.plans();
  }

  private boolean full(SubqueryGraph subgraph, LogicalOperatorType rootType) {
    TreeMap<SubqueryGraph, RetainedPlans> level = levels.get(subgraph.level());
    return level.size() > MAX_NUM_SUBGRAPH
        || retention.isFull(level.getOrDefault(subgraph, new RetainedPlans()), rootType);
  }

  /** Native {@code SubPlansTable::addPlan}: a full level rejects even known subgraphs. */
  private void add(SubqueryGraph subgraph, LogicalOperator plan) {
    candidates++;
    if (above(plan)) {
      prune(subgraph);
      return;
    }
    TreeMap<SubqueryGraph, RetainedPlans> level = levels.get(subgraph.level());
    if (level.size() > MAX_NUM_SUBGRAPH) {
      truncated[subgraph.level()]++;
      return;
    }
    RetainedPlans retained = level.computeIfAbsent(subgraph, ignored -> new RetainedPlans());
    SubgraphPlanRetention.Candidate candidate =
        new SubgraphPlanRetention.Candidate(
            plan, fingerprint(plan), factorizationKey(subgraph, plan));
    int size = retained.size();
    if (!retention.offer(retained, candidate)) {
      truncated[subgraph.level()]++;
    } else if (lookupEstimates != null && retained.size() > size) {
      maxCosts.merge(subgraph, lookupEstimates.cost(plan), Math::max);
    }
  }

  /**
   * A structural hash of {@code plan}: its operator type, a few identifying fields, and its
   * children's fingerprints, cached by identity. Candidates share their retained subplans, so a
   * fingerprint costs a constant per new operator instead of a walk over the subtree and its
   * schemas, which the record's {@code hashCode} takes. Equal plans have equal fingerprints;
   * retention confirms a match with structural {@code equals}.
   */
  private int fingerprint(LogicalOperator plan) {
    Integer cached = fingerprints.get(plan);
    if (cached != null) {
      return cached;
    }
    int hash = plan.type().ordinal() * 31 + ownFingerprint(plan);
    for (LogicalOperator child : plan.children()) {
      hash = hash * 31 + fingerprint(child);
    }
    fingerprints.put(plan, hash);
    return hash;
  }

  /** The fields that tell apart operators of one type over equal children. */
  private static int ownFingerprint(LogicalOperator plan) {
    if (plan instanceof LogicalOperator.HashJoin join) {
      return join.joinNodeIds().hashCode() * 31 + join.joinType().ordinal();
    }
    if (plan instanceof LogicalOperator.Extend extend) {
      return (extend.rel().uniqueName().hashCode() * 31 + extend.direction().ordinal()) * 31
          + extend.nbrNode().uniqueName().hashCode();
    }
    if (plan instanceof ScanNodeTable scan) {
      return scan.node().uniqueName().hashCode() * 31 + scan.scanType().ordinal();
    }
    if (plan instanceof LogicalOperator.Intersect intersect) {
      return intersect.intersectNodeId().hashCode();
    }
    return 0;
  }

  /**
   * Native {@code SubgraphPlans::encodePlan}: bit {@code i} is the flatness of the group holding
   * the internal ID of the {@code i}-th selected node, in query-graph order.
   */
  private long factorizationKey(SubqueryGraph subgraph, LogicalOperator plan) {
    long key = 0;
    int bit = 0;
    for (int pos = 0; pos < context.graph().nodes().size(); pos++) {
      if (!subgraph.hasNode(pos)) {
        continue;
      }
      int group = plan.schema().groupPos(context.graph().nodes().get(pos).internalId());
      if (group < 0) {
        throw new PlannerInvariantException("selected node " + pos + " is not bound by its plan");
      }
      if (plan.schema().group(group).flat()) {
        key |= 1L << bit;
      }
      bit++;
    }
    return key;
  }

  private void reject(SubqueryGraph subgraph) {
    truncated[subgraph.level()]++;
  }

  // Inner joins.

  private void planInnerJoin(int leftLevel, int rightLevel) {
    for (SubqueryGraph right : List.copyOf(levels.get(rightLevel).keySet())) {
      for (SubqueryGraph nbr : neighbourSubgraphs(right, leftLevel)) {
        if (plans(nbr).isEmpty()) {
          continue;
        }
        List<Integer> joinNodes = right.connectedNodePositions(nbr);
        if (joinNodes.isEmpty()) {
          continue;
        }
        if (tryIndexNestedLoopJoin(right, nbr, joinNodes)) {
          continue;
        }
        planInnerHashJoin(right, nbr, joinNodes, leftLevel != rightLevel);
      }
    }
  }

  /** Native {@code tryPlanINLJoin}: extend a plan by one relationship from a sequential node. */
  private boolean tryIndexNestedLoopJoin(
      SubqueryGraph subgraph, SubqueryGraph other, List<Integer> joinNodes) {
    if (joinNodes.size() > 1) {
      return false;
    }
    if (!subgraph.isSingleRel() && !other.isSingleRel()) {
      return false;
    }
    if (subgraph.isSingleRel() && !other.isSingleRel()) {
      return tryIndexNestedLoopJoin(other, subgraph, joinNodes);
    }
    int relPos = Long.numberOfTrailingZeros(other.rels());
    RelExpression rel = context.graph().rels().get(relPos);
    NodeExpression bound = context.graph().nodes().get(joinNodes.getFirst());
    NodeExpression nbr = builder.node(OperatorSchemas.otherEndpoint(rel, bound));
    if (!PlanBuilder.canExtendFrom(rel, bound)) {
      return false;
    }
    SubqueryGraph next = subgraph.withRel(relPos);
    List<BoundExpression> predicates = builder.newlyMatched(List.of(subgraph), next);
    boolean applied = false;
    for (LogicalOperator previous : plans(subgraph)) {
      if (!isNodeSequential(previous, bound) || previous.schema().inScope(nbr.internalId())) {
        continue;
      }
      applied = true;
      if (above(previous)) {
        prune(next);
        continue;
      }
      if (full(next, LogicalOperatorType.EXTEND)) {
        reject(next);
        continue;
      }
      add(next, PlanBuilder.filters(builder.extend(previous, rel, bound, nbr), predicates));
    }
    return applied;
  }

  /**
   * Native {@code isNodeSequentialOnPlan}, reached through extensions, flattens, filters, and
   * projections: the node is the root scan, or it is bound by an extension and a filter sits below
   * the outermost extension. Without such a filter an extension chain grows with every hop, so
   * native continues it only through a hash join.
   */
  static boolean isNodeSequential(LogicalOperator plan, NodeExpression node) {
    LogicalOperator current = plan;
    boolean boundByExtend = false;
    boolean sawExtend = false;
    boolean filterInsideChain = false;
    while (true) {
      switch (current) {
        case Extend extend -> {
          boundByExtend |= extend.nbrNode().equals(node);
          sawExtend = true;
          current = extend.child();
        }
        case Flatten flatten -> current = flatten.child();
        case Filter filter -> {
          filterInsideChain |= sawExtend;
          current = filter.child();
        }
        case Projection projection -> current = projection.child();
        case ScanNodeTable scan -> {
          return boundByExtend ? filterInsideChain : scan.node().equals(node);
        }
        case NodeLabelFilter _,
            LogicalOperator.Unwind _,
            Aggregate _,
            Distinct _,
            OrderBy _,
            MultiplicityReducer _,
            Limit _,
            RecursiveExtend _,
            PathPropertyProbe _,
            HashJoin _,
            Intersect _,
            LogicalOperator.Union _,
            CrossProduct _,
            SemiMasker _,
            Accumulate _,
            CountRelTable _,
            CountExtendChain _,
            CountAntiEdgeChain _,
            QueryPrimaryKeyLookup _,
            DummyScan _,
            TableFunctionCall _,
            ExpressionsScan _,
            EmptyResult _ -> {
          return false;
        }
      }
    }
  }

  /**
   * Native {@code planInnerHashJoin}: every probe/build pair, after the lookup-join candidates of
   * both orientations for a single join node. With estimates, a hash join is offered only when its
   * candidate cost is below the subgraph's maximum cost, read once before any candidate.
   */
  private void planInnerHashJoin(
      SubqueryGraph subgraph, SubqueryGraph other, List<Integer> joinNodes, boolean flip) {
    if (trivialNodeScan(subgraph) || trivialNodeScan(other)) {
      return;
    }
    SubqueryGraph next = subgraph.union(other);
    List<PropertyExpression> keys = new ArrayList<>();
    for (int pos : joinNodes) {
      keys.add(context.graph().nodes().get(pos).internalId());
    }
    List<BoundExpression> predicates = builder.newlyMatched(List.of(subgraph, other), next);
    // Native reads the maximum cost once, before any candidate of this pair of subgraphs.
    long maxCost = maxCosts.getOrDefault(next, Long.MAX_VALUE);
    for (LogicalOperator left : plans(subgraph)) {
      for (LogicalOperator right : plans(other)) {
        if (above(left, right)) {
          prune(next);
          continue;
        }
        if (lookupEstimates != null && joinNodes.size() == 1) {
          NodeExpression joinNode = context.graph().nodes().get(joinNodes.getFirst());
          tryLookupJoin(subgraph, left, right, joinNode, predicates, next, maxCost);
          tryLookupJoin(other, right, left, joinNode, predicates, next, maxCost);
        }
        if (belowMaxCost(left, right, keys, maxCost)) {
          addHashJoin(next, left, right, keys, predicates);
        }
        if (flip && belowMaxCost(right, left, keys, maxCost)) {
          addHashJoin(next, right, left, keys, predicates);
        }
      }
    }
  }

  /**
   * Native's strict gate; with a tie order a candidate costing the maximum passes too, so which of
   * two equal candidates is kept does not depend on which was offered first.
   */
  private boolean belowMaxCost(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys, long maxCost) {
    if (lookupEstimates == null) {
      return true;
    }
    long cost = lookupEstimates.hashJoinCandidateCost(probe, build, keys);
    return retention.tieOrder().isPresent() ? cost <= maxCost : cost < maxCost;
  }

  private void addHashJoin(
      SubqueryGraph next,
      LogicalOperator probe,
      LogicalOperator build,
      List<PropertyExpression> keys,
      List<BoundExpression> predicates) {
    for (PropertyExpression key : keys) {
      if (!probe.schema().inScope(key) || !build.schema().inScope(key)) {
        return;
      }
    }
    if (full(next, LogicalOperatorType.HASH_JOIN)) {
      reject(next);
      return;
    }
    LogicalOperator join =
        keys.size() == 2 && !containsRecursiveExtend(probe) && !containsRecursiveExtend(build)
            ? PlanBuilder.closingJoin(probe, build, keys, keys.get(1))
            : PlanBuilder.hashJoin(probe, build, keys, List.of());
    add(next, PlanBuilder.filters(join, predicates));
  }

  /** Offers the lookup join of {@link #lookupJoin} with its newly matched filters. */
  private void tryLookupJoin(
      SubqueryGraph innerGraph,
      LogicalOperator inner,
      LogicalOperator outer,
      NodeExpression joinNode,
      List<BoundExpression> predicates,
      SubqueryGraph next,
      long maxCost) {
    if (!innerGraph.isSingleNode()) {
      return;
    }
    QueryPrimaryKeyLookup lookup = lookupJoin(inner, outer, joinNode, lookupEstimates, maxCost);
    if (lookup == null) {
      return;
    }
    if (full(next, LogicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP)) {
      reject(next);
      return;
    }
    add(next, PlanBuilder.filters(lookup, predicates));
  }

  /**
   * Native {@code tryPlanLookupJoin} for the plan {@code inner} of a single-node subgraph: the
   * per-row lookup of {@code joinNode} over {@code outer}, flattened to one probe per row, or
   * {@code null} when a native condition fails. Native's "the table has a primary-key index" holds
   * for every node table, whatever index mode Ladybug4j would use; the lookup never probes the
   * index, it resolves the internal ID directly to its offset.
   */
  static QueryPrimaryKeyLookup lookupJoin(
      LogicalOperator inner,
      LogicalOperator outer,
      NodeExpression joinNode,
      LookupJoinEstimates estimates,
      long maxCost) {
    // Native getBareSingleNodeScan: a leaf SCAN of the join node's single table, no filter above.
    if (!(inner instanceof ScanNodeTable scan)
        || scan.scanType() != ScanNodeTableType.SCAN
        || !scan.node().internalId().uniqueName().equals(joinNode.internalId().uniqueName())
        || scan.tableIds().size() != 1
        || joinNode.entries().size() != 1) {
      return null;
    }
    long tableId = scan.tableIds().getFirst();
    if (tableId != joinNode.entries().getFirst().oid().value()) {
      return null;
    }
    if (estimates.cardinality(outer) > LOOKUP_JOIN_MAX_OUTER_CARDINALITY) {
      return null;
    }
    PropertyExpression key = joinNode.internalId();
    if (!outer.schema().evaluable(key)) {
      return null;
    }
    // Native appendFlattens visits an unordered set; Ladybug4j flattens in ascending group order.
    LogicalOperator flat = FlattenRules.flattens(outer, outer.schema().groupsInScope());
    long probes = estimates.cardinality(flat);
    if (probes > LOOKUP_JOIN_MAX_OUTER_CARDINALITY) {
      return null;
    }
    List<PropertyExpression> properties = new ArrayList<>();
    for (PropertyExpression property : scan.properties()) {
      if (!flat.schema().inScope(property)) {
        properties.add(property);
      }
    }
    if (properties.isEmpty()) {
      return null;
    }
    for (PropertyExpression property : properties) {
      if (!property.existsIn(tableId)) {
        return null;
      }
      // The lookup join copies flat values only; a nested property keeps the hash join.
      if (property.type().extraTypeInfo()
          != io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.None.NONE) {
        return null;
      }
    }
    LookupOuterAnalysis analysis = new LookupOuterAnalysis();
    analyzeLookupOuter(flat, 0, analysis, estimates);
    if (!analysis.trusted || analysis.maxExtendDepth > LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH) {
      return null;
    }
    if (!((double) probes * analysis.uncertainty < (double) estimates.cardinality(inner))) {
      return null;
    }
    // Native CostModel::computeLookupJoinCost: the outer cost plus the probes.
    long outerCost = estimates.cost(outer);
    long cost = outerCost > Long.MAX_VALUE - probes ? Long.MAX_VALUE : outerCost + probes;
    if (cost >= maxCost) {
      return null;
    }
    return new QueryPrimaryKeyLookup(joinNode, tableId, properties, flat);
  }

  /** Native {@code LookupOuterAnalysis}, mutable during one walk. */
  private static final class LookupOuterAnalysis {
    boolean trusted = true;
    double uncertainty = 1.0;
    int maxExtendDepth;
  }

  /**
   * Native {@code analyzeLookupOuterPlan}: only operators with well-modeled cardinalities, inner
   * hash joins, and extensions with degree statistics are trusted; each extension multiplies the
   * uncertainty by its fan-out ratio, and the depth counts extensions along one path.
   */
  private static void analyzeLookupOuter(
      LogicalOperator operator,
      int extendDepth,
      LookupOuterAnalysis analysis,
      LookupJoinEstimates estimates) {
    if (!analysis.trusted) {
      return;
    }
    int depth = extendDepth;
    switch (operator) {
      case Extend extend -> {
        analysis.maxExtendDepth = Math.max(analysis.maxExtendDepth, depth + 1);
        OptionalDouble factor = estimates.extendFanoutUncertainty(extend);
        if (factor.isEmpty()) {
          analysis.trusted = false;
          return;
        }
        analysis.uncertainty *= factor.getAsDouble();
        depth++;
      }
      case HashJoin join -> {
        if (join.joinType() != JoinType.INNER) {
          analysis.trusted = false;
          return;
        }
      }
      case QueryPrimaryKeyLookup _,
          ScanNodeTable _,
          Filter _,
          Projection _,
          Flatten _,
          OrderBy _,
          Limit _,
          LogicalOperator.Union _,
          CrossProduct _,
          NodeLabelFilter _ -> {}
      case RecursiveExtend _,
          LogicalOperator.Unwind _,
          PathPropertyProbe _,
          Aggregate _,
          Distinct _,
          MultiplicityReducer _,
          Intersect _,
          SemiMasker _,
          Accumulate _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ -> {
        analysis.trusted = false;
        return;
      }
    }
    for (LogicalOperator child : operator.children()) {
      analyzeLookupOuter(child, depth, analysis, estimates);
    }
  }

  /** Whether the subtree holds a recursive extend, which never joins an intersection or lookup. */
  private static boolean containsRecursiveExtend(LogicalOperator operator) {
    if (operator instanceof RecursiveExtend) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (containsRecursiveExtend(child)) {
        return true;
      }
    }
    return false;
  }

  private boolean trivialNodeScan(SubqueryGraph subgraph) {
    return subgraph.isSingleNode() && context.trivial(Long.numberOfTrailingZeros(subgraph.nodes()));
  }

  // Worst-case optimal joins.

  /** Native {@code planWCOJoin(leftLevel, rightLevel)}. */
  private void planWorstCaseOptimalJoin(int leftLevel, int rightLevel) {
    QueryGraph graph = context.graph();
    for (SubqueryGraph right : List.copyOf(levels.get(rightLevel).keySet())) {
      TreeMap<Integer, List<RelExpression>> candidates = new TreeMap<>();
      // Native v0.22.1 counts endpoints of the subgraph's selected rels as connected nodes.
      long connected = right.allNodes();
      for (int relPos : relNeighbourPositions(right)) {
        RelExpression rel = graph.rels().get(relPos);
        if (rel.isRecursive()) {
          // A recursive relationship is only a relationship scan or an INL extension.
          continue;
        }
        int src = context.nodePos(rel.srcNodeName());
        int dst = context.nodePos(rel.dstNodeName());
        boolean srcConnected = (connected & (1L << src)) != 0;
        boolean dstConnected = (connected & (1L << dst)) != 0;
        if (srcConnected && dstConnected) {
          continue; // A closing rel is handled by the inner join.
        }
        int intersectPos = srcConnected ? dst : src;
        candidates.computeIfAbsent(intersectPos, ignored -> new ArrayList<>()).add(rel);
      }
      for (Map.Entry<Integer, List<RelExpression>> entry : candidates.entrySet()) {
        if (entry.getValue().size() == leftLevel) {
          planWorstCaseOptimalJoin(right, entry.getValue(), graph.nodes().get(entry.getKey()));
        }
      }
    }
  }

  private void planWorstCaseOptimalJoin(
      SubqueryGraph subgraph, List<RelExpression> rels, NodeExpression intersectNode) {
    SubqueryGraph next = subgraph;
    List<SubqueryGraph> previous = new ArrayList<>(List.of(subgraph));
    List<PropertyExpression> boundNodeIds = new ArrayList<>();
    List<LogicalOperator> relPlans = new ArrayList<>();
    for (RelExpression rel : rels) {
      NodeExpression bound =
          builder.node(
              rel.srcNodeName().equals(intersectNode.uniqueName())
                  ? rel.dstNodeName()
                  : rel.srcNodeName());
      if (!PlanBuilder.canExtendFrom(rel, bound)) {
        return;
      }
      int relPos = context.relPos(rel.uniqueName());
      SubqueryGraph relGraph = SubqueryGraph.empty(context).withRel(relPos);
      // Native lists the probe subgraph again here; the rel subgraph is the previous match of the
      // rel's own filters, which its build plan already applies.
      previous.add(relGraph);
      next = next.withRel(relPos);
      LogicalOperator relPlan = null;
      for (LogicalOperator candidate : plans(relGraph)) {
        if (isNodeSequential(candidate, bound)
            && PlanBuilder.rootScan(candidate) != null
            && PlanBuilder.rootScan(candidate).node().equals(bound)) {
          relPlan = candidate;
          break;
        }
      }
      if (relPlan == null) {
        // A one-relationship subgraph selects no node, so its retention keeps only the cheaper
        // scan direction (native encodePlan does the same); the build rooted at the bound node is
        // planned here instead of giving up the intersection.
        ExtendDirection storage =
            rel.srcNodeName().equals(bound.uniqueName())
                ? ExtendDirection.FWD
                : ExtendDirection.BWD;
        if (!builder.relScanDirections(rel).contains(storage)) {
          return;
        }
        relPlan = builder.relScan(relPos, storage);
      }
      boundNodeIds.add(bound.internalId());
      relPlans.add(relPlan);
    }
    List<BoundExpression> predicates = builder.newlyMatched(previous, next);
    for (LogicalOperator left : plans(subgraph)) {
      if (left.schema().inScope(intersectNode.internalId())) {
        continue;
      }
      boolean keysBound = true;
      for (PropertyExpression key : boundNodeIds) {
        keysBound &= left.schema().inScope(key);
      }
      if (!keysBound) {
        continue;
      }
      if (full(next, LogicalOperatorType.INTERSECT)) {
        reject(next);
        continue;
      }
      LogicalOperator plan =
          PlanBuilder.intersect(left, relPlans, intersectNode.internalId(), boundNodeIds);
      add(next, PlanBuilder.filters(plan, predicates));
    }
  }

  // Neighbourhoods (native SubqueryGraph::getNbrSubgraphs and helpers), in canonical order.

  private SortedSet<SubqueryGraph> neighbourSubgraphs(SubqueryGraph subgraph, int size) {
    SortedSet<SubqueryGraph> result = new TreeSet<>();
    for (int pos : nodeNeighbourPositions(subgraph)) {
      result.add(SubqueryGraph.empty(context).withNode(pos));
    }
    for (int pos : relNeighbourPositions(subgraph)) {
      result.add(SubqueryGraph.empty(context).withRel(pos));
    }
    for (int i = 1; i < size; i++) {
      SortedSet<SubqueryGraph> grown = new TreeSet<>();
      for (SubqueryGraph prev : result) {
        for (int pos : nodeNeighbourPositions(prev)) {
          if (!subgraph.hasNode(pos)) {
            grown.add(prev.withNode(pos));
          }
        }
        for (int pos : relNeighbourPositions(prev)) {
          if (!subgraph.hasRel(pos)) {
            grown.add(prev.withRel(pos));
          }
        }
      }
      result = grown;
    }
    return result;
  }

  /** Native {@code getNodeNbrPositions}: endpoints of selected rels not selected as nodes. */
  private SortedSet<Integer> nodeNeighbourPositions(SubqueryGraph subgraph) {
    SortedSet<Integer> result = new TreeSet<>();
    List<RelExpression> rels = context.graph().rels();
    for (int relPos = 0; relPos < rels.size(); relPos++) {
      if (!subgraph.hasRel(relPos)) {
        continue;
      }
      int src = context.nodePos(rels.get(relPos).srcNodeName());
      int dst = context.nodePos(rels.get(relPos).dstNodeName());
      if (!subgraph.hasNode(src)) {
        result.add(src);
      }
      if (!subgraph.hasNode(dst)) {
        result.add(dst);
      }
    }
    return result;
  }

  /** Native {@code getRelNbrPositions}: unselected rels touching a selected or implied node. */
  private SortedSet<Integer> relNeighbourPositions(SubqueryGraph subgraph) {
    SortedSet<Integer> result = new TreeSet<>();
    long nodes = subgraph.allNodes();
    List<RelExpression> rels = context.graph().rels();
    for (int relPos = 0; relPos < rels.size(); relPos++) {
      if (subgraph.hasRel(relPos)) {
        continue;
      }
      int src = context.nodePos(rels.get(relPos).srcNodeName());
      int dst = context.nodePos(rels.get(relPos).dstNodeName());
      if ((nodes & (1L << src)) != 0 || (nodes & (1L << dst)) != 0) {
        result.add(relPos);
      }
    }
    return result;
  }
}
