package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LambdaExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.VariableExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition.Comparison;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition.IntervalBound;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Recognizes the time-respecting conjuncts of a {@code MATCH} predicate over the path of a
 * recursive relationship and moves them out of the predicate, onto the match clause's {@link
 * BoundMatchClause#timeRespecting()}, where the planner hands them to the relationship's recursive
 * extend. Every other conjunct keeps native evaluation order.
 *
 * <p>A path {@code p = (a)-[*l..u]->(b)} over one recursive relationship qualifies with two
 * conjunct forms over one relationship property {@code x}, written {@code X[k]} for {@code
 * properties(rels(p), 'x')[k]}:
 *
 * <ul>
 *   <li>pairwise: {@code all(i IN range(1, length(p) - 1) WHERE <atoms>)}, the atoms an {@code AND}
 *       of at most one order {@code X[i + 1] <op> X[i]} (either operand order) and at most one gap
 *       {@code X[i + 1] - X[i] <op> <bound>} (either operand order); also {@code all(i IN range(2,
 *       length(p)) WHERE ...)} over {@code X[i]} and {@code X[i - 1]};
 *   <li>window: {@code X[length(p)] - X[1] <op> <bound>} (either operand order).
 * </ul>
 *
 * <p>A bound is a literal or a query parameter of the difference's type: an {@code INTERVAL} for
 * {@code TIMESTAMP} values, an {@code INT64} day count for {@code DATE} values.
 *
 * <p>The rewrite takes only error-free conjuncts: the comparisons, the in-range list extracts of a
 * lower bound of at least 1, and {@code TIMESTAMP} and {@code DATE} differences, which never fail.
 * It declines, keeping the conjuncts and recording why, for a {@code TRAIL} or {@code ACYCLIC}
 * pattern, a node predicate, a lower bound of 0, a property type other than {@code TIMESTAMP},
 * {@code DATE}, {@code INT64} or {@code INT32} (gap and window: other than {@code TIMESTAMP} or
 * {@code DATE}), a relationship table without the property, and a path whose value something else
 * still reads.
 */
final class TimeRespectingRewrite {

  private TimeRespectingRewrite() {}

