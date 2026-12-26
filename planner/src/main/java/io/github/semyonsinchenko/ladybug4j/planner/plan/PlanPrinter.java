package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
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
import java.util.List;

/**
 * Deterministic plan text: native {@code LogicalOperator::toString} layout with structural operator
 * IDs, schemas by unique name, and alternatives, followed only when set by the rewrite fields (SIP,
 * chosen scan, pushed predicates) and estimates, so unrewritten planner output prints without them;
 * and native {@code LogicalPlanUtil::encodeJoin}.
 */
final class PlanPrinter {

  private PlanPrinter() {}

  /** {@code estimates} may be {@code null}. */
  static String explain(LogicalOperator root, PlanEstimates estimates) {
    StringBuilder out = new StringBuilder();
    explain(root, 0, new int[] {0}, estimates, out);
    return out.toString();
  }

  private static void explain(
      LogicalOperator operator,
      int depth,
      int[] nextId,
      PlanEstimates estimates,
      StringBuilder out) {
    String padding = " ".repeat(depth * 4);
    int id = nextId[0]++;
    out.append(padding)
        .append('#')
        .append(id)
        .append(' ')
        .append(operator.type().printName())
        .append('[')
        .append(operator.printExpressions())
        .append("]\n");
    out.append(padding).append("  schema: ").append(schema(operator.schema())).append('\n');
    if (!operator.alternatives().isEmpty()) {
      out.append(padding).append("  alternatives: ");
      List<PhysicalAlternative> alternatives = operator.alternatives();
      for (int i = 0; i < alternatives.size(); i++) {
        out.append(i == 0 ? "" : ", ").append(alternatives.get(i).render());
      }
      out.append('\n');
    }
    rewriteFields(operator, padding, out);
    if (estimates != null && estimates.has(id)) {
      out.append(padding)
          .append("  estimate: cardinality=")
          .append(estimates.cardinality(id))
          .append(" cost=")
          .append(estimates.cost(id))
          .append('\n');
    }
    List<LogicalOperator> children = operator.children();
    if (children.size() == 1) {
      explain(children.getFirst(), depth, nextId, estimates, out);
    } else {
      for (LogicalOperator child : children) {
        out.append(padding).append("CHILD:\n");
        explain(child, depth + 1, nextId, estimates, out);
      }
    }
  }

  /** The {@code sip:}, {@code scan:}, {@code predicates:}, and {@code limit:} lines when set. */
  private static void rewriteFields(LogicalOperator operator, String padding, StringBuilder out) {
    // The kinds an optional match adds; inner joins and regular operators print as
    // before.
    if (operator instanceof HashJoin join && join.joinType() != JoinType.INNER) {
      out.append(padding).append("  join: ").append(join.joinType().name()).append('\n');
    }
    if (operator instanceof HashJoin join && join.mark() != null) {
      out.append(padding).append("  mark: ").append(join.mark().render()).append('\n');
    }
    if (operator instanceof CrossProduct crossProduct
        && crossProduct.accumulateType() != AccumulateType.REGULAR) {
      out.append(padding)
          .append("  accumulate: ")
          .append(crossProduct.accumulateType().name())
          .append('\n');
    }
    if (operator instanceof Accumulate accumulate
        && accumulate.accumulateType() != AccumulateType.REGULAR) {
      out.append(padding)
          .append("  accumulate: ")
          .append(accumulate.accumulateType().name())
          .append('\n');
    }
    SipInfo sip =
        switch (operator) {
          case HashJoin join -> join.sipInfo();
          case Intersect intersect -> intersect.sipInfo();
          case ScanNodeTable _,
              Extend _,
              RecursiveExtend _,
              PathPropertyProbe _,
              NodeLabelFilter _,
              LogicalOperator.Unwind _,
              Flatten _,
              Filter _,
              Projection _,
              Aggregate _,
              Distinct _,
              OrderBy _,
              MultiplicityReducer _,
              Limit _,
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
              EmptyResult _ ->
              SipInfo.NONE;
        };
    if (!sip.equals(SipInfo.NONE)) {
      out.append(padding).append("  sip: ").append(sip.render()).append('\n');
    }
    List<PushedPredicate> pushed =
        switch (operator) {
          case ScanNodeTable scan -> {
            if (scan.scanType() != ScanNodeTableType.SCAN) {
              out.append(padding)
                  .append("  scan: ")
                  .append(
                      scan.primaryKeyScan()
                          .map(PrimaryKeyScan::render)
                          .orElse(scan.scanType().name()))
                  .append('\n');
            }
            yield scan.pushedPredicates();
          }
          case Extend extend -> extend.pushedPredicates();
          case NodeLabelFilter _,
              LogicalOperator.Unwind _,
              Flatten _,
              Filter _,
              Projection _,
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
              EmptyResult _ ->
              List.of();
        };
    if (operator instanceof Distinct distinct
        && (distinct.skip().isPresent() || distinct.limit().isPresent())) {
      out.append(padding).append("  limit:");
      distinct.skip().ifPresent(skip -> out.append(" skip=").append(skip));
      distinct.limit().ifPresent(limit -> out.append(" limit=").append(limit));
      out.append('\n');
    }
    if (!pushed.isEmpty()) {
      out.append(padding).append("  predicates: ");
      for (int i = 0; i < pushed.size(); i++) {
        out.append(i == 0 ? "" : "; ")
            .append(pushed.get(i).property().uniqueName())
            .append(": ")
            .append(pushed.get(i).conjunct().render());
      }
      out.append('\n');
    }
  }

