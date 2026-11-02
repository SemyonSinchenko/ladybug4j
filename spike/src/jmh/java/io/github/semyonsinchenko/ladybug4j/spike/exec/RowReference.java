package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The semantic oracle: one row at a time, exact {@link BigInteger} arithmetic with explicit range
 * checks, SQL null propagation, and the error-order protocol of {@link StagePlan}. It shares no
 * code with the variants beyond buffer access, allocates freely, and is never timed. Every variant
 * must equal it before it is measured.
 */
public final class RowReference {
  private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger INT128_MIN = BigInteger.ONE.shiftLeft(127).negate();
  private static final BigInteger INT128_MAX =
      BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);

  /**
   * The expected outcome of one batch: selected positions ({@code FILTER}), the value of every
   * selected row by row ({@code PROJECT}; {@code null} for SQL NULL and for unselected rows), or a
   * count. {@code BigInteger} holds every integral and decimal type, {@code Double} holds {@code
   * DOUBLE}.
   */
  public record Result(int[] positions, Object[] values, long count) {}

  private final StagePlan plan;
  private Batch batch;
  private long row;
  private long inner;
  private int failedNode;

  public RowReference(Stage stage) {
    this.plan = new StagePlan(stage);
  }

  Stage stage() {
    return plan.stage;
  }

  public Result evaluate(Batch batch) {
    this.batch = batch;
    int bestNode = Integer.MAX_VALUE;
    long bestRow = Long.MAX_VALUE;
    List<Integer> positions = new ArrayList<>();
    Object[] values = new Object[batch.rowCount];
    long count = 0;
    Map<Long, Long> buildRows = plan.stage.driver() == Stage.Driver.PROBE ? buildRows(batch) : null;
    for (int r = 0; r < batch.rowCount; r++) {
      if (!batch.selection.contains(r, batch.rowCount)) {
        continue;
      }
      row = r;
      switch (plan.stage.driver()) {
        case ROWS -> {
          Object value = evaluateRow();
          if (value == FAILED) {
            if (failedNode < bestNode || (failedNode == bestNode && r < bestRow)) {
              bestNode = failedNode;
              bestRow = r;
            }
          } else if (plan.stage.kind() == Stage.Kind.PROJECT) {
            values[r] = value;
          } else if (Boolean.TRUE.equals(value)) {
            positions.add(r);
            count++;
          }
        }
        case CSR -> {
          Column sources = batch.columns[plan.stage.keyColumn()];
          if (!sources.isValid(r)) {
            continue;
          }
          long begin = Mem.i64(batch.csrOffsets, sources.getLong(r));
          long end = Mem.i64(batch.csrOffsets, sources.getLong(r) + 1);
          for (long edge = begin; edge < end; edge++) {
            inner = edge;
            Object value = evaluateRow();
            if (value == FAILED) {
              if (failedNode < bestNode || (failedNode == bestNode && edge < bestRow)) {
                bestNode = failedNode;
                bestRow = edge;
              }
            } else if (Boolean.TRUE.equals(value)) {
              count++;
            }
          }
        }
        case PROBE -> {
          Column key = batch.columns[plan.stage.keyColumn()];
          if (!key.isValid(r)) {
            continue;
          }
          Long buildRow = buildRows.get(key.getLong(r));
          if (buildRow == null) {
            continue;
          }
          inner = buildRow;
          Object value = evaluateRow();
          if (value == FAILED) {
            if (failedNode < bestNode || (failedNode == bestNode && r < bestRow)) {
              bestNode = failedNode;
              bestRow = r;
            }
          } else if (Boolean.TRUE.equals(value)) {
            count++;
          }
        }
      }
    }
    if (bestNode != Integer.MAX_VALUE) {
      throw new EvaluationException(bestNode, Math.toIntExact(bestRow));
    }
    return new Result(positions.stream().mapToInt(Integer::intValue).toArray(), values, count);
  }

  private static Map<Long, Long> buildRows(Batch batch) {
    Map<Long, Long> rows = new HashMap<>();
    for (long slot = 0; slot <= batch.hashMask; slot++) {
      long key = Mem.i64(batch.hashKeys, slot);
      if (key != Batch.EMPTY_KEY && rows.put(key, Mem.i64(batch.hashRows, slot)) != null) {
        throw new IllegalArgumentException("duplicate build key " + key);
      }
    }
    return rows;
  }

  private static final Object FAILED = new Object();

  private static final class RowFailure extends RuntimeException {
    RowFailure() {
      super(null, null, false, false);
    }
  }

  private Object evaluateRow() {
    try {
      return eval(plan.stage.expr());
    } catch (RowFailure failure) {
      return FAILED;
    }
  }

  private Object fail(Expr node) {
    failedNode = plan.number(node);
    throw new RowFailure();
  }

  private Object eval(Expr expr) {
    return switch (expr) {
      case Expr.Col col -> read(col);
      case Expr.Lit lit -> literal(lit);
      case Expr.Arith arith -> arith(arith);
      case Expr.Rescale rescale -> rescale(rescale);
      case Expr.Cmp cmp -> compare(cmp);
      case Expr.And and -> {
        for (Expr term : and.terms()) {
          if (!Boolean.TRUE.equals(eval(term))) {
            yield Boolean.FALSE;
          }
        }
        yield Boolean.TRUE;
      }
      case Expr.Case c -> {
        for (int i = 0; i < c.whens().size(); i++) {
          if (Boolean.TRUE.equals(eval(c.whens().get(i)))) {
            yield eval(c.thens().get(i));
          }
        }
        yield eval(c.otherwise());
      }
    };
  }

  private Object read(Expr.Col col) {
    Column column = batch.columns[col.column()];
    long index = column.offset + (col.inner() ? inner : row);
    if (!Mem.bit(column.validity, index)) {
      return null;
    }
    return switch (col.type()) {
      case DOUBLE -> Mem.f64(column.data, index);
      case DEC128 -> int128(Mem.hi128(column.data, index), Mem.lo128(column.data, index));
      case INT64, DEC64, TIMESTAMP, INTERVAL -> BigInteger.valueOf(Mem.i64(column.data, index));
      case BOOL -> throw new IllegalStateException("BOOL column");
    };
  }

  private static Object literal(Expr.Lit lit) {
    return switch (lit.type()) {
      case DOUBLE -> Double.longBitsToDouble(lit.value());
      case DEC128 -> int128(lit.high(), lit.value());
      case INT64, DEC64, TIMESTAMP, INTERVAL -> BigInteger.valueOf(lit.value());
      case BOOL -> throw new IllegalStateException("BOOL literal");
    };
  }

  static BigInteger int128(long high, long low) {
    return BigInteger.valueOf(high).shiftLeft(64).or(new BigInteger(Long.toUnsignedString(low)));
  }

  private Object arith(Expr.Arith arith) {
    Object left = eval(arith.left());
    Object right = eval(arith.right());
    if (left == null || right == null) {
      return null;
    }
    if (arith.type() == Type.DOUBLE) {
      double l = (Double) left;
      double r = (Double) right;
      return switch (arith.op()) {
        case ADD -> l + r;
        case SUB -> l - r;
        case MUL -> l * r;
      };
    }
    BigInteger l = (BigInteger) left;
    BigInteger r = (BigInteger) right;
    BigInteger result =
        switch (arith.op()) {
          case ADD -> l.add(r);
          case SUB -> l.subtract(r);
          case MUL -> l.multiply(r);
        };
    return checkRange(arith, result);
  }

  private Object checkRange(Expr node, BigInteger value) {
    boolean wide = node.type() == Type.DEC128;
    BigInteger min = wide ? INT128_MIN : LONG_MIN;
    BigInteger max = wide ? INT128_MAX : LONG_MAX;
    if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
      return fail(node);
    }
    return value;
  }

  private Object rescale(Expr.Rescale rescale) {
    Object input = eval(rescale.input());
    if (input == null) {
      return null;
    }
    BigDecimal value = new BigDecimal((BigInteger) input, rescale.input().scale());
    BigInteger result = value.setScale(rescale.scale(), RoundingMode.HALF_UP).unscaledValue();
    return checkRange(rescale, result);
  }

  @SuppressWarnings("unchecked")
  private Object compare(Expr.Cmp cmp) {
    Object left = eval(cmp.left());
    Object right = eval(cmp.right());
    if (left == null || right == null) {
      return null;
    }
    if (left instanceof Double l) {
      double r = (Double) right;
      return switch (cmp.op()) {
        case LT -> l < r;
        case LE -> l <= r;
        case GT -> l > r;
        case GE -> l >= r;
        case EQ -> l == r;
        case NE -> l != r;
      };
    }
    return cmp.op().test(((Comparable<Object>) left).compareTo(right));
  }
}
