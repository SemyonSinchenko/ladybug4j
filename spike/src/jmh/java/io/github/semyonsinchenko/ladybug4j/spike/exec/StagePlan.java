package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The analysis every backend shares: node numbers in evaluation order, literal constant slots, and
 * the referenced columns.
 *
 * <p>Node numbers follow column-at-a-time evaluation order: children left to right, then the node;
 * a {@code CASE} numbers {@code when[0], then[0], when[1], then[1], ..., else}, then itself. The
 * error-order protocol reports the error of the lowest-numbered failing node, at the lowest row
 * where that node fails. A backend may stop evaluating a row (or a chunk of rows) after recording
 * an error at node {@code n}: everything it skips has a higher number than {@code n} or was already
 * evaluated, so the reported error is unchanged.
 *
 * <p>Identity, not structure, keys every map. A tree may reuse one subexpression object in several
 * places (a column read twice), so the plan copies the tree first: every occurrence becomes its own
 * node, and every backend reads {@link #stage}, never the caller's tree.
 */
public final class StagePlan {
  final Stage stage;
  final List<Expr> nodes = new ArrayList<>();
  private final Map<Expr, Integer> numbers = new IdentityHashMap<>();
  private final Map<Expr, Integer> constantSlots = new IdentityHashMap<>();
  final long[] constants;
  final int[] columns;
  final int columnCount;

  public StagePlan(Stage stage) {
    stage = new Stage(stage.kind(), copy(stage.expr()), stage.driver(), stage.keyColumn());
    this.stage = stage;
    List<Long> values = new ArrayList<>();
    TreeSet<Integer> referenced = new TreeSet<>();
    number(stage.expr(), values, referenced);
    if (stage.driver() != Stage.Driver.ROWS) {
      referenced.add(stage.keyColumn());
    }
    constants = new long[values.size()];
    for (int i = 0; i < constants.length; i++) {
      constants[i] = values.get(i);
    }
    columns = referenced.stream().mapToInt(Integer::intValue).toArray();
    columnCount = referenced.isEmpty() ? 0 : referenced.last() + 1;
  }

  private static Expr copy(Expr expr) {
    return switch (expr) {
      case Expr.Col col -> new Expr.Col(col.column(), col.type(), col.scale(), col.inner());
      case Expr.Lit lit -> new Expr.Lit(lit.type(), lit.scale(), lit.value(), lit.high());
      case Expr.Arith a ->
          new Expr.Arith(a.op(), copy(a.left()), copy(a.right()), a.type(), a.scale());
      case Expr.Rescale r -> new Expr.Rescale(copy(r.input()), r.scale());
      case Expr.Cmp c -> new Expr.Cmp(c.op(), copy(c.left()), copy(c.right()));
      case Expr.And and -> new Expr.And(and.terms().stream().map(StagePlan::copy).toList());
      case Expr.Case c ->
          new Expr.Case(
              c.whens().stream().map(StagePlan::copy).toList(),
              c.thens().stream().map(StagePlan::copy).toList(),
              copy(c.otherwise()),
              c.type(),
              c.scale());
    };
  }

  private void number(Expr expr, List<Long> values, TreeSet<Integer> referenced) {
    switch (expr) {
      case Expr.Col col -> referenced.add(col.column());
      case Expr.Lit lit -> {
        constantSlots.put(lit, values.size());
        values.add(lit.value());
        if (lit.type() == Type.DEC128) {
          values.add(lit.high());
        }
      }
      case Expr.Arith arith -> {
        number(arith.left(), values, referenced);
        number(arith.right(), values, referenced);
      }
      case Expr.Rescale rescale -> number(rescale.input(), values, referenced);
      case Expr.Cmp cmp -> {
        number(cmp.left(), values, referenced);
        number(cmp.right(), values, referenced);
      }
      case Expr.And and -> {
        for (Expr term : and.terms()) {
          number(term, values, referenced);
        }
      }
      case Expr.Case c -> {
        for (int i = 0; i < c.whens().size(); i++) {
          number(c.whens().get(i), values, referenced);
          number(c.thens().get(i), values, referenced);
        }
        number(c.otherwise(), values, referenced);
      }
    }
    numbers.put(expr, nodes.size());
    nodes.add(expr);
  }

  /** The node's number in evaluation order. */
  int number(Expr expr) {
    Integer number = numbers.get(expr);
    if (number == null) {
      throw new IllegalArgumentException("not a node of this stage: " + expr);
    }
    return number;
  }

  /** The first constant slot of a literal ({@code DEC128}: low word, then high word). */
  int constantSlot(Expr.Lit lit) {
    Integer slot = constantSlots.get(lit);
    if (slot == null) {
      throw new IllegalArgumentException("not a literal of this stage: " + lit);
    }
    return slot;
  }

  int nodeCount() {
    return nodes.size();
  }
}
