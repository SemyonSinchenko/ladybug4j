package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraphCollection;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Merges plain {@code MATCH} clauses that follow each other with nothing but a pass-through {@code
 * WITH} or nothing at all between them, so join order sees one pattern however the query splits it:
 * {@code MATCH A WITH * MATCH B} and {@code MATCH A MATCH B OPTIONAL MATCH C} plan as {@code MATCH
 * A, B} (then {@code OPTIONAL MATCH C}).
 *
 * <p>The binder merges consecutive plain {@code MATCH} clauses only inside a part whose every
 * reading clause is a plain {@code MATCH}, as native does. Consecutive plain {@code MATCH} clauses
 * produce the rows of their combined pattern wherever they stand, because neither native nor
 * Ladybug4j keeps relationships unique within or across clauses; a {@code WITH} in between changes
 * nothing when it keeps every row and every variable's value. The rewrite therefore merges:
 *
 * <ul>
 *   <li>two adjacent plain {@code MATCH} clauses of one part;
 *   <li>a part's last reading clause, a plain {@code MATCH}, with the next part's first reading
 *       clause, a plain {@code MATCH}, when the part's {@code WITH} keeps every row ({@code
 *       DISTINCT}, aggregates, {@code ORDER BY}, {@code SKIP} and {@code LIMIT} absent), has no
 *       predicate left after {@link PassThroughFilterRewrite}, and projects only node and
 *       relationship variables and their properties (the binder projects a carried variable as its
 *       internal IDs and read properties). The merged part takes the next part's projection; a
 *       variable the {@code WITH} dropped stays in the pattern under its unique name, which no
 *       later variable shares.
 * </ul>
 *
 * <p>The later clause's predicate must not be able to raise an error: the merged clause may
 * evaluate it on rows that the earlier clause's pattern or predicate would have removed. The
 * earlier clause's predicate reads only the earlier clause's variables, whose values the merged
 * clause only narrows. Graphs merge in the binder's order ({@code QueryGraphCollection::merge}), so
 * a split query plans exactly as its one-clause form, except that label pruning ran per clause.
 */
public final class MatchMerging {

  private MatchMerging() {}

  /** {@code statement} with every qualifying pair of clauses merged; the same object if none. */
  public static BoundStatement apply(BoundStatement statement) {
    BoundRegularQuery query =
        switch (statement) {
          case BoundRegularQuery regular ->
              PassThroughFilterRewrite.apply(UnreadPathRewrite.apply(regular));
        };
    List<NormalizedSingleQuery> singles = new ArrayList<>();
    boolean changed = false;
    for (NormalizedSingleQuery single : query.singleQueries()) {
      NormalizedSingleQuery rewritten = apply(single);
      changed |= rewritten != single;
      singles.add(rewritten);
    }
    if (!changed) {
      return statement;
    }
    return new BoundRegularQuery(
        singles,
        query.statementResult(),
        query.dependencies(),
        query.parameterSignature(),
        query.valueDependent(),
        query.unionAll());
  }

  private static NormalizedSingleQuery apply(NormalizedSingleQuery single) {
    List<NormalizedQueryPart> parts = new ArrayList<>(single.queryParts());
    boolean changed = false;
    for (int i = 0; i < parts.size(); i++) {
      NormalizedQueryPart merged = mergeWithinPart(parts.get(i));
      if (merged != parts.get(i)) {
        parts.set(i, merged);
        changed = true;
      }
      // A merged pair may leave the part ready to absorb the one after the next as well.
      while (i + 1 < parts.size()) {
        NormalizedQueryPart absorbed = mergeAcrossWith(parts.get(i), parts.get(i + 1));
        if (absorbed == null) {
          break;
        }
        parts.set(i, mergeWithinPart(absorbed));
        parts.remove(i + 1);
        changed = true;
      }
    }
    return changed ? new NormalizedSingleQuery(parts, single.statementResult()) : single;
  }

  private static NormalizedQueryPart mergeWithinPart(NormalizedQueryPart part) {
    List<BoundReadingClause> clauses = new ArrayList<>();
    boolean changed = false;
    for (BoundReadingClause clause : part.readingClauses()) {
      if (!clauses.isEmpty()
          && clauses.getLast() instanceof BoundMatchClause earlier
          && clause instanceof BoundMatchClause later
          && mergeable(earlier, later)) {
        clauses.set(clauses.size() - 1, merge(earlier, later));
        changed = true;
      } else {
        clauses.add(clause);
      }
    }
    return changed
        ? new NormalizedQueryPart(clauses, part.projectionBody(), part.projectionBodyPredicate())
        : part;
  }

  /** {@code earlier} and {@code later} as one part, or null when the {@code WITH} must stay. */
  private static NormalizedQueryPart mergeAcrossWith(
      NormalizedQueryPart earlier, NormalizedQueryPart later) {
    List<BoundReadingClause> first = earlier.readingClauses();
    List<BoundReadingClause> second = later.readingClauses();
    if (earlier.projectionBodyPredicate().isPresent()
        || !passesThrough(earlier.projectionBody())
        || first.isEmpty()
        || second.isEmpty()
        || !(first.getLast() instanceof BoundMatchClause earlierMatch)
        || !(second.getFirst() instanceof BoundMatchClause laterMatch)
        || !mergeable(earlierMatch, laterMatch)) {
      return null;
    }
    List<BoundReadingClause> clauses = new ArrayList<>(first.subList(0, first.size() - 1));
    clauses.add(merge(earlierMatch, laterMatch));
    clauses.addAll(second.subList(1, second.size()));
    return new NormalizedQueryPart(
        clauses, later.projectionBody(), later.projectionBodyPredicate());
  }