  /** {@code query} with every recognized condition applied or declined; the same object if none. */
  static BoundRegularQuery apply(BoundRegularQuery query) {
    List<NormalizedSingleQuery> singles = new ArrayList<>();
    boolean changed = false;
    for (NormalizedSingleQuery single : query.singleQueries()) {
      NormalizedSingleQuery rewritten = apply(single);
      changed |= rewritten != single;
      singles.add(rewritten);
    }
    if (!changed) {
      return query;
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
    // Candidates per (part, clause), keyed by relationship unique name in pattern order.
    List<List<Map<String, TimeRespectingCondition>>> candidates = new ArrayList<>();
    boolean any = false;
    for (NormalizedQueryPart part : single.queryParts()) {
      List<Map<String, TimeRespectingCondition>> perClause = new ArrayList<>();
      for (BoundReadingClause reading : part.readingClauses()) {
        Map<String, TimeRespectingCondition> found =
            switch (reading) {
              case BoundMatchClause clause -> recognize(clause);
              case BoundUnwindClause _, BoundCallClause _ -> Map.of();
            };
        any |= !found.isEmpty();
        perClause.add(found);
      }
      candidates.add(perClause);
    }
    if (!any) {
      return single;
    }
    // A path value another expression still reads needs path tracking, which the rewrite replaces;
    // declining one condition can expose another use, so repeat until nothing changes.
    while (true) {
      NormalizedSingleQuery rewritten = rewrite(single, candidates);
      Set<String> valueNodes = PropertyCollector.valueNodes(rewritten);
      boolean declined = false;
      for (List<Map<String, TimeRespectingCondition>> perClause : candidates) {
        for (Map<String, TimeRespectingCondition> found : perClause) {
          for (Map.Entry<String, TimeRespectingCondition> entry : found.entrySet()) {
            if (entry.getValue().applied() && valueNodes.contains(entry.getKey())) {
              entry.setValue(entry.getValue().decline("the path value is read elsewhere"));
              declined = true;
            }
          }
        }
      }
      if (!declined) {
        return rewritten;
      }
    }
  }

  private static NormalizedSingleQuery rewrite(
      NormalizedSingleQuery single, List<List<Map<String, TimeRespectingCondition>>> candidates) {
    List<NormalizedQueryPart> parts = new ArrayList<>();
    for (int p = 0; p < single.queryParts().size(); p++) {
      NormalizedQueryPart part = single.queryParts().get(p);
      List<BoundReadingClause> clauses = new ArrayList<>();
      for (int c = 0; c < part.readingClauses().size(); c++) {
        BoundReadingClause reading = part.readingClauses().get(c);
        Map<String, TimeRespectingCondition> found = candidates.get(p).get(c);
        if (found.isEmpty() || !(reading instanceof BoundMatchClause clause)) {
          clauses.add(reading);
          continue;
        }
        Set<BoundExpression> removed = new HashSet<>();
        for (TimeRespectingCondition condition : found.values()) {
          if (condition.applied()) {
            removed.addAll(condition.conjuncts());
          }
        }
        Optional<BoundExpression> predicate =
            clause
                .predicate()
                .flatMap(expression -> Optional.ofNullable(prune(expression, removed)));
        clauses.add(
            new BoundMatchClause(
                clause.collection(),
                predicate,
                clause.matchClauseType(),
                List.copyOf(found.values())));
      }
      parts.add(
          new NormalizedQueryPart(clauses, part.projectionBody(), part.projectionBodyPredicate()));
    }
    return new NormalizedSingleQuery(parts, single.statementResult());
  }

  /** {@code expression} without the conjuncts in {@code removed}; null when nothing is left. */
  private static BoundExpression prune(BoundExpression expression, Set<BoundExpression> removed) {
    if (removed.contains(expression)) {
      return null;
    }
    if (expression.expressionType() != ExpressionType.AND
        || !(expression instanceof ScalarFunctionExpression and)) {
      return expression;
    }
    List<BoundExpression> kept = new ArrayList<>();
    boolean changed = false;
    for (BoundExpression child : and.children()) {
      BoundExpression pruned = prune(child, removed);
      changed |= pruned != child;
      if (pruned != null) {
        kept.add(pruned);
      }
    }
    if (!changed) {
      return expression;
    }
    if (kept.isEmpty()) {
      return null;
    }
    if (kept.size() == 1) {
      return kept.getFirst();
    }
    boolean nullable = false;
    for (BoundExpression child : kept) {
      nullable |= child.nullable();
    }
    return new ScalarFunctionExpression(
        ExpressionType.AND, and.overload(), kept, and.type(), nullable, and.alias(), and.span());
  }

  /** The conditions recognized over the recursive relationships of {@code clause}. */
  private static Map<String, TimeRespectingCondition> recognize(BoundMatchClause clause) {
    Map<String, TimeRespectingCondition> result = new LinkedHashMap<>();
    if (clause.predicate().isEmpty()) {
      return result;
    }
    List<BoundExpression> conjuncts = PropertyCollector.splitOnAnd(clause.predicate().get());
    for (QueryGraph graph : clause.collection().graphs()) {
      for (RelExpression rel : graph.rels()) {
        if (!rel.isRecursive() || rel.entries().isEmpty() || result.containsKey(rel.uniqueName())) {
          continue;
        }
        TimeRespectingCondition condition = recognize(rel, conjuncts);
        if (condition != null) {
          result.put(rel.uniqueName(), condition);
        }
      }
    }
    return result;
  }

  private record Pairwise(
      BoundExpression conjunct,
      String property,
      LogicalTypeId type,
      Optional<Comparison> order,
      Optional<IntervalBound> gap) {}

  private record Window(
      BoundExpression conjunct, String property, LogicalTypeId type, IntervalBound bound) {}

  private static TimeRespectingCondition recognize(
      RelExpression rel, List<BoundExpression> conjuncts) {
    RecursiveInfo info = rel.recursive().orElseThrow();
    Pairwise pairwise = null;
    Window window = null;
    for (BoundExpression conjunct : conjuncts) {
      if (pairwise == null) {
        pairwise = pairwise(conjunct, rel, info);
        if (pairwise != null) {
          continue;
        }
      }
      if (window == null) {
        window = window(conjunct, rel, info);
      }
    }
    if (pairwise != null && window != null && !pairwise.property().equals(window.property())) {
      // One state tuple carries one property; the window over another property stays a filter.
      window = null;
    }
    if (pairwise == null && window == null) {
      return null;
    }
    String property = pairwise != null ? pairwise.property() : window.property();
    LogicalTypeId type = pairwise != null ? pairwise.type() : window.type();
    List<BoundExpression> replaced = new ArrayList<>(2);
    for (BoundExpression conjunct : conjuncts) {
      if ((pairwise != null && conjunct == pairwise.conjunct())
          || (window != null && conjunct == window.conjunct())) {
        replaced.add(conjunct);
      }
    }
    TimeRespectingCondition condition =
        new TimeRespectingCondition(
            rel.uniqueName(),
            property,
            type,
            pairwise == null ? Optional.empty() : pairwise.order(),
            pairwise == null ? Optional.empty() : pairwise.gap(),
            window == null ? Optional.empty() : Optional.of(window.bound()),
            replaced,
            Optional.empty(),
            TimeRespectingCondition.ResultForm.WALKS,
            false);
    String reason = declineReason(condition, rel, info);
    return reason == null ? condition : condition.decline(reason);
  }

  private static String declineReason(
      TimeRespectingCondition condition, RelExpression rel, RecursiveInfo info) {
    if (info.semantic() != io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic.WALK) {
      return info.semantic().name() + " keeps path enumeration";
    }
    if (info.nodePredicate().isPresent()) {
      return "a node predicate keeps path enumeration";
    }
    if (info.lowerBound() == 0) {
      return "lower bound 0";
    }
    LogicalTypeId type = condition.valueType();
    if (type != LogicalTypeId.TIMESTAMP
        && type != LogicalTypeId.DATE
        && type != LogicalTypeId.INT64
        && type != LogicalTypeId.INT32) {
      return "property type " + type;
    }
    boolean differences = condition.gap().isPresent() || condition.window().isPresent();
    if (differences && type != LogicalTypeId.TIMESTAMP && type != LogicalTypeId.DATE) {
      return "a " + type + " difference may overflow";
    }
    LogicalTypeId boundType =
        type == LogicalTypeId.TIMESTAMP ? LogicalTypeId.INTERVAL : LogicalTypeId.INT64;
    for (Optional<IntervalBound> bound : List.of(condition.gap(), condition.window())) {
      if (bound.isPresent() && bound.get().bound().type().id() != boundType) {
        return "a " + bound.get().bound().type().id() + " bound of " + type + " differences";
      }
    }
    PropertyExpression property = relProperty(info.rel(), condition.property());
    if (property == null || property.type().id() != type) {
      return "property " + condition.property() + " is not a column of every relationship table";
    }
    for (var propertyInfo : property.infos()) {
      if (!propertyInfo.exists()) {
        return "property " + condition.property() + " is not a column of every relationship table";
      }
    }
    return null;
  }

  private static PropertyExpression relProperty(RelExpression rel, String name) {
    for (PropertyExpression property : rel.properties()) {
      if (property.propertyName().equalsIgnoreCase(name)) {
        return property;
      }
    }
    return null;
  }

  // Forms.

  /** {@code all(i IN range(1, length(p) - 1) WHERE <atoms>)}, or null. */
  private static Pairwise pairwise(
      BoundExpression conjunct, RelExpression rel, RecursiveInfo info) {
    ScalarFunctionExpression all = function(conjunct, "ALL");
    if (all == null || all.children().size() != 2) {
      return null;
    }
    ScalarFunctionExpression range = function(all.children().get(0), "RANGE");
    if (range == null || range.children().size() != 2) {
      return null;
    }
    // range(1, length(p) - 1) pairs X[i + 1] with X[i]; range(2, length(p)) X[i] with X[i - 1].
    boolean fromTwo;
    if (isInteger(range.children().get(0), 1) && isLengthMinusOne(range.children().get(1), info)) {
      fromTwo = false;
    } else if (isInteger(range.children().get(0), 2) && isLength(range.children().get(1), info)) {
      fromTwo = true;
    } else {
      return null;
    }
    if (!(all.children().get(1) instanceof LambdaExpression lambda)
        || !lambda.isBound()
        || lambda.variables().size() != 1) {
      return null;
    }
    Index variable = new Index(lambda.variables().getFirst().uniqueName(), fromTwo);
    String property = null;
    LogicalTypeId type = null;
    Comparison order = null;
    IntervalBound gap = null;
    for (BoundExpression atom : PropertyCollector.splitOnAnd(lambda.body())) {
      Comparison comparison = comparison(atom);
      if (comparison == null) {
        return null;
      }
      BoundExpression left = atom.children().get(0);
      BoundExpression right = atom.children().get(1);
      Element l = element(left, rel, variable, info);
      Element r = element(right, rel, variable, info);
      if (l != null && r != null && l.property().equals(r.property()) && l.index() != r.index()) {
        if (order != null) {
          return null;
        }
        order = l.index() == NEXT ? comparison : comparison.flipped();
        if (!sameProperty(property, l.property())) {
          return null;
        }
        property = l.property();
        type = l.type();
        continue;
      }
      Difference difference = difference(left, rel, variable, info, NEXT, PREVIOUS);
      BoundExpression bound = bound(right);
      Comparison oriented = comparison;
      if (difference == null) {
        difference = difference(right, rel, variable, info, NEXT, PREVIOUS);
        bound = bound(left);
        oriented = comparison.flipped();
      }
      if (difference == null || bound == null || gap != null) {
        return null;
      }
      if (!sameProperty(property, difference.property())) {
        return null;
      }
      property = difference.property();
      type = difference.type();
      gap = new IntervalBound(oriented, bound);
    }
    if (property == null) {
      return null;
    }
    return new Pairwise(
        conjunct, property, type, Optional.ofNullable(order), Optional.ofNullable(gap));
  }

  /** {@code X[length(p)] - X[1] <op> <bound>} in either operand order, or null. */
  private static Window window(BoundExpression conjunct, RelExpression rel, RecursiveInfo info) {
    Comparison comparison = comparison(conjunct);
    if (comparison == null) {
      return null;
    }
    BoundExpression left = conjunct.children().get(0);
    BoundExpression right = conjunct.children().get(1);
    Difference difference = difference(left, rel, null, info, LAST, FIRST);
    BoundExpression bound = bound(right);
    if (difference == null) {
      difference = difference(right, rel, null, info, LAST, FIRST);
      bound = bound(left);
      comparison = comparison.flipped();
    }
    if (difference == null || bound == null) {
      return null;
    }
    return new Window(
        conjunct, difference.property(), difference.type(), new IntervalBound(comparison, bound));
  }

  private static boolean sameProperty(String known, String property) {
    return known == null || known.equals(property);
  }

  private static final int NEXT = 1;
  private static final int PREVIOUS = 2;
  private static final int LAST = 3;
  private static final int FIRST = 4;

  /**
   * {@code properties(rels(p), 'x')[k]}: the property, its type, and which element {@code k} is.
   */
  private record Element(String property, LogicalTypeId type, int index) {}

  private record Difference(String property, LogicalTypeId type) {}

  /**
   * The lambda variable of a pairwise form: {@code i} names the previous element and {@code i + 1}
   * the next one, or, {@code fromTwo}, {@code i - 1} the previous and {@code i} the next.
   */
  private record Index(String variable, boolean fromTwo) {}

  /** {@code X[a] - X[b]} with indexes {@code a} and {@code b}, or null. */
  private static Difference difference(
      BoundExpression expression,
      RelExpression rel,
      Index variable,
      RecursiveInfo info,
      int minuend,
      int subtrahend) {
    ScalarFunctionExpression minus = function(expression, "-");
    if (minus == null || minus.children().size() != 2) {
      return null;
    }
    Element a = element(minus.children().get(0), rel, variable, info);
    Element b = element(minus.children().get(1), rel, variable, info);
    if (a == null
        || b == null
        || a.index() != minuend
        || b.index() != subtrahend
        || !a.property().equals(b.property())) {
      return null;
    }
    return new Difference(a.property(), a.type());
  }

  /** The element {@code properties(rels(p), 'x')[k]} of the path over {@code rel}, or null. */
  private static Element element(
      BoundExpression expression, RelExpression rel, Index variable, RecursiveInfo info) {
    ScalarFunctionExpression extract = function(expression, "LIST_EXTRACT");
    if (extract == null || extract.children().size() != 2) {
      return null;
    }
    ScalarFunctionExpression properties = function(extract.children().get(0), "PROPERTIES");
    if (properties == null
        || properties.children().size() != 2
        || !(properties.children().get(1) instanceof LiteralExpression name)
        || !(name.value() instanceof BoundValue.StringValue text)) {
      return null;
    }
    ScalarFunctionExpression rels = function(properties.children().get(0), "RELS");
    if (rels == null
        || rels.children().size() != 1
        || !(rels.children().getFirst() instanceof PathExpression path)
        || !isPathOf(path, rel)) {
      return null;
    }
    int index = index(extract.children().get(1), variable, info);
    if (index == 0) {
      return null;
    }
    return new Element(text.render(), expression.type().id(), index);
  }

  /** A path of exactly one recursive relationship between its two nodes: {@code (a)-[*]-(b)}. */
  private static boolean isPathOf(PathExpression path, RelExpression rel) {
    return path.elements().size() == 3
        && path.elements().get(0) instanceof BoundExpression.NodeExpression
        && path.elements().get(1) instanceof RelExpression element
        && element.uniqueName().equals(rel.uniqueName())
        && path.elements().get(2) instanceof BoundExpression.NodeExpression;
  }

  /**
   * Which element an index names: {@link #NEXT}, {@link #PREVIOUS}, {@link #LAST}, {@link #FIRST}.
   */
  private static int index(BoundExpression index, Index variable, RecursiveInfo info) {
    if (variable != null) {
      String name = variable.variable();
      if (index instanceof VariableExpression v && v.uniqueName().equals(name)) {
        return variable.fromTwo() ? NEXT : PREVIOUS;
      }
      if (variable.fromTwo()) {
        ScalarFunctionExpression minus = function(index, "-");
        return minus != null
                && minus.children().size() == 2
                && isVariable(minus.children().get(0), name)
                && isInteger(minus.children().get(1), 1)
            ? PREVIOUS
            : 0;
      }
      ScalarFunctionExpression plus = function(index, "+");
      if (plus != null && plus.children().size() == 2) {
        BoundExpression a = plus.children().get(0);
        BoundExpression b = plus.children().get(1);
        if ((isVariable(a, name) && isInteger(b, 1)) || (isInteger(a, 1) && isVariable(b, name))) {
          return NEXT;
        }
      }
      return 0;
    }
    if (index instanceof PropertyExpression length
        && length.uniqueName().equals(info.length().uniqueName())) {
      return LAST;
    }
    return isInteger(index, 1) ? FIRST : 0;
  }

  private static boolean isVariable(BoundExpression expression, String variable) {
    return expression instanceof VariableExpression v && v.uniqueName().equals(variable);
  }

  /** {@code length(p)}: the length property. */
  private static boolean isLength(BoundExpression expression, RecursiveInfo info) {
    return expression instanceof PropertyExpression length
        && length.uniqueName().equals(info.length().uniqueName());
  }

  /** {@code length(p) - 1}: the length property minus the integer 1. */
  private static boolean isLengthMinusOne(BoundExpression expression, RecursiveInfo info) {
    ScalarFunctionExpression minus = function(expression, "-");
    return minus != null
        && minus.children().size() == 2
        && minus.children().get(0) instanceof PropertyExpression length
        && length.uniqueName().equals(info.length().uniqueName())
        && isInteger(minus.children().get(1), 1);
  }

  private static boolean isInteger(BoundExpression expression, long value) {
    return expression instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.IntegerValue integer
        && integer.type() == LogicalTypeId.INT64
        && integer.value() == value;
  }

  /**
   * A difference bound: an {@code INTERVAL} or {@code INT64} literal, or a parameter of either
   * type; {@link #declineReason} matches its type to the property's.
   */
  private static BoundExpression bound(BoundExpression expression) {
    if (expression instanceof LiteralExpression literal
        && (literal.value() instanceof BoundValue.IntervalValue
            || (literal.value() instanceof BoundValue.IntegerValue integer
                && integer.type() == LogicalTypeId.INT64))) {
      return expression;
    }
    if (expression instanceof BoundExpression.ParameterExpression parameter
        && (parameter.type().id() == LogicalTypeId.INTERVAL
            || parameter.type().id() == LogicalTypeId.INT64)) {
      return expression;
    }
    return null;
  }

  private static Comparison comparison(BoundExpression expression) {
    if (!(expression instanceof ScalarFunctionExpression) || expression.children().size() != 2) {
      return null;
    }
    ExpressionType type = expression.expressionType();
    if (type == ExpressionType.LESS_THAN) {
      return Comparison.LESS;
    }
    if (type == ExpressionType.LESS_THAN_EQUALS) {
      return Comparison.LESS_EQUALS;
    }
    if (type == ExpressionType.GREATER_THAN) {
      return Comparison.GREATER;
    }
    return type == ExpressionType.GREATER_THAN_EQUALS ? Comparison.GREATER_EQUALS : null;
  }

  private static ScalarFunctionExpression function(BoundExpression expression, String name) {
    return expression instanceof ScalarFunctionExpression function
            && function.overload().name().equals(name)
        ? function
        : null;
  }
}