  /** {@code g<pos>[flat|single]{in-scope unique names}} per group. */
  static String schema(Schema schema) {
    StringBuilder out = new StringBuilder();
    for (int pos = 0; pos < schema.groups().size(); pos++) {
      FactorizationGroup group = schema.group(pos);
      out.append(pos == 0 ? "" : " ").append('g').append(pos);
      if (group.singleState()) {
        out.append("(single)");
      } else if (group.flat()) {
        out.append("(flat)");
      }
      out.append('{');
      List<BoundExpression> inScope = schema.expressionsInScope(pos);
      for (int i = 0; i < inScope.size(); i++) {
        out.append(i == 0 ? "" : ",").append(inScope.get(i).uniqueName());
      }
      out.append('}');
    }
    return out.toString();
  }

  /**
   * Native {@code LogicalPlanUtil::encodeJoin}: only joins, lookups, extends, scans, and filters
   * show.
   */
  static String encodeJoin(LogicalOperator root) {
    StringBuilder out = new StringBuilder();
    encode(root, out);
    return out.toString();
  }

  private static void encode(LogicalOperator operator, StringBuilder out) {
    switch (operator) {
      case CrossProduct crossProduct -> {
        out.append("CP()");
        encodeChildren(crossProduct.children(), out);
      }
      case Intersect intersect -> {
        out.append("I(").append(intersect.intersectNodeId().render()).append(')');
        encodeChildren(intersect.children(), out);
      }
      case HashJoin hashJoin -> {
        out.append("HJ(").append(hashJoin.printExpressions()).append(')');
        encodeChildren(hashJoin.children(), out);
      }
      case Extend extend -> {
        out.append("E(").append(extend.nbrNode().render()).append(')');
        encode(extend.child(), out);
      }
      case ScanNodeTable scan ->
          out.append(scan.scanType() == ScanNodeTableType.SCAN ? "S" : "IndexScan")
              .append('(')
              .append(scan.node().internalId().rawVariableName())
              .append(')');
      case Filter filter -> {
        out.append("Filter()");
        encode(filter.child(), out);
      }
      case QueryPrimaryKeyLookup lookup -> {
        out.append("LKP(").append(lookup.printExpressions()).append(')');
        encode(lookup.child(), out);
      }
      case LogicalOperator.Union union -> {
        out.append("U()");
        encodeChildren(union.children(), out);
      }
      case NodeLabelFilter _,
          LogicalOperator.Unwind _,
          Flatten _,
          Projection _,
          Aggregate _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          Limit _,
          RecursiveExtend _,
          PathPropertyProbe _,
          SemiMasker _,
          Accumulate _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ -> {
        for (LogicalOperator child : operator.children()) {
          encode(child, out);
        }
      }
    }
  }

  private static void encodeChildren(List<LogicalOperator> children, StringBuilder out) {
    for (LogicalOperator child : children) {
      out.append('{');
      encode(child, out);
      out.append('}');
    }
  }
}