  private static boolean passesThrough(BoundProjectionBody body) {
    if (body.distinct()
        || body.hasAggregates()
        || !body.orderByExpressions().isEmpty()
        || body.skip().isPresent()
        || body.limit().isPresent()) {
      return false;
    }
    // The binder projects a carried node or relationship as its internal IDs and read properties.
    for (BoundExpression item : body.projectionExpressions()) {
      if (!(item instanceof NodeExpression)
          && !(item instanceof RelExpression)
          && !(item instanceof PropertyExpression)) {
        return false;
      }
    }
    return true;
  }

  private static boolean mergeable(BoundMatchClause earlier, BoundMatchClause later) {
    return earlier.matchClauseType() == MatchClauseType.MATCH
        && later.matchClauseType() == MatchClauseType.MATCH
        && (later.predicate().isEmpty()
            || PassThroughFilterRewrite.cannotRaise(later.predicate().get()));
  }

  private static BoundMatchClause merge(BoundMatchClause earlier, BoundMatchClause later) {
    List<BoundExpression> conjuncts = new ArrayList<>();
    earlier.predicate().ifPresent(conjuncts::add);
    later.predicate().ifPresent(conjuncts::add);
    List<TimeRespectingCondition> conditions = new ArrayList<>(earlier.timeRespecting());
    conditions.addAll(later.timeRespecting());
    return new BoundMatchClause(
        merge(earlier.collection(), later.collection()),
        PassThroughFilterRewrite.and(conjuncts),
        MatchClauseType.MATCH,
        conditions);
  }

  /**
   * The binder's {@code QueryGraphCollection::merge}: each graph of {@code later} absorbs the
   * graphs it shares a node with (its own elements first), then connected graphs merge
   * transitively.
   */
  private static QueryGraphCollection merge(
      QueryGraphCollection earlier, QueryGraphCollection later) {
    List<Graph> graphs = new ArrayList<>();
    for (QueryGraph graph : earlier.graphs()) {
      graphs.add(new Graph(graph));
    }
    for (QueryGraph graph : later.graphs()) {
      Graph toAdd = new Graph(graph);
      List<Graph> next = new ArrayList<>();
      for (Graph existing : graphs) {
        if (existing.isConnected(toAdd)) {
          toAdd.absorb(existing);
        } else {
          next.add(existing);
        }
      }
      next.add(toAdd);
      graphs = next;
    }
    graphs = finish(graphs);
    List<QueryGraph> result = new ArrayList<>();
    for (Graph graph : graphs) {
      result.add(new QueryGraph(graph.nodes, graph.rels));
    }
    return new QueryGraphCollection(result);
  }

  /** The binder's {@code QueryGraphCollection::finalize}. */
  private static List<Graph> finish(List<Graph> graphs) {
    int base = 0;
    while (true) {
      int previous = graphs.size();
      graphs = mergeInto(graphs, base++);
      if (graphs.size() == previous || base == graphs.size()) {
        return graphs;
      }
    }
  }

  private static List<Graph> mergeInto(List<Graph> graphs, int baseIndex) {
    Graph base = graphs.get(baseIndex);
    Set<Integer> merged = new HashSet<>(Set.of(baseIndex));
    while (true) {
      int toMerge = -1;
      for (int i = 0; i < graphs.size(); i++) {
        if (!merged.contains(i) && base.isConnected(graphs.get(i))) {
          toMerge = i;
          break;
        }
      }
      if (toMerge < 0) {
        break;
      }
      base.absorb(graphs.get(toMerge));
      merged.add(toMerge);
    }
    List<Graph> result = new ArrayList<>();
    for (int i = 0; i < graphs.size(); i++) {
      if (i == baseIndex || !merged.contains(i)) {
        result.add(graphs.get(i));
      }
    }
    return result;
  }

  /** A graph being merged: nodes and relationships in insertion order, each once by unique name. */
  private static final class Graph {

    final List<NodeExpression> nodes = new ArrayList<>();
    final List<RelExpression> rels = new ArrayList<>();
    private final Set<String> nodeNames = new HashSet<>();
    private final Set<String> relNames = new HashSet<>();

    Graph(QueryGraph graph) {
      graph.nodes().forEach(this::addNode);
      graph.rels().forEach(this::addRel);
    }

    void addNode(NodeExpression node) {
      if (nodeNames.add(node.uniqueName())) {
        nodes.add(node);
      }
    }

    void addRel(RelExpression rel) {
      if (relNames.add(rel.uniqueName())) {
        rels.add(rel);
      }
    }

    void absorb(Graph other) {
      other.nodes.forEach(this::addNode);
      other.rels.forEach(this::addRel);
    }

    boolean isConnected(Graph other) {
      for (NodeExpression node : nodes) {
        if (other.nodeNames.contains(node.uniqueName())) {
          return true;
        }
      }
      return false;
    }
  }
}
