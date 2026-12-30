package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ParameterExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraphCollection;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveSearch;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Rewrites a short fixed-length walk {@code (a)-[:R*k..k (r, _ | WHERE <p(r)>)]->(b)} into the
 * chain {@code (a)-[:R]->()-...-[:R]->(b)} of {@code k} plain relationships, with {@code <p>} once
 * per step in the clause predicate, so join order plans the walk as any pattern.
 *
 * <p>A recursive relationship qualifies when it is a {@code WALK} variable-length relationship of a
 * plain {@code MATCH} with {@code 1 <= lower == upper <= }{@link #MAX_LENGTH}, directed, not
 * optional, without a node predicate, and nothing reads its value, its path, or a property of it
 * (such as the length): the chain binds no list. Its relationship predicate must read only the
 * intermediate relationship's properties, literals and parameters through scalar functions that
 * carry no fixed unique name, so each step's copy is the same predicate over the step's
 * relationship. Walk semantics match plain relationship patterns, which repeat relationships and
 * nodes freely, so every walk is one chain row and the multiset of rows is unchanged; only the row
 * order of a query without an aggregate or order may differ.
 *
 * <p>Step relationship {@code i} is named {@code <rel>_STEP<i>}, intermediate node {@code i} {@code
 * <rel>_NODE<i>}; binder unique names start with {@code _<n>_} and never collide with them.
 */
public final class ShortWalkUnrolling {

  /** The longest walk unrolled; longer chains multiply rows faster than one search wins back. */
  public static final int MAX_LENGTH = 4;

  private static final FunctionOverload AND =
      FunctionRegistry.builtIn().lookup("AND").orElseThrow().overloads().getFirst();

  private ShortWalkUnrolling() {}

  /** {@code statement} with every qualifying walk unrolled; the same object if none qualifies. */
  public static BoundStatement apply(BoundStatement statement) {
    BoundRegularQuery query =
        switch (statement) {
          case BoundRegularQuery regular -> regular;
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
    Set<String> valueNodes = PropertyCollector.valueNodes(single);
    Map<String, List<PropertyExpression>> read = PropertyCollector.collect(single);
    Map<String, Integer> occurrences = new HashMap<>();
    for (NormalizedQueryPart part : single.queryParts()) {
      for (BoundReadingClause reading : part.readingClauses()) {
        if (reading instanceof BoundMatchClause clause) {
          for (QueryGraph graph : clause.collection().graphs()) {
            for (RelExpression rel : graph.rels()) {
              occurrences.merge(rel.uniqueName(), 1, Integer::sum);
            }
          }
        }
      }
    }
    List<NormalizedQueryPart> parts = new ArrayList<>();
    boolean changed = false;
    for (NormalizedQueryPart part : single.queryParts()) {
      List<BoundReadingClause> readings = new ArrayList<>();
      boolean partChanged = false;
      for (BoundReadingClause reading : part.readingClauses()) {
        BoundReadingClause rewritten = reading;
        if (reading instanceof BoundMatchClause clause
            && clause.matchClauseType() == MatchClauseType.MATCH) {
          rewritten = apply(clause, valueNodes, read, occurrences);
        }
        partChanged |= rewritten != reading;
        readings.add(rewritten);
      }
      changed |= partChanged;
      parts.add(
          partChanged
              ? new NormalizedQueryPart(
                  readings, part.projectionBody(), part.projectionBodyPredicate())
              : part);
    }
    return changed ? new NormalizedSingleQuery(parts, single.statementResult()) : single;
  }

  private static BoundMatchClause apply(
      BoundMatchClause clause,
      Set<String> valueNodes,
      Map<String, List<PropertyExpression>> read,
      Map<String, Integer> occurrences) {
    List<QueryGraph> graphs = new ArrayList<>();
    List<BoundExpression> stepPredicates = new ArrayList<>();
    boolean changed = false;
    for (QueryGraph graph : clause.collection().graphs()) {
      List<NodeExpression> nodes = new ArrayList<>(graph.nodes());
      List<RelExpression> rels = new ArrayList<>();
      boolean graphChanged = false;
      for (RelExpression rel : graph.rels()) {
        List<RelExpression> chain =
            qualifies(rel, clause, valueNodes, read, occurrences)
                ? unroll(rel, nodes, stepPredicates)
                : null;
        if (chain == null) {
          rels.add(rel);
        } else {
          rels.addAll(chain);
          graphChanged = true;
        }
      }
      changed |= graphChanged;
      graphs.add(graphChanged ? new QueryGraph(nodes, rels) : graph);
    }
    if (!changed) {
      return clause;
    }
    List<BoundExpression> conjuncts = new ArrayList<>();
    clause.predicate().ifPresent(conjuncts::add);
    conjuncts.addAll(stepPredicates);
    return new BoundMatchClause(
        new QueryGraphCollection(graphs),
        and(conjuncts),
        clause.matchClauseType(),
        clause.timeRespecting());
  }

  private static boolean qualifies(
      RelExpression rel,
      BoundMatchClause clause,
      Set<String> valueNodes,
      Map<String, List<PropertyExpression>> read,
      Map<String, Integer> occurrences) {
    if (rel.recursive().isEmpty()) {
      return false;
    }
    RecursiveInfo info = rel.recursive().get();
    if (info.semantic() != PathSemantic.WALK
        || info.search() != RecursiveSearch.VARIABLE_LENGTH
        || info.lowerBound() < 1
        || info.lowerBound() != info.upperBound()
        || info.upperBound() > MAX_LENGTH
        || info.nodePredicate().isPresent()
        || rel.undirected()
        || rel.optional()
        || rel.entries().isEmpty()
        || valueNodes.contains(rel.uniqueName())
        || read.containsKey(rel.uniqueName())
        || occurrences.getOrDefault(rel.uniqueName(), 0) != 1) {
      return false;
    }
    for (var condition : clause.timeRespecting()) {
      if (condition.rel().equals(rel.uniqueName())) {
        return false;
      }
    }
    return info.relPredicate().isEmpty()
        || renamed(info.relPredicate().get(), info.rel().uniqueName(), "check") != null;
  }

  /**
   * The {@code k} step relationships replacing {@code rel}; adds the intermediate nodes to {@code
   * nodes} and the step predicates to {@code predicates}.
   */
  private static List<RelExpression> unroll(
      RelExpression rel, List<NodeExpression> nodes, List<BoundExpression> predicates) {
    RecursiveInfo info = rel.recursive().orElseThrow();
    int length = info.upperBound();
    boolean leftIsSource = rel.leftNodeName().equals(rel.srcNodeName());
    List<String> path = new ArrayList<>();
    List<NodeExpression> intermediate = new ArrayList<>();
    path.add(rel.srcNodeName());
    for (int i = 1; i < length; i++) {
      NodeExpression node = intermediateNode(info.node(), rel.uniqueName() + "_NODE" + i);
      if (node == null) {
        return null;
      }
      intermediate.add(node);
      path.add(node.uniqueName());
    }
    path.add(rel.dstNodeName());
    List<RelExpression> chain = new ArrayList<>();
    List<BoundExpression> stepPredicates = new ArrayList<>();
    for (int i = 1; i <= length; i++) {
      String name = rel.uniqueName() + "_STEP" + i;
      RelExpression step = stepRel(info.rel(), name, path.get(i - 1), path.get(i), leftIsSource);
      if (step == null) {
        return null;
      }
      chain.add(step);
      if (info.relPredicate().isPresent()) {
        stepPredicates.add(renamed(info.relPredicate().get(), info.rel().uniqueName(), name));
      }
    }
    nodes.addAll(intermediate);
    predicates.addAll(stepPredicates);
    return chain;
  }

  private static NodeExpression intermediateNode(NodeExpression template, String uniqueName) {
    List<PropertyExpression> properties = new ArrayList<>();
    for (PropertyExpression property : template.properties()) {
      properties.add(renamedProperty(property, uniqueName));
    }
    PropertyExpression internalId = renamedProperty(template.internalId(), uniqueName);
    BoundExpression label = renamed(template.label(), template.uniqueName(), uniqueName);
    if (label == null) {
      return null;
    }
    return new NodeExpression(
        uniqueName,
        "",
        template.entries(),
        properties,
        internalId,
        template.nodeType(),
        label,
        null,
        template.span());
  }

  private static RelExpression stepRel(
      RelExpression template, String uniqueName, String src, String dst, boolean leftIsSource) {
    List<PropertyExpression> properties = new ArrayList<>();
    for (PropertyExpression property : template.properties()) {
      properties.add(renamedProperty(property, uniqueName));
    }
    BoundExpression label = renamed(template.label(), template.uniqueName(), uniqueName);
    if (label == null) {
      return null;
    }
    return new RelExpression(
        uniqueName,
        "",
        template.entries(),
        src,
        dst,
        leftIsSource ? src : dst,
        leftIsSource ? dst : src,
        false,
        null,
        properties,
        renamedProperty(template.internalId(), uniqueName),
        template.relType(),
        label,
        Optional.empty(),
        null,
        template.span());
  }

  /**
   * {@code expression} with every property of variable {@code from} moved to variable {@code to},
   * or {@code null} when it reads another variable or has a form whose name a copy cannot carry.
   */
  private static BoundExpression renamed(BoundExpression expression, String from, String to) {
    // An open set of accepted forms: every other expression declines the rewrite.
    if (expression instanceof PropertyExpression property) {
      return property.variableUniqueName().equals(from) ? renamedProperty(property, to) : null;
    }
    if (expression instanceof LiteralExpression || expression instanceof ParameterExpression) {
      return expression;
    }
    if (!(expression instanceof ScalarFunctionExpression function)
        || function.fixedUniqueName() != null
        || function.fixedRendering() != null) {
      return null;
    }
    List<BoundExpression> children = new ArrayList<>();
    for (BoundExpression child : function.children()) {
      BoundExpression copy = renamed(child, from, to);
      if (copy == null) {
        return null;
      }
      children.add(copy);
    }
    return new ScalarFunctionExpression(
        function.expressionType(),
        function.overload(),
        children,
        function.type(),
        function.nullable(),
        null,
        function.span());
  }

  private static PropertyExpression renamedProperty(PropertyExpression property, String variable) {
    return new PropertyExpression(
        property.propertyName(),
        variable,
        property.rawVariableName(),
        property.type(),
        property.infos(),
        null,
        property.span(),
        property.optionalVariable());
  }

  private static Optional<BoundExpression> and(List<BoundExpression> conjuncts) {
    if (conjuncts.isEmpty()) {
      return Optional.empty();
    }
    BoundExpression result = conjuncts.getFirst();
    for (int i = 1; i < conjuncts.size(); i++) {
      BoundExpression next = conjuncts.get(i);
      result =
          new ScalarFunctionExpression(
              ExpressionType.AND,
              AND,
              List.of(result, next),
              LogicalType.BOOL,
              result.nullable() || next.nullable(),
              null,
              next.span());
    }
    return Optional.of(result);
  }
}
