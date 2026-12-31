package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.CountChainHop;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The two count-chain rewrites of native {@code CountRelTableOptimizer} ({@code
 * count_rel_table_optimizer.cpp}, {@code tryRewriteExtendChainCount} and {@code
 * tryRewriteAntiEdgeChainCount}) over a keyless non-distinct {@code COUNT(*)} aggregate's input.
 * Each returns the rewritten leaf or the condition that declined it.
 *
 * <p>Four native behaviours are corrected in the anti-edge match: it reads the pattern's edges
 * rather than one join-tree shape, so the rewrite holds in any join order; {@code n2} is the mark
 * key the suffix starts from rather than the second mark key; every direction is read relative to a
 * named node; and an internal-ID inequality between {@code n0} and {@code n2} is required, since
 * the operator always subtracts the {@code n0 = n2} tuples.
 */
final class CountChains {

  private CountChains() {}

  /** A rewritten leaf, or the reason the rewrite declined. */
  record Match(LogicalOperator rewritten, String declined) {

    static Match of(LogicalOperator rewritten) {
      return new Match(rewritten, null);
    }

    static Match decline(String reason) {
      return new Match(null, reason);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Extend chain.

  /**
   * Native {@code tryRewriteExtendChainCount}, which Ladybug4j extends to a chain under filters
   * that are all {@code NOT_EQUALS} of the internal IDs of the same two nodes of one table: an end
   * node and the node two or three hops from it. The count then subtracts the paths whose two nodes
   * are the same row instead of enumerating rows to filter them.
   */
  static Match extendChain(LogicalOperator input, AggregateFunctionExpression count) {
    List<Extend> extensions = new ArrayList<>();
    List<Filter> filters = new ArrayList<>();
    String declined = collect(input, extensions, null, filters);
    if (declined != null) {
      return Match.decline(declined);
    }
    if (extensions.size() < 2) {
      return Match.decline("the input holds fewer than two extensions");
    }
    Path path = path(extensions, null);
    if (path.declined() != null) {
      return Match.decline(path.declined());
    }
    BoundExpression inequality = filters.isEmpty() ? null : filters.getFirst().predicate();
    String a = null;
    String b = null;
    if (inequality != null) {
      PropertyExpression[] ids = internalIdInequality(inequality);
      a = ids[0].variableUniqueName();
      b = ids[1].variableUniqueName();
      for (Filter filter : filters) {
        PropertyExpression[] other = internalIdInequality(filter.predicate());
        String c = other[0].variableUniqueName();
        String d = other[1].variableUniqueName();
        if (!(c.equals(a) && d.equals(b)) && !(c.equals(b) && d.equals(a))) {
          return Match.decline(
              "the filters "
                  + inequality.render()
                  + " and "
                  + filter.predicate().render()
                  + " differ");
        }
      }
    }
    // Native walks from the end the inequality names (from either end without one); the other end
    // is tried when that walk reads a direction the relationship does not store.
    String first = path.nodes().getFirst().uniqueName();
    String last = path.nodes().getLast().uniqueName();
    boolean lastFirst = inequality != null && (last.equals(a) || last.equals(b));
    // A structural decline does not depend on the end walked from; only the first walk reports it.
    Match unstored = null;
    for (String start : lastFirst ? List.of(last, first) : List.of(first, last)) {
      Path walk = path(extensions, start);
      if (walk.declined() != null) {
        return Match.decline(walk.declined());
      }
      Match match =
          inequality == null
              ? Match.of(new CountExtendChain(walk.hops(), walk.rels(), walk.nodes(), count))
              : unequalEnds(walk, inequality, a, b, count);
      if (match.rewritten() == null) {
        if (unstored == null) {
          return match;
        }
        continue;
      }
      String reason = unstoredHop(walk.hops(), walk.rels());
      if (reason == null) {
        return match;
      }
      unstored = unstored == null ? Match.decline(reason) : unstored;
    }
    return unstored;
  }

  /**
   * The chain walked by {@code path} with the internal-ID inequality of {@code a} and {@code b}:
   * one of them is the walk's first node and the other sits two or three hops from it, in the same
   * table. The count then subtracts the paths whose two nodes are the same row.
   */
  private static Match unequalEnds(
      Path path,
      BoundExpression inequality,
      String a,
      String b,
      AggregateFunctionExpression count) {
    String first = path.nodes().getFirst().uniqueName();
    if (!first.equals(a) && !first.equals(b)) {
      return Match.decline("the filter " + inequality.render() + " names no end of the chain");
    }
    String other = first.equals(a) ? b : a;
    int span = -1;
    for (int k = 1; k < path.nodes().size(); k++) {
      if (path.nodes().get(k).uniqueName().equals(other)) {
        span = k;
      }
    }
    if (span != 2 && span != 3) {
      return Match.decline(
          "the filter " + inequality.render() + " is not between nodes two or three hops apart");
    }
    if (path.hops().getFirst().fromTableId() != path.hops().get(span - 1).toTableId()) {
      return Match.decline("the filter " + inequality.render() + " compares different tables");
    }
    return Match.of(
        new CountExtendChain(path.hops(), path.rels(), path.nodes(), List.of(inequality), count));
  }

  /**
   * The keyless {@code COUNT(*)} over a tree of extensions that is not a linear chain, for the
   * opt-in rule {@code CountExtendTrees}: the input passes {@link #collectExtendChain}, also
   * accepting left joins of one-relationship {@code OPTIONAL MATCH}es whose extension then ends at
   * a leaf as an optional hop, every extension passes {@link #singleTableHop}, the extensions
   * connect one more node than they have, and some node has three or more incident extensions. The
   * root is the first node with the most incident extensions, so the hops into leaves start there
   * and read degrees only; the hops are ordered breadth first from it, each from-node reached
   * before its hop.
   */
  static Match extendTree(LogicalOperator input, AggregateFunctionExpression count) {
    List<Extend> extensions = new ArrayList<>();
    List<Extend> optional = new ArrayList<>();
    String declined = collect(input, extensions, optional, null);
    if (declined != null) {
      return Match.decline(declined);
    }
    extensions.addAll(optional);
    if (extensions.size() < 2) {
      return Match.decline("the input holds fewer than two extensions");
    }
    Map<String, NodeExpression> nodes = new LinkedHashMap<>();
    Map<String, Integer> degrees = new HashMap<>();
    for (Extend extend : extensions) {
      String reason = singleTableHop(extend);
      if (reason != null) {
        return Match.decline(reason);
      }
      for (NodeExpression node : List.of(extend.boundNode(), extend.nbrNode())) {
        nodes.putIfAbsent(node.uniqueName(), node);
        degrees.merge(node.uniqueName(), 1, Integer::sum);
      }
    }
    if (extensions.size() != nodes.size() - 1) {
      return Match.decline("the extensions are not a tree");
    }
    String root = null;
    for (String name : nodes.keySet()) {
      if (root == null || degrees.get(name) > degrees.get(root)) {
        root = name;
      }
    }
    if (degrees.get(root) < 3) {
      return Match.decline("the extensions are a linear chain");
    }
    // Rooted at the first node of most incident extensions; when a hop of that rooting reads a
    // direction its relationship does not store, the other nodes are tried, most incident first.
    List<String> roots = new ArrayList<>(List.of(root));
    for (int degree = degrees.get(root); degree >= 1; degree--) {
      for (String name : nodes.keySet()) {
        if (degrees.get(name) == degree && !roots.contains(name)) {
          roots.add(name);
        }
      }
    }
    // A structural decline does not depend on the root; only the first rooting reports it.
    Match unstored = null;
    for (String candidate : roots) {
      Match match = treeFrom(candidate, extensions, optional, nodes, degrees, count);
      if (match.rewritten() == null) {
        if (unstored == null) {
          return match;
        }
        continue;
      }
      CountExtendChain tree = (CountExtendChain) match.rewritten();
      String reason = unstoredHop(tree.hops(), tree.rels());
      if (reason == null) {
        return match;
      }
      unstored = unstored == null ? Match.decline(reason) : unstored;
    }
    return unstored;
  }

  /** The tree of {@code extensions} rooted at {@code root}, hops ordered breadth first from it. */
  private static Match treeFrom(
      String root,
      List<Extend> extensions,
      List<Extend> optional,
      Map<String, NodeExpression> nodes,
      Map<String, Integer> degrees,
      AggregateFunctionExpression count) {
    boolean[] used = new boolean[extensions.size()];
    List<String> reached = new ArrayList<>(List.of(root));
    List<NodeExpression> ordered = new ArrayList<>(List.of(nodes.get(root)));
    List<RelExpression> rels = new ArrayList<>();
    List<CountChainHop> hops = new ArrayList<>();
    List<Integer> fromNodes = new ArrayList<>();
    List<Boolean> optionalHops = new ArrayList<>();
    for (int at = 0; at < reached.size(); at++) {
      String current = reached.get(at);
      for (int e = 0; e < extensions.size(); e++) {
        Extend extend = extensions.get(e);
        boolean bound = extend.boundNode().uniqueName().equals(current);
        if (used[e] || !(bound || extend.nbrNode().uniqueName().equals(current))) {
          continue;
        }
        used[e] = true;
        NodeExpression to = bound ? extend.nbrNode() : extend.boundNode();
        if (reached.contains(to.uniqueName())) {
          return Match.decline("the extensions are not a tree");
        }
        NodeExpression from = nodes.get(current);
        CountChainHop hop = CountChainHop.between(extend.rel(), from, to);
        if (hop == null) {
          return Match.decline(
              "no table of "
                  + extend.rel().render()
                  + " joins "
                  + CountChainHop.tableName(from)
                  + " to "
                  + CountChainHop.tableName(to));
        }
        boolean isOptional = false;
        for (Extend leaf : optional) {
          isOptional |= leaf == extend;
        }
        if (isOptional && degrees.get(to.uniqueName()) != 1) {
          return Match.decline(
              "the OPTIONAL MATCH of " + extend.rel().render() + " does not end at a leaf");
        }
        hops.add(hop);
        rels.add(extend.rel());
        fromNodes.add(at);
        optionalHops.add(isOptional);
        reached.add(to.uniqueName());
        ordered.add(to);
      }
    }
    if (hops.size() != extensions.size()) {
      return Match.decline("the extensions are not connected");
    }
    return Match.of(new CountExtendChain(hops, rels, ordered, fromNodes, optionalHops, count));
  }

  /**
   * Why a hop of the rewritten count reads a direction its relationship does not store, or {@code
   * null}. The planner extends only in stored directions; a rewrite that walks from another node
   * reverses hops, and the physical mapper rejects a reversed hop over a table stored one way.
   */
  private static String unstoredHop(List<CountChainHop> hops, List<RelExpression> rels) {
    for (int k = 0; k < hops.size(); k++) {
      if (!CountChainHop.stores(rels.get(k), hops.get(k).direction())) {
        return "the hop over "
            + rels.get(k).render()
            + " reads the "
            + hops.get(k).direction().name().toLowerCase(Locale.ROOT)
            + " direction, which "
            + hops.get(k).relName()
            + " does not store";
      }
    }
    return null;
  }

  /** A simple path of extensions in walk order, or the reason it is not one. */
  private record Path(
      List<CountChainHop> hops,
      List<RelExpression> rels,
      List<NodeExpression> nodes,
      String declined) {

    static Path decline(String reason) {
      return new Path(List.of(), List.of(), List.of(), reason);
    }
  }

  /**
   * Native's path check and walk: every extension passes {@link #singleTableHop}, every node has at
   * most two incident extensions, there is one node more than extensions, and a walk from {@code
   * start} (or from some end node when {@code null}) uses every extension. Each hop reads its
   * relationship keyed by the walk's from-node.
   */
  private static Path path(List<Extend> extensions, String start) {
    Map<String, NodeExpression> nodes = new LinkedHashMap<>();
    Map<String, Integer> degrees = new HashMap<>();
    for (Extend extend : extensions) {
      String reason = singleTableHop(extend);
      if (reason != null) {
        return Path.decline(reason);
      }
      for (NodeExpression node : List.of(extend.boundNode(), extend.nbrNode())) {
        nodes.putIfAbsent(node.uniqueName(), node);
        if (degrees.merge(node.uniqueName(), 1, Integer::sum) > 2) {
          return Path.decline("the extensions are not a linear chain");
        }
      }
    }
    if (extensions.size() != nodes.size() - 1) {
      return Path.decline("the extensions are not a linear chain");
    }
    if (start == null) {
      for (Map.Entry<String, Integer> degree : degrees.entrySet()) {
        if (degree.getValue() == 1) {
          start = degree.getKey();
          break;
        }
      }
    }
    if (start == null || degrees.getOrDefault(start, 0) != 1) {
      return Path.decline("the extensions are not a linear chain from an end node");
    }
    boolean[] used = new boolean[extensions.size()];
    List<NodeExpression> ordered = new ArrayList<>();
    List<RelExpression> rels = new ArrayList<>();
    List<CountChainHop> hops = new ArrayList<>();
    String current = start;
    ordered.add(nodes.get(current));
    for (int step = 0; step < extensions.size(); step++) {
      Extend next = null;
      for (int e = 0; e < extensions.size() && next == null; e++) {
        Extend extend = extensions.get(e);
        if (!used[e]
            && (extend.boundNode().uniqueName().equals(current)
                || extend.nbrNode().uniqueName().equals(current))) {
          used[e] = true;
          next = extend;
        }
      }
      if (next == null) {
        return Path.decline("the extensions are not a linear chain");
      }
      NodeExpression from = nodes.get(current);
      NodeExpression to =
          next.boundNode().uniqueName().equals(current) ? next.nbrNode() : next.boundNode();
      CountChainHop hop = CountChainHop.between(next.rel(), from, to);
      if (hop == null) {
        return Path.decline(
            "no table of "
                + next.rel().render()
                + " joins "
                + CountChainHop.tableName(from)
                + " to "
                + CountChainHop.tableName(to));
      }
      hops.add(hop);
      rels.add(next.rel());
      ordered.add(to);
      current = to.uniqueName();
    }
    return new Path(hops, rels, ordered, null);
  }

  /**
   * Native {@code collect}: projections, plain node scans, extensions and inner node-ID joins only;
   * every other operator can change the row count. When {@code optional} is not null, it also
   * accepts the left join of a one-relationship {@code OPTIONAL MATCH} (its extension added to
   * {@code optional}) and the accumulate below its probe side. When {@code endFilters} is not null,
   * it also accepts filters whose predicate is an internal-ID inequality, added to it.
   */
  private static String collect(
      LogicalOperator operator, List<Extend> out, List<Extend> optional, List<Filter> endFilters) {
    if (operator instanceof Projection projection) {
      return collect(projection.child(), out, optional, endFilters);
    }
    if (optional != null
        && operator instanceof Accumulate accumulate
        && accumulate.accumulateType() == AccumulateType.REGULAR) {
      return collect(accumulate.child(), out, optional, endFilters);
    }
    if (optional != null && operator instanceof HashJoin join && join.joinType() == JoinType.LEFT) {
      Extend leaf = optionalExtension(join);
      if (leaf == null) {
        return "the left join "
            + join.printExpressions()
            + " is not a one-relationship OPTIONAL MATCH";
      }
      optional.add(leaf);
      return collect(join.probe(), out, optional, endFilters);
    }
    if (operator instanceof ScanNodeTable scan) {
      return plainScan(scan);
    }
    if (operator instanceof Extend extend) {
      if (!extend.pushedPredicates().isEmpty()) {
        return "the extension " + extend.printExpressions() + " carries pushed predicates";
      }
      out.add(extend);
      return collect(extend.child(), out, optional, endFilters);
    }
    if (operator instanceof HashJoin join) {
      if (join.joinType() != JoinType.INNER
          || join.joinNodeIds().size() != 1
          || !join.valueConditions().isEmpty()) {
        return "the hash join " + join.printExpressions() + " is not an inner join on one node";
      }
      String probe = collect(join.probe(), out, optional, endFilters);
      return probe != null ? probe : collect(join.build(), out, optional, endFilters);
    }
    if (operator instanceof Filter filter) {
      if (endFilters != null && internalIdInequality(filter.predicate()) != null) {
        endFilters.add(filter);
        return collect(filter.child(), out, optional, endFilters);
      }
      return "the filter " + filter.predicate().render() + " is in the chain";
    }
    return "the chain holds " + operator.type().printName();
  }

  // ---------------------------------------------------------------------------------------------
  // Anti-edge chain.

  /** Native {@code tryRewriteAntiEdgeChainCount}. */
  static Match antiEdgeChain(LogicalOperator input, AggregateFunctionExpression count) {
    List<Extend> extensions = new ArrayList<>();
    List<HashJoin> joins = new ArrayList<>();
    List<Filter> filters = new ArrayList<>();
    String declined = collectAntiEdgeChain(input, extensions, joins, filters);
    if (declined != null) {
      return Match.decline(declined);
    }
    HashJoin mark = null;
    List<HashJoin> inner = new ArrayList<>();
    for (HashJoin join : joins) {
      if (join.joinType() == JoinType.MARK) {
        if (mark != null) {
          return Match.decline("the input holds more than one mark join");
        }
        mark = join;
      } else if (join.joinType() == JoinType.INNER) {
        inner.add(join);
      } else {
        return Match.decline(
            "the hash join " + join.printExpressions() + " is a " + join.joinType());
      }
    }
    if (mark == null) {
      return Match.decline("the input holds no mark join");
    }
    // Filters first: a property filter is the reason even when the join structure also differs.
    Filter antiFilter = null;
    List<PropertyExpression[]> inequalities = new ArrayList<>();
    List<BoundExpression> absorbed = new ArrayList<>();
    for (Filter filter : filters) {
      BoundExpression predicate = filter.predicate();
      if (negates(predicate, mark)) {
        if (antiFilter != null) {
          return Match.decline("the mark is negated twice");
        }
        antiFilter = filter;
        absorbed.addFirst(predicate);
        continue;
      }
      PropertyExpression[] ids = internalIdInequality(predicate);
      if (ids == null) {
        return Match.decline(
            "the filter " + predicate.render() + " is not an internal-ID inequality");
      }
      inequalities.add(ids);
      absorbed.add(predicate);
    }
    if (antiFilter == null) {
      return Match.decline("no filter negates the mark");
    }
    // Inner hash joins on node IDs, extensions and plain node scans give the pattern's rows in any
    // join order, and the mark only reads its two keys, so the match reads the edges, not the
    // tree: native matches one tree shape and declines the same pattern in every other order.
    for (HashJoin join : inner) {
      if (join.joinNodeIds().size() != 1 || !join.valueConditions().isEmpty()) {
        return Match.decline("the inner join " + join.printExpressions() + " is not on one node");
      }
    }
    if (mark.joinNodeIds().size() != 2 || !mark.valueConditions().isEmpty()) {
      return Match.decline("the mark join is not keyed by two nodes");
    }
    String key0 = mark.joinNodeIds().get(0).variableUniqueName();
    String key1 = mark.joinNodeIds().get(1).variableUniqueName();
    if (key0.equals(key1)) {
      return Match.decline("the mark join is not keyed by two nodes");
    }

    // The negated edge: one mark child is an extension between the keys over a node scan.
    Extend anti = null;
    for (int side = 0; side < 2 && anti == null; side++) {
      LogicalOperator child = skipProjections(mark.children().get(side));
      if (child instanceof Extend extend
          && skipProjections(extend.child()) instanceof ScanNodeTable
          && endpoints(extend, key0, key1)) {
        anti = extend;
      }
    }
    if (anti == null) {
      return Match.decline("no mark side is the negated edge over a node scan");
    }
    // The forward hop over the negated relationship's only table: its table, source and target.
    CountChainHop antiTable = CountChainHop.onlyTable(anti.rel());
    if (antiTable == null) {
      return Match.decline("the negated relationship " + anti.rel().render() + " is not one table");
    }
    long antiGroup = CountChainHop.nativeGroupId(anti.rel());

    // The pattern's edges: n0 - n1 - n2 over the negated relationship, then a suffix path from n2.
    // n0 is the key with one edge, n2 the key with two (to n1 and to the suffix).
    List<Extend> edges = new ArrayList<>(extensions);
    edges.remove(anti);
    List<Extend> key0Edges = incident(edges, key0);
    List<Extend> key1Edges = incident(edges, key1);
    String n0Name;
    String n2Name;
    if (key0Edges.size() == 1 && key1Edges.size() == 2) {
      n0Name = key0;
      n2Name = key1;
    } else if (key1Edges.size() == 1 && key0Edges.size() == 2) {
      n0Name = key1;
      n2Name = key0;
    } else {
      return Match.decline("the mark keys are not the ends of a two-hop chain with a suffix");
    }
    Extend n0Hop = incident(edges, n0Name).getFirst();
    String n1Name = otherEnd(n0Hop, n0Name);
    Extend n2Hop = null;
    for (Extend edge : incident(edges, n2Name)) {
      if (endpoints(edge, n1Name, n2Name)) {
        n2Hop = edge;
      }
    }
    if (n1Name.equals(n2Name) || n2Hop == null || incident(edges, n1Name).size() != 2) {
      return Match.decline("the mark keys are not the ends of a two-hop chain with a suffix");
    }
    for (PropertyExpression[] ids : inequalities) {
      String a = ids[0].variableUniqueName();
      String b = ids[1].variableUniqueName();
      if (!(a.equals(n0Name) && b.equals(n2Name)) && !(a.equals(n2Name) && b.equals(n0Name))) {
        return Match.decline("an internal-ID inequality is not between the negated edge's nodes");
      }
    }
    if (inequalities.isEmpty()) {
      return Match.decline("no internal-ID inequality excludes the closed pairs");
    }
    NodeExpression n0 = null;
    NodeExpression n1 = null;
    NodeExpression n2 = null;
    List<RelExpression> rels = new ArrayList<>();
    for (Extend extend : List.of(n0Hop, n2Hop)) {
      if (CountChainHop.nativeGroupId(extend.rel()) != antiGroup) {
        return Match.decline("a prefix hop reads a relationship other than the negated one");
      }
      boolean midBound = extend.boundNode().uniqueName().equals(n1Name);
      n1 = midBound ? extend.boundNode() : extend.nbrNode();
      NodeExpression other = midBound ? extend.nbrNode() : extend.boundNode();
      if (extend == n0Hop) {
        n0 = other;
      } else {
        n2 = other;
      }
      rels.add(extend.rel());
    }
    ExtendDirection n0Direction = directionFrom(n0Hop, n1Name);
    ExtendDirection n2Direction = directionFrom(n2Hop, n1Name);
    ExtendDirection antiDirection = directionFrom(anti, n0Name);
    for (NodeExpression node : List.of(n0, n1, n2)) {
      if (node.entries().size() != 1
          || CountChainHop.singleTableId(node) != antiTable.fromTableId()) {
        return Match.decline(
            "the node " + node.render() + " is not of the negated relationship's one table");
      }
    }
    if (antiTable.fromTableId() != antiTable.toTableId()) {
      return Match.decline("the negated relationship joins two different tables");
    }

    // The suffix: every other edge, a path with n2 at one end that touches neither n0 nor n1.
    List<Extend> suffixExtensions = new ArrayList<>(edges);
    suffixExtensions.remove(n0Hop);
    suffixExtensions.remove(n2Hop);
    if (suffixExtensions.isEmpty()
        || !incident(suffixExtensions, n0Name).isEmpty()
        || !incident(suffixExtensions, n1Name).isEmpty()) {
      return Match.decline("the edges after the chain are not a path from " + n2.render());
    }
    Path suffixPath = path(suffixExtensions, n2Name);
    if (suffixPath.declined() != null) {
      return Match.decline(suffixPath.declined());
    }
    // The anti-edge count probes the negated table both ways, and the prefix hops read it.
    if (!CountChainHop.stores(anti.rel(), ExtendDirection.FWD)
        || !CountChainHop.stores(anti.rel(), ExtendDirection.BWD)) {
      return Match.decline(
          "the negated relationship " + antiTable.relName() + " does not store both directions");
    }
    String unstored = unstoredHop(suffixPath.hops(), suffixPath.rels());
    if (unstored != null) {
      return Match.decline(unstored);
    }
    rels.addAll(suffixPath.rels());
    List<NodeExpression> nodes = new ArrayList<>(List.of(n0, n1));
    nodes.addAll(suffixPath.nodes());
    return Match.of(
        new CountAntiEdgeChain(
            antiTable.relTableId(),
            antiTable.relName(),
            antiTable.fromTableId(),
            n0Direction,
            n2Direction,
            antiDirection,
            suffixPath.hops(),
            rels,
            nodes,
            absorbed,
            count));
  }

  /** Native {@code collect} of the anti-edge rewrite: filters and any hash join are allowed. */
  private static String collectAntiEdgeChain(
      LogicalOperator operator,
      List<Extend> extensions,
      List<HashJoin> joins,
      List<Filter> filters) {
    if (operator instanceof Projection projection) {
      return collectAntiEdgeChain(projection.child(), extensions, joins, filters);
    }
    if (operator instanceof ScanNodeTable scan) {
      return plainScan(scan);
    }
    if (operator instanceof Extend extend) {
      if (!extend.pushedPredicates().isEmpty()) {
        return "the extension " + extend.printExpressions() + " carries pushed predicates";
      }
      extensions.add(extend);
      return collectAntiEdgeChain(extend.child(), extensions, joins, filters);
    }
    if (operator instanceof HashJoin join) {
      joins.add(join);
      String probe = collectAntiEdgeChain(join.probe(), extensions, joins, filters);
      return probe != null ? probe : collectAntiEdgeChain(join.build(), extensions, joins, filters);
    }
    if (operator instanceof Filter filter) {
      filters.add(filter);
      return collectAntiEdgeChain(filter.child(), extensions, joins, filters);
    }
    return "the input holds " + operator.type().printName();
  }

  // ---------------------------------------------------------------------------------------------
  // Shared checks.

  /** Why a native count chain cannot start from {@code scan}, or {@code null}. */
  /**
   * The extension of a one-relationship {@code OPTIONAL MATCH} on the left join's node {@code n}:
   * the build side is an inner join on {@code n} of the distinct correlated IDs of {@code n} with
   * one filter-free extension touching {@code n} over a plain node scan. {@code null} otherwise.
   */
  private static Extend optionalExtension(HashJoin left) {
    if (left.joinNodeIds().size() != 1
        || !left.valueConditions().isEmpty()
        || left.mark() != null
        || !(left.build() instanceof HashJoin inner)
        || inner.joinType() != JoinType.INNER
        || inner.joinNodeIds().size() != 1
        || !inner.valueConditions().isEmpty()) {
      return null;
    }
    String node = left.joinNodeIds().getFirst().variableUniqueName();
    if (!inner.joinNodeIds().getFirst().variableUniqueName().equals(node)) {
      return null;
    }
    for (int side = 0; side < 2; side++) {
      LogicalOperator ids = side == 0 ? inner.probe() : inner.build();
      LogicalOperator matched = side == 0 ? inner.build() : inner.probe();
      if (!correlatedIds(ids, node)
          || !(skipProjections(matched) instanceof Extend extend)
          || !extend.pushedPredicates().isEmpty()
          || !(skipProjections(extend.child()) instanceof ScanNodeTable scan)
          || plainScan(scan) != null) {
        continue;
      }
      if (extend.boundNode().uniqueName().equals(node)
          || extend.nbrNode().uniqueName().equals(node)) {
        return extend;
      }
    }
    return null;
  }

  /** {@code DISTINCT} of {@code node}'s internal ID over an expressions scan of it alone. */
  private static boolean correlatedIds(LogicalOperator operator, String node) {
    if (!(skipProjections(operator) instanceof Distinct distinct)
        || distinct.skip().isPresent()
        || distinct.limit().isPresent()
        || !distinct.payloads().isEmpty()
        || distinct.keys().size() != 1
        || !(skipProjections(distinct.child()) instanceof ExpressionsScan scan)
        || scan.expressions().size() != 1) {
      return false;
    }
    String id = scan.expressions().getFirst().uniqueName();
    return distinct.keys().getFirst().uniqueName().equals(id)
        && scan.expressions().getFirst() instanceof PropertyExpression property
        && property.variableUniqueName().equals(node);
  }

  private static String plainScan(ScanNodeTable scan) {
    if (scan.scanType() != ScanNodeTableType.SCAN) {
      return "the node scan of " + scan.node().render() + " is a " + scan.scanType();
    }
    if (!scan.pushedPredicates().isEmpty()) {
      return "the node scan of " + scan.node().render() + " carries pushed predicates";
    }
    return null;
  }

  /** Native's per-extension checks: one direction, one native group, single-table endpoints. */
  private static String singleTableHop(Extend extend) {
    if (extend.direction() == ExtendDirection.BOTH) {
      return "the extension " + extend.printExpressions() + " reads both directions";
    }
    if (CountChainHop.nativeGroupId(extend.rel()) < 0) {
      return "the relationship " + extend.rel().render() + " is not one native group";
    }
    for (NodeExpression node : List.of(extend.boundNode(), extend.nbrNode())) {
      if (node.entries().size() != 1) {
        return "the node " + node.render() + " has several labels";
      }
    }
    return null;
  }

  /**
   * The direction {@code extend} reads seen from node {@code from}: {@code FWD} when {@code from}
   * is the relationship's source, {@code BOTH} for an undirected extension.
   */
  private static ExtendDirection directionFrom(Extend extend, String from) {
    if (extend.direction() == ExtendDirection.BOTH) {
      return ExtendDirection.BOTH;
    }
    return extend.rel().srcNodeName().equals(from) ? ExtendDirection.FWD : ExtendDirection.BWD;
  }

  private static boolean endpoints(Extend extend, String a, String b) {
    String bound = extend.boundNode().uniqueName();
    String nbr = extend.nbrNode().uniqueName();
    return (bound.equals(a) && nbr.equals(b)) || (bound.equals(b) && nbr.equals(a));
  }

  /** The node both extensions touch, or {@code null}. */
  /** The extensions of {@code extensions} with {@code node} at one end, in their order. */
  private static List<Extend> incident(List<Extend> extensions, String node) {
    List<Extend> result = new ArrayList<>();
    for (Extend extend : extensions) {
      if (extend.boundNode().uniqueName().equals(node)
          || extend.nbrNode().uniqueName().equals(node)) {
        result.add(extend);
      }
    }
    return result;
  }

  private static String otherEnd(Extend extend, String node) {
    return extend.boundNode().uniqueName().equals(node)
        ? extend.nbrNode().uniqueName()
        : extend.boundNode().uniqueName();
  }

  /** Whether {@code predicate} is {@code NOT(mark)} of {@code join}'s mark. */
  private static boolean negates(BoundExpression predicate, HashJoin join) {
    return predicate instanceof BoundExpression.ScalarFunctionExpression not
        && not.overload().scalarImplementation() == ScalarImplementation.NOT
        && join.mark() != null
        && not.children().getFirst().uniqueName().equals(join.mark().uniqueName());
  }

  /** The two internal IDs of {@code NOT_EQUALS(a._ID, b._ID)}, or {@code null}. */
  private static PropertyExpression[] internalIdInequality(BoundExpression predicate) {
    if (!(predicate instanceof BoundExpression.ScalarFunctionExpression function)
        || function.overload().scalarImplementation() != ScalarImplementation.NOT_EQUALS
        || predicate.children().size() != 2
        || !(predicate.children().get(0) instanceof PropertyExpression a)
        || !(predicate.children().get(1) instanceof PropertyExpression b)
        || !a.isInternalId()
        || !b.isInternalId()) {
      return null;
    }
    return new PropertyExpression[] {a, b};
  }

  private static LogicalOperator skipProjections(LogicalOperator operator) {
    while (operator instanceof Projection projection) {
      operator = projection.child();
    }
    return operator;
  }
}
