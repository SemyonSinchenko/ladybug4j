package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.util.ArrayList;
import java.util.List;

/**
 * The one typed expression description every variant is generated from. Built only through the
 * checked factory methods, so a tree that reaches an emitter is well typed. Literal values travel
 * in constant slots (see {@link StagePlan}); no value or identifier text ever enters generated
 * source.
 */
public sealed interface Expr {
  Type type();

  int scale();

  /** A column of the batch ({@code inner == false}) or of the driver's inner side. */
  record Col(int column, Type type, int scale, boolean inner) implements Expr {}

  /**
   * A literal; {@code DOUBLE} holds its raw bits in {@code value}, {@code DEC128} its two words.
   */
  record Lit(Type type, int scale, long value, long high) implements Expr {}

  record Arith(ArithOp op, Expr left, Expr right, Type type, int scale) implements Expr {}

  /** A {@code DEC64} rescaled to {@code scale}: up is checked, down rounds half away from zero. */
  record Rescale(Expr input, int scale) implements Expr {
    @Override
    public Type type() {
      return Type.DEC64;
    }
  }

  record Cmp(CmpOp op, Expr left, Expr right) implements Expr {
    @Override
    public Type type() {
      return Type.BOOL;
    }

    @Override
    public int scale() {
      return 0;
    }
  }

  record And(List<Expr> terms) implements Expr {
    @Override
    public Type type() {
      return Type.BOOL;
    }

    @Override
    public int scale() {
      return 0;
    }
  }

  /** {@code CASE WHEN whens[0] THEN thens[0] ... ELSE otherwise END}. */
  record Case(List<Expr> whens, List<Expr> thens, Expr otherwise, Type type, int scale)
      implements Expr {}

  enum ArithOp {
    ADD,
    SUB,
    MUL
  }

  enum CmpOp {
    LT,
    LE,
    GT,
    GE,
    EQ,
    NE;

    /** The comparison applied to the sign of a three-way comparison result. */
    boolean test(int comparison) {
      return switch (this) {
        case LT -> comparison < 0;
        case LE -> comparison <= 0;
        case GT -> comparison > 0;
        case GE -> comparison >= 0;
        case EQ -> comparison == 0;
        case NE -> comparison != 0;
      };
    }
  }

  static Col col(int column, Type type) {
    return col(column, type, 0);
  }

  static Col col(int column, Type type, int scale) {
    requireValue(type);
    return new Col(column, type, scale, false);
  }

  static Col inner(int column, Type type, int scale) {
    requireValue(type);
    return new Col(column, type, scale, true);
  }

  static Lit int64(long value) {
    return new Lit(Type.INT64, 0, value, 0);
  }

  static Lit float64(double value) {
    return new Lit(Type.DOUBLE, 0, Double.doubleToRawLongBits(value), 0);
  }

  static Lit dec64(long unscaled, int scale) {
    return new Lit(Type.DEC64, scale, unscaled, 0);
  }

  static Lit dec128(long high, long low, int scale) {
    return new Lit(Type.DEC128, scale, low, high);
  }

  static Lit timestamp(long micros) {
    return new Lit(Type.TIMESTAMP, 0, micros, 0);
  }

  static Lit interval(long micros) {
    return new Lit(Type.INTERVAL, 0, micros, 0);
  }

  static Expr arith(ArithOp op, Expr left, Expr right) {
    Type l = left.type();
    Type r = right.type();
    if (l == Type.TIMESTAMP || l == Type.INTERVAL) {
      if (l == Type.TIMESTAMP && r == Type.INTERVAL && op != ArithOp.MUL) {
        return new Arith(op, left, right, Type.TIMESTAMP, 0);
      }
      if (l == Type.TIMESTAMP && r == Type.TIMESTAMP && op == ArithOp.SUB) {
        return new Arith(op, left, right, Type.INTERVAL, 0);
      }
      if (l == Type.INTERVAL && r == Type.INTERVAL && op != ArithOp.MUL) {
        return new Arith(op, left, right, Type.INTERVAL, 0);
      }
      throw new IllegalArgumentException(op + " of " + l + " and " + r);
    }
    if (l != r) {
      throw new IllegalArgumentException(op + " of " + l + " and " + r);
    }
    return switch (l) {
      case INT64, DOUBLE -> new Arith(op, left, right, l, 0);
      case DEC64 -> {
        if (op == ArithOp.MUL) {
          int scale = left.scale() + right.scale();
          if (scale > 18) {
            throw new IllegalArgumentException("DEC64 product scale " + scale);
          }
          yield new Arith(op, left, right, l, scale);
        }
        requireSameScale(left, right);
        yield new Arith(op, left, right, l, left.scale());
      }
      case DEC128 -> {
        if (op == ArithOp.MUL) {
          throw new IllegalArgumentException("DEC128 multiplication is not in the spike grid");
        }
        requireSameScale(left, right);
        yield new Arith(op, left, right, l, left.scale());
      }
      case TIMESTAMP, INTERVAL, BOOL -> throw new IllegalArgumentException(op + " of " + l);
    };
  }

  static Expr rescale(Expr input, int scale) {
    if (input.type() != Type.DEC64 || scale < 0 || scale > 18) {
      throw new IllegalArgumentException("rescale of " + input.type() + " to " + scale);
    }
    return new Rescale(input, scale);
  }

  static Expr cmp(CmpOp op, Expr left, Expr right) {
    requireValue(left.type());
    if (left.type() != right.type()) {
      throw new IllegalArgumentException(op + " of " + left.type() + " and " + right.type());
    }
    requireSameScale(left, right);
    return new Cmp(op, left, right);
  }

  static Expr and(List<Expr> terms) {
    List<Expr> flat = new ArrayList<>();
    for (Expr term : terms) {
      if (term.type() != Type.BOOL) {
        throw new IllegalArgumentException("AND of " + term.type());
      }
      if (term instanceof And nested) {
        flat.addAll(nested.terms());
      } else {
        flat.add(term);
      }
    }
    if (flat.isEmpty()) {
      throw new IllegalArgumentException("empty AND");
    }
    return flat.size() == 1 ? flat.get(0) : new And(List.copyOf(flat));
  }

  static Expr caseOf(List<Expr> whens, List<Expr> thens, Expr otherwise) {
    if (whens.isEmpty() || whens.size() != thens.size()) {
      throw new IllegalArgumentException("CASE needs one THEN per WHEN");
    }
    for (Expr when : whens) {
      if (when.type() != Type.BOOL) {
        throw new IllegalArgumentException("CASE WHEN of " + when.type());
      }
    }
    requireValue(otherwise.type());
    for (Expr then : thens) {
      if (then.type() != otherwise.type()) {
        throw new IllegalArgumentException("CASE branches of " + then.type() + " and ELSE");
      }
      requireSameScale(then, otherwise);
    }
    return new Case(
        List.copyOf(whens), List.copyOf(thens), otherwise, otherwise.type(), otherwise.scale());
  }

  private static void requireValue(Type type) {
    if (type == Type.BOOL) {
      throw new IllegalArgumentException("BOOL is only a predicate result");
    }
  }

  private static void requireSameScale(Expr left, Expr right) {
    if (left.scale() != right.scale()) {
      throw new IllegalArgumentException("scales " + left.scale() + " and " + right.scale());
    }
  }
}
