package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import java.util.ArrayList;
import java.util.List;

/**
 * Leaves out of a {@code WITH} the path values and recursive relationship values that it only
 * carries and nothing after it reads, so {@code MATCH p = … WITH * RETURN length(p)} tracks no
 * path, as {@code MATCH p = … RETURN length(p)} does not ({@code length} binds to the
 * relationship's length, not to the path value).
 *
 * <p>An item is left out when its part is not the last, the part's projection neither deduplicates
 * nor aggregates (either would read the value), the part's own predicate and order read it not, and
 * no reading clause, projection, order or predicate of a later part reads it. A later part with a
 * {@code CALL} keeps every item. At least one item stays.
 */
final class UnreadPathRewrite {

  private UnreadPathRewrite() {}

  /** {@code query} with every unread carried path value left out; the same object if none. */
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
    List<NormalizedQueryPart> parts = new ArrayList<>(single.queryParts());
    boolean changed = false;
    // Last part first: a later WITH that leaves an item out no longer reads it as a carry.
    for (int i = parts.size() - 2; i >= 0; i--) {
      List<BoundExpression> later = laterReads(parts, i);
      if (later == null) {
        continue;
      }
      NormalizedQueryPart rewritten = apply(parts.get(i), later);
      if (rewritten != parts.get(i)) {
        parts.set(i, rewritten);
        changed = true;
      }
    }
    return changed ? new NormalizedSingleQuery(parts, single.statementResult()) : single;
  }

  private static NormalizedQueryPart apply(NormalizedQueryPart part, List<BoundExpression> later) {
    BoundProjectionBody body = part.projectionBody();
    if (body.distinct() || body.hasAggregates()) {
      return part;
    }
    List<BoundExpression> readers = new ArrayList<>(later);
    readers.addAll(body.orderByExpressions());
    part.projectionBodyPredicate().ifPresent(readers::add);
    List<BoundExpression> kept = new ArrayList<>();
    for (BoundExpression item : body.projectionExpressions()) {
      if (!isPathValue(item) || readsAny(readers, item)) {
        kept.add(item);
      }
    }
    if (kept.size() == body.projectionExpressions().size() || kept.isEmpty()) {
      return part;
    }
    BoundProjectionBody narrowed =
        new BoundProjectionBody(
            false,
            kept,
            body.groupByExpressions(),
            body.aggregateExpressions(),
            body.orderByExpressions(),
            body.ascending(),
            body.skip(),
            body.limit());
    return new NormalizedQueryPart(part.readingClauses(), narrowed, part.projectionBodyPredicate());
  }

  private static boolean isPathValue(BoundExpression item) {
    return item instanceof PathExpression || item instanceof RelExpression rel && rel.isRecursive();
  }

  /** Every expression the parts after {@code index} evaluate; null when one has a {@code CALL}. */
  private static List<BoundExpression> laterReads(List<NormalizedQueryPart> parts, int index) {
    List<BoundExpression> result = new ArrayList<>();
    for (int i = index + 1; i < parts.size(); i++) {
      NormalizedQueryPart part = parts.get(i);
      for (BoundReadingClause reading : part.readingClauses()) {
        switch (reading) {
          case BoundMatchClause match -> match.predicate().ifPresent(result::add);
          case BoundUnwindClause unwind -> result.add(unwind.inExpression());
          case BoundCallClause _ -> {
            return null;
          }
        }
      }
      BoundProjectionBody body = part.projectionBody();
      result.addAll(body.projectionExpressions());
      result.addAll(body.orderByExpressions());
      part.projectionBodyPredicate().ifPresent(result::add);
    }
    return result;
  }

  private static boolean readsAny(List<BoundExpression> expressions, BoundExpression item) {
    for (BoundExpression expression : expressions) {
      if (reads(expression, item)) {
        return true;
      }
    }
    return false;
  }

  private static boolean reads(BoundExpression expression, BoundExpression item) {
    if (expression.uniqueName().equals(item.uniqueName())) {
      return true;
    }
    if (expression instanceof SubqueryExpression subquery
        && subquery.predicate() != null
        && reads(subquery.predicate(), item)) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (reads(child, item)) {
        return true;
      }
    }
    return false;
  }
}
