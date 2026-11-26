package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.util.List;

/**
 * Emits the Java source of a fused stage from a {@link StagePlan}, for {@link SourceCompiler}. The
 * source holds no value, identifier, or user text: only node numbers, column numbers, constant slot
 * numbers, powers of ten derived from decimal scales, and fixed templates.
 *
 * <p>The class has one method per (null flavor, selection form); {@code run} chooses one per batch
 * from the exact batch facts. Splitting keeps each method far below the JIT's huge-method limit.
 * The scalar body keeps every intermediate in locals; on an overflow it records the row for the
 * node if it is the node's first and skips the rest of the row ({@link StagePlan} explains why that
 * preserves the error order).
 *
 * <p>With vector blocks (variant 3), the null-free and nullable ALL and BITMASK methods process
 * full blocks of {@code LongVector} lanes, and fall back to the scalar body for the batch tail and
 * for any block in which a checked operation overflows on a reached lane. INDEXED selections and
 * stages that are not {@link #vectorizable} use the scalar methods.
 *
 * <p>The adaptive form ({@link Variant#ADAPTIVE}) has both the vector and the scalar methods and
 * chooses per batch from the exact selected fraction: vector blocks when at least {@link
 * #ADAPTIVE_VECTOR_MIN_PERCENT} % of the rows are selected, the scalar loop otherwise.
 */
public final class JavaEmitter {
  static final String PACKAGE = "io.github.semyonsinchenko.ladybug4j.spike.exec.gen";

  private final StagePlan plan;
  private final KernelForm form;
  private final boolean vectorBlocks;
  private final boolean adaptive;

  /**
   * The selected fraction from which the adaptive form uses vector blocks. A fixed rule for the
   * session; the sweeps measure where the crossover really is (design D8, K7).
   */
  static final int ADAPTIVE_VECTOR_MIN_PERCENT = 25;

  private final StringBuilder out = new StringBuilder();
  private boolean nullable;
  private String index;
  private String unit;
  private String errorRow;

  private JavaEmitter(StagePlan plan, KernelForm form, boolean vectorBlocks, boolean adaptive) {
    this.plan = plan;
    this.form = form;
    this.vectorBlocks = (vectorBlocks || adaptive) && vectorizable(plan.stage);
    this.adaptive = adaptive && this.vectorBlocks;
  }

  /** The source of class {@code className} in {@link #PACKAGE}. */
  public static String emit(
      StagePlan plan, String className, KernelForm form, boolean vectorBlocks) {
    return emit(plan, className, form, vectorBlocks, false);
  }

  /** As {@link #emit(StagePlan, String, KernelForm, boolean)}, optionally in the adaptive form. */
  public static String emit(
      StagePlan plan, String className, KernelForm form, boolean vectorBlocks, boolean adaptive) {
    return new JavaEmitter(plan, form, vectorBlocks, adaptive).emitClass(className);
  }

  /**
   * Whether variant 3 has a vector form for the stage: a {@code ROWS} filter or projection over
   * one-word types whose nodes are columns, literals, checked {@code ADD}/{@code SUB} of integers,
   * {@code DOUBLE} arithmetic, comparisons, and {@code AND}.
   */
  public static boolean vectorizable(Stage stage) {
    return stage.driver() == Stage.Driver.ROWS
        && stage.kind() != Stage.Kind.COUNT
        && vectorizable(stage.expr());
  }

  private static boolean vectorizable(Expr expr) {
    return switch (expr) {
      case Expr.Col col -> col.type() != Type.DEC128 && !col.inner();
      case Expr.Lit lit -> lit.type() != Type.DEC128;
      case Expr.Arith a ->
          a.type() != Type.DEC128
              && (a.type() == Type.DOUBLE || a.op() != Expr.ArithOp.MUL)
              && vectorizable(a.left())
              && vectorizable(a.right());
      case Expr.Cmp c -> vectorizable(c.left()) && vectorizable(c.right());
      case Expr.And and -> and.terms().stream().allMatch(JavaEmitter::vectorizable);
      case Expr.Rescale r -> false;
      case Expr.Case c -> false;
    };
  }

  private String emitClass(String className) {
    line("package " + PACKAGE + ";");
    line("import java.lang.foreign.MemorySegment;");
    line("import java.nio.ByteOrder;");
    line("import io.github.semyonsinchenko.ladybug4j.spike.exec.Batch;");
    line("import io.github.semyonsinchenko.ladybug4j.spike.exec.FusedStage;");
    line("import io.github.semyonsinchenko.ladybug4j.spike.exec.Kernels;");
    line("import io.github.semyonsinchenko.ladybug4j.spike.exec.Mem;");
    line("import io.github.semyonsinchenko.ladybug4j.spike.exec.StageArgs;");
    if (vectorBlocks) {
      line("import jdk.incubator.vector.DoubleVector;");
      line("import jdk.incubator.vector.LongVector;");
      line("import jdk.incubator.vector.VectorMask;");
      line("import jdk.incubator.vector.VectorOperators;");
      line("import jdk.incubator.vector.VectorSpecies;");
    }
    line("public final class " + className + " implements FusedStage {");
    if (vectorBlocks) {
      line("private static final VectorSpecies L = LongVector.SPECIES_PREFERRED;");
      line("private static final VectorSpecies D = DoubleVector.SPECIES_PREFERRED;");
    }
    line("public int run(StageArgs a) {");
    for (boolean flavorNullable : new boolean[] {false, true}) {
      String suffix = flavorNullable ? "Nulls" : "NoNulls";
      line(flavorNullable ? "{" : "if (a.noNulls) {");
      if (adaptive) {
        line("if (a.selKind == 1) return indexed" + suffix + "(a);");
        line(
            "if ((long) a.selCount * 100L >= (long) a.rowCount * "
                + ADAPTIVE_VECTOR_MIN_PERCENT
                + "L) return vector"
                + suffix
                + "(a);");
        line("if (a.selKind == 0) return all" + suffix + "(a);");
        line("return bitmask" + suffix + "(a);");
      } else if (vectorBlocks) {
        line("if (a.selKind != 1) return vector" + suffix + "(a);");
        line("return indexed" + suffix + "(a);");
      } else {
        line("if (a.selKind == 0) return all" + suffix + "(a);");
        line("if (a.selKind == 1) return indexed" + suffix + "(a);");
        line("return bitmask" + suffix + "(a);");
      }
      line("}");
    }
    line("}");
    for (boolean flavorNullable : new boolean[] {false, true}) {
      nullable = flavorNullable;
      String suffix = flavorNullable ? "Nulls" : "NoNulls";
      if (vectorBlocks) {
        emitVectorMethod("vector" + suffix);
        emitScalarMethod("indexed" + suffix, Selection.INDEXED);
        if (adaptive) {
          emitScalarMethod("all" + suffix, Selection.ALL);
          emitScalarMethod("bitmask" + suffix, Selection.BITMASK);
        }
      } else {
        emitScalarMethod("all" + suffix, Selection.ALL);
        emitScalarMethod("indexed" + suffix, Selection.INDEXED);
        emitScalarMethod("bitmask" + suffix, Selection.BITMASK);
      }
    }
    line("}");
    return out.toString();
  }

  private void emitPrologue() {
    for (int column : plan.columns) {
      line("MemorySegment d" + column + " = a.data[" + column + "];");
      line("long o" + column + " = a.rowOffset[" + column + "];");
      if (nullable) {
        line("MemorySegment v" + column + " = a.validity[" + column + "];");
      }
    }
    for (int slot = 0; slot < plan.constants.length; slot++) {
      line("long k" + slot + " = a.constants[" + slot + "];");
    }
    for (Expr node : plan.nodes) {
      if (node instanceof Expr.Lit lit && lit.type() == Type.DOUBLE) {
        int slot = plan.constantSlot(lit);
        line("double f" + slot + " = Double.longBitsToDouble(k" + slot + ");");
      }
    }
    line("int[] err = a.errorRow;");
    line("int n = a.rowCount;");
    line("int count = 0;");
    switch (plan.stage.kind()) {
      case FILTER -> line("int[] out = a.outPositions;");
      case PROJECT -> {
        line("MemorySegment outD = a.outData;");
        line("long outO = a.outOffset;");
        if (nullable) {
          line("MemorySegment outV = a.outValidity;");
        }
      }
      case COUNT -> {}
    }
    switch (plan.stage.driver()) {
      case ROWS -> {}
      case CSR -> {
        line("MemorySegment csr = a.csrOffsets;");
      }
      case PROBE -> {
        line("MemorySegment hashKeys = a.hashKeys;");
        line("MemorySegment hashRows = a.hashRows;");
        line("long hashMask = a.hashMask;");
      }
    }
  }

  private void emitScalarMethod(String name, int selectionKind) {
    line("private static int " + name + "(StageArgs a) {");
    emitPrologue();
    switch (selectionKind) {
      case Selection.ALL -> line("rows: for (int row = 0; row < n; row++) {");
      case Selection.INDEXED -> {
        line("int[] positions = a.selPositions;");
        line("int selected = a.selCount;");
        line("rows: for (int k = 0; k < selected; k++) {");
        line("int row = positions[k];");
      }
      case Selection.BITMASK -> {
        line("long[] words = a.selWords;");
        line("int wordCount = (n + 63) >>> 6;");
        line("for (int w = 0; w < wordCount; w++) {");
        line("long bits = words[w];");
        line("rows: while (bits != 0L) {");
        line("int row = (w << 6) + Long.numberOfTrailingZeros(bits);");
        line("bits &= bits - 1L;");
      }
      default -> throw new IllegalArgumentException("selection kind " + selectionKind);
    }
    emitDriverBody();
    line("}");
    if (selectionKind == Selection.BITMASK) {
      line("}");
    }
    line("return count;");
    line("}");
  }

  /** The driver's per-row work around the expression body; {@code row} is the batch row. */
  private void emitDriverBody() {
    switch (plan.stage.driver()) {
      case ROWS -> {
        index = null;
        unit = "rows";
        errorRow = "row";
        emitBody();
      }
      case CSR -> {
        int key = plan.stage.keyColumn();
        if (nullable) {
          line("if (!(" + loadBit("v" + key, "o" + key + " + row") + ")) continue rows;");
        }
        line("long source = " + loadLong("d" + key, "o" + key + " + row") + ";");
        line("long begin = " + loadLong("csr", "source") + ";");
        line("long end = " + loadLong("csr", "source + 1") + ";");
        line("edges: for (long edge = begin; edge < end; edge++) {");
        index = "edge";
        unit = "edges";
        errorRow = "(int) edge";
        emitBody();
        line("}");
      }
      case PROBE -> {
        int key = plan.stage.keyColumn();
        if (nullable) {
          line("if (!(" + loadBit("v" + key, "o" + key + " + row") + ")) continue rows;");
        }
        line("long key = " + loadLong("d" + key, "o" + key + " + row") + ";");
        line("if (key == Batch.EMPTY_KEY) continue rows;");
        line("long slot = Kernels.hash(key) & hashMask;");
        line("long inner = -1L;");
        line("while (true) {");
        line("long slotKey = " + loadLong("hashKeys", "slot") + ";");
        line("if (slotKey == key) { inner = " + loadLong("hashRows", "slot") + "; break; }");
        line("if (slotKey == Batch.EMPTY_KEY) break;");
        line("slot = (slot + 1L) & hashMask;");
        line("}");
        line("if (inner < 0L) continue rows;");
        index = "inner";
        unit = "rows";
        errorRow = "row";
        emitBody();
      }
    }
  }

  private void emitBody() {
    Val result = emit(plan.stage.expr());
    switch (plan.stage.kind()) {
      case FILTER -> line("if (" + result.a + ") out[count++] = row;");
      case COUNT -> line("if (" + result.a + ") count++;");
      case PROJECT -> {
        String position = "outO + row";
        String store =
            switch (plan.stage.expr().type()) {
              case DOUBLE -> "Mem.setF64(outD, " + position + ", " + result.a + ");";
              case DEC128 ->
                  "Mem.set128(outD, " + position + ", " + result.a + ", " + result.b + ");";
              default -> "Mem.setI64(outD, " + position + ", " + result.a + ");";
            };
        if (nullable) {
          line("if (" + result.valid + ") " + store);
          line("Mem.setBit(outV, " + position + ", " + result.valid + ");");
        } else {
          line(store);
        }
      }
    }
  }

  /** A node's value in locals: {@code a} is the value (high word of DEC128, truth of BOOL). */
  private record Val(String valid, String a, String b) {}

  private Val emit(Expr expr) {
    int node = plan.number(expr);
    return switch (expr) {
      case Expr.Col col -> {
        String at = "o" + col.column() + " + " + (col.inner() ? index : "row");
        String data = "d" + col.column();
        String valid = "true";
        if (nullable) {
          valid = "n" + node;
          line("boolean " + valid + " = " + loadBit("v" + col.column(), at) + ";");
        }
        yield switch (col.type()) {
          case DOUBLE -> {
            line("double x" + node + " = " + loadDouble(data, at) + ";");
            yield new Val(valid, "x" + node, null);
          }
          case DEC128 -> {
            line("long l" + node + " = " + load128(data, at, false) + ";");
            line("long h" + node + " = " + load128(data, at, true) + ";");
            yield new Val(valid, "h" + node, "l" + node);
          }
          default -> {
            line("long x" + node + " = " + loadLong(data, at) + ";");
            yield new Val(valid, "x" + node, null);
          }
        };
      }
      case Expr.Lit lit -> {
        int slot = plan.constantSlot(lit);
        yield switch (lit.type()) {
          case DOUBLE -> new Val("true", "f" + slot, null);
          case DEC128 -> new Val("true", "k" + (slot + 1), "k" + slot);
          default -> new Val("true", "k" + slot, null);
        };
      }
      case Expr.Arith arith -> emitArith(arith, node);
      case Expr.Rescale rescale -> emitRescale(rescale, node);
      case Expr.Cmp cmp -> {
        Val left = emit(cmp.left());
        Val right = emit(cmp.right());
        String test;
        if (cmp.left().type() == Type.DEC128) {
          test =
              "Kernels.compare128("
                  + left.a
                  + ", "
                  + left.b
                  + ", "
                  + right.a
                  + ", "
                  + right.b
                  + ") "
                  + operator(cmp.op())
                  + " 0";
        } else {
          test = left.a + " " + operator(cmp.op()) + " " + right.a;
        }
        line(
            "boolean t" + node + " = " + and(and(left.valid, right.valid), "(" + test + ")") + ";");
        yield new Val("true", "t" + node, null);
      }
      case Expr.And and -> {
        line("boolean t" + node + " = false;");
        List<Expr> terms = and.terms();
        for (Expr term : terms) {
          Val value = emit(term);
          line("if (" + value.a + ") {");
        }
        line("t" + node + " = true;");
        for (int i = 0; i < terms.size(); i++) {
          line("}");
        }
        yield new Val("true", "t" + node, null);
      }
      case Expr.Case c -> emitCase(c, node);
    };
  }

  private Val emitArith(Expr.Arith arith, int node) {
    Val left = emit(arith.left());
    Val right = emit(arith.right());
    String valid = and(left.valid, right.valid);
    if (arith.type() == Type.DOUBLE) {
      String op =
          switch (arith.op()) {
            case ADD -> form == KernelForm.CALL ? "Kernels.addDouble" : "+";
            case SUB -> form == KernelForm.CALL ? "Kernels.subDouble" : "-";
            case MUL -> form == KernelForm.CALL ? "Kernels.mulDouble" : "*";
          };
      String value =
          form == KernelForm.CALL
              ? op + "(" + left.a + ", " + right.a + ")"
              : left.a + " " + op + " " + right.a;
      line("double x" + node + " = " + value + ";");
      return new Val(validLocal(node, valid), "x" + node, null);
    }
    String validName = validLocal(node, valid);
    if (arith.type() == Type.DEC128) {
      String name = arith.op() == Expr.ArithOp.ADD ? "add128" : "sub128";
      line("long l" + node + " = 0L;");
      line("long h" + node + " = 0L;");
      open(validName);
      if (form == KernelForm.CALL) {
        line("l" + node + " = Kernels." + name + "Low(" + left.b + ", " + right.b + ");");
        line(
            "h"
                + node
                + " = Kernels."
                + name
                + "High("
                + left.a
                + ", "
                + left.b
                + ", "
                + right.a
                + ", "
                + right.b
                + ");");
        fail("Kernels." + name + "Overflows(" + left.a + ", " + right.a + ", h" + node + ")", node);
      } else if (arith.op() == Expr.ArithOp.ADD) {
        line("l" + node + " = " + left.b + " + " + right.b + ";");
        line(
            "h"
                + node
                + " = "
                + left.a
                + " + "
                + right.a
                + " + (Long.compareUnsigned(l"
                + node
                + ", "
                + left.b
                + ") < 0 ? 1L : 0L);");
        fail("((" + left.a + " ^ h" + node + ") & (" + right.a + " ^ h" + node + ")) < 0L", node);
      } else {
        line("l" + node + " = " + left.b + " - " + right.b + ";");
        line(
            "h"
                + node
                + " = "
                + left.a
                + " - "
                + right.a
                + " - (Long.compareUnsigned("
                + left.b
                + ", "
                + right.b
                + ") < 0 ? 1L : 0L);");
        fail("((" + left.a + " ^ " + right.a + ") & (" + left.a + " ^ h" + node + ")) < 0L", node);
      }
      close(validName);
      return new Val(validName, "h" + node, "l" + node);
    }
    line("long x" + node + " = 0L;");
    open(validName);
    String r = "x" + node;
    String l = left.a;
    String rr = right.a;
    if (form == KernelForm.CALL) {
      String name =
          switch (arith.op()) {
            case ADD -> "add";
            case SUB -> "sub";
            case MUL -> "mul";
          };
      line(r + " = Kernels." + name + "(" + l + ", " + rr + ");");
      fail("Kernels." + name + "Overflows(" + l + ", " + rr + ", " + r + ")", node);
    } else {
      switch (arith.op()) {
        case ADD -> {
          line(r + " = " + l + " + " + rr + ";");
          fail("((" + l + " ^ " + r + ") & (" + rr + " ^ " + r + ")) < 0L", node);
        }
        case SUB -> {
          line(r + " = " + l + " - " + rr + ";");
          fail("((" + l + " ^ " + rr + ") & (" + l + " ^ " + r + ")) < 0L", node);
        }
        case MUL -> {
          line(r + " = " + l + " * " + rr + ";");
          fail("Math.multiplyHigh(" + l + ", " + rr + ") != (" + r + " >> 63)", node);
        }
      }
    }
    close(validName);
    return new Val(validName, r, null);
  }

  private Val emitRescale(Expr.Rescale rescale, int node) {
    Val input = emit(rescale.input());
    int from = rescale.input().scale();
    int to = rescale.scale();
    if (from == to) {
      return input;
    }
    String validName = validLocal(node, input.valid);
    String r = "x" + node;
    line("long " + r + " = 0L;");
    open(validName);
    if (to > from) {
      String factor = Kernels.POWERS_OF_TEN[to - from] + "L";
      if (form == KernelForm.CALL) {
        line(r + " = Kernels.mul(" + input.a + ", " + factor + ");");
        fail("Kernels.mulOverflows(" + input.a + ", " + factor + ", " + r + ")", node);
      } else {
        line(r + " = " + input.a + " * " + factor + ";");
        fail("Math.multiplyHigh(" + input.a + ", " + factor + ") != (" + r + " >> 63)", node);
      }
    } else {
      String divisor = Kernels.POWERS_OF_TEN[from - to] + "L";
      if (form == KernelForm.CALL) {
        line(r + " = Kernels.rescaleDown(" + input.a + ", " + divisor + ");");
      } else {
        String q = "q" + node;
        String m = "m" + node;
        line("long " + q + " = " + input.a + " / " + divisor + ";");
        line("long " + m + " = " + input.a + " - " + q + " * " + divisor + ";");
        line(
            "if (("
                + m
                + " < 0L ? -"
                + m
                + " * 2L : "
                + m
                + " * 2L) >= "
                + divisor
                + ") "
                + q
                + " += "
                + input.a
                + " < 0L ? -1L : 1L;");
        line(r + " = " + q + ";");
      }
    }
    close(validName);
    return new Val(validName, r, null);
  }

  private Val emitCase(Expr.Case c, int node) {
    boolean wide = c.type() == Type.DEC128;
    String kind = c.type() == Type.DOUBLE ? "double" : "long";
    String zero = c.type() == Type.DOUBLE ? "0.0" : "0L";
    line(kind + " x" + node + " = " + zero + ";");
    if (wide) {
      line("long l" + node + " = 0L;");
    }
    line("boolean n" + node + " = false;");
    int depth = 0;
    for (int i = 0; i < c.whens().size(); i++) {
      Val when = emit(c.whens().get(i));
      line("if (" + when.a + ") {");
      assignCase(node, emit(c.thens().get(i)), wide);
      line("} else {");
      depth++;
    }
    assignCase(node, emit(c.otherwise()), wide);
    for (int i = 0; i < depth; i++) {
      line("}");
    }
    return new Val(nullable ? "n" + node : "true", "x" + node, wide ? "l" + node : null);
  }

  private void assignCase(int node, Val value, boolean wide) {
    line("x" + node + " = " + value.a + ";");
    if (wide) {
      line("l" + node + " = " + value.b + ";");
    }
    line("n" + node + " = " + value.valid + ";");
  }

  /** The validity of a node as a local, or {@code "true"} in the null-free flavor. */
  private String validLocal(int node, String valid) {
    if (valid.equals("true")) {
      return "true";
    }
    line("boolean n" + node + " = " + valid + ";");
    return "n" + node;
  }

  private void open(String valid) {
    if (!valid.equals("true")) {
      line("if (" + valid + ") {");
    }
  }

  private void close(String valid) {
    if (!valid.equals("true")) {
      line("}");
    }
  }

  private void fail(String condition, int node) {
    line("if (" + condition + ") {");
    line("if (err[" + node + "] < 0) err[" + node + "] = " + errorRow + ";");
    line("continue " + unit + ";");
    line("}");
  }

  private static String and(String left, String right) {
    if (left.equals("true")) {
      return right;
    }
    if (right.equals("true")) {
      return left;
    }
    return left + " && " + right;
  }

  private static String operator(Expr.CmpOp op) {
    return switch (op) {
      case LT -> "<";
      case LE -> "<=";
      case GT -> ">";
      case GE -> ">=";
      case EQ -> "==";
      case NE -> "!=";
    };
  }

  private String loadLong(String segment, String index) {
    return form == KernelForm.CALL
        ? "Mem.i64(" + segment + ", " + index + ")"
        : segment + ".get(Mem.LONG_LE, (" + index + ") << 3)";
  }

  private String loadDouble(String segment, String index) {
    return form == KernelForm.CALL
        ? "Mem.f64(" + segment + ", " + index + ")"
        : segment + ".get(Mem.DOUBLE_LE, (" + index + ") << 3)";
  }

  private String load128(String segment, String index, boolean high) {
    if (form == KernelForm.CALL) {
      return (high ? "Mem.hi128(" : "Mem.lo128(") + segment + ", " + index + ")";
    }
    return segment + ".get(Mem.LONG_LE, ((" + index + ") << 4)" + (high ? " + 8" : "") + ")";
  }

  private String loadBit(String segment, String index) {
    return form == KernelForm.CALL
        ? "Mem.bit(" + segment + ", " + index + ")"
        : "(("
            + segment
            + ".get(Mem.LONG_LE, (("
            + index
            + ") >>> 6) << 3) >>> (("
            + index
            + ") & 63)) & 1L) != 0L";
  }

  // ---- variant 3: vector blocks ----

  private String active;
  private int temp;

  /**
   * A node's lanes: {@code value} is a LongVector or DoubleVector, {@code valid} a mask or null.
   */
  private record Lanes(String value, boolean isDouble, String valid) {}

  private void emitVectorMethod(String name) {
    line("private static int " + name + "(StageArgs a) {");
    emitPrologue();
    line("long[] words = a.selWords;");
    line("boolean all = a.selKind == 0;");
    line("int lanes = L.length();");
    line("long laneBits = lanes == 64 ? -1L : (1L << lanes) - 1L;");
    for (Expr node : plan.nodes) {
      if (node instanceof Expr.Lit lit) {
        int slot = plan.constantSlot(lit);
        if (lit.type() == Type.DOUBLE) {
          line("DoubleVector b" + slot + " = DoubleVector.broadcast(D, f" + slot + ");");
        } else {
          line("LongVector b" + slot + " = LongVector.broadcast(L, k" + slot + ");");
        }
      }
    }
    line("for (int base = 0; base < n; base += 64) {");
    line("int left = n - base;");
    line("long selWord = all ? (left >= 64 ? -1L : (1L << left) - 1L) : words[base >>> 6];");
    line("if (selWord == 0L) continue;");
    if (nullable) {
      for (int column : plan.columns) {
        line("long vw" + column + " = Mem.word(v" + column + ", o" + column + " + base);");
      }
    }
    line("for (int j = 0; j < 64; j += lanes) {");
    line("int r = base + j;");
    line("if (r >= n) break;");
    line("long laneWord = (selWord >>> j) & laneBits;");
    line("if (laneWord == 0L) continue;");
    line("if (r + lanes <= n) {");
    line("VectorMask sel = VectorMask.fromLong(L, laneWord);");
    line("VectorMask ovf = L.maskAll(false);");
    active = "sel";
    temp = 0;
    Lanes result = emitLanes(plan.stage.expr());
    line("if (!ovf.anyTrue()) {");
    switch (plan.stage.kind()) {
      case FILTER -> {
        line("long hits = " + result.value + ".and(sel).toLong();");
        line("while (hits != 0L) {");
        line("out[count++] = r + Long.numberOfTrailingZeros(hits);");
        line("hits &= hits - 1L;");
        line("}");
      }
      case PROJECT -> {
        line(result.value + ".intoMemorySegment(outD, (outO + r) << 3, ByteOrder.LITTLE_ENDIAN);");
        if (nullable) {
          String valid = result.valid == null ? "laneBits" : result.valid + ".toLong()";
          line("Mem.setBits(outV, outO + r, " + valid + ", lanes);");
        }
      }
      case COUNT -> throw new IllegalStateException("COUNT has no vector form");
    }
    line("continue;");
    line("}");
    line("}");
    line("int blockEnd = Math.min(r + lanes, n);");
    line("rows: for (int row = r; row < blockEnd; row++) {");
    line("if (((laneWord >>> (row - r)) & 1L) == 0L) continue;");
    index = null;
    unit = "rows";
    errorRow = "row";
    emitBody();
    line("}");
    line("}");
    line("}");
    line("return count;");
    line("}");
  }

  private Lanes emitLanes(Expr expr) {
    int node = plan.number(expr);
    return switch (expr) {
      case Expr.Col col -> {
        String offset = "(o" + col.column() + " + r) << 3";
        String valid = null;
        if (nullable) {
          valid = "m" + node;
          line("VectorMask " + valid + " = VectorMask.fromLong(L, vw" + col.column() + " >>> j);");
        }
        if (col.type() == Type.DOUBLE) {
          line(
              "DoubleVector y"
                  + node
                  + " = DoubleVector.fromMemorySegment(D, d"
                  + col.column()
                  + ", "
                  + offset
                  + ", ByteOrder.LITTLE_ENDIAN);");
          yield new Lanes("y" + node, true, valid);
        }
        line(
            "LongVector y"
                + node
                + " = LongVector.fromMemorySegment(L, d"
                + col.column()
                + ", "
                + offset
                + ", ByteOrder.LITTLE_ENDIAN);");
        yield new Lanes("y" + node, false, valid);
      }
      case Expr.Lit lit -> new Lanes("b" + plan.constantSlot(lit), lit.type() == Type.DOUBLE, null);
      case Expr.Arith arith -> {
        Lanes left = emitLanes(arith.left());
        Lanes right = emitLanes(arith.right());
        String valid = maskAnd(left.valid, right.valid);
        if (arith.type() == Type.DOUBLE) {
          String op =
              switch (arith.op()) {
                case ADD -> "add";
                case SUB -> "sub";
                case MUL -> "mul";
              };
          line("DoubleVector y" + node + " = " + left.value + "." + op + "(" + right.value + ");");
          yield new Lanes("y" + node, true, valid);
        }
        String r = "y" + node;
        String overflow;
        if (arith.op() == Expr.ArithOp.ADD) {
          line("LongVector " + r + " = " + left.value + ".add(" + right.value + ");");
          overflow =
              left.value
                  + ".lanewise(VectorOperators.XOR, "
                  + r
                  + ").and("
                  + right.value
                  + ".lanewise(VectorOperators.XOR, "
                  + r
                  + "))";
        } else {
          line("LongVector " + r + " = " + left.value + ".sub(" + right.value + ");");
          overflow =
              left.value
                  + ".lanewise(VectorOperators.XOR, "
                  + right.value
                  + ").and("
                  + left.value
                  + ".lanewise(VectorOperators.XOR, "
                  + r
                  + "))";
        }
        String reached = maskAnd(active, valid);
        line(
            "ovf = ovf.or(" + overflow + ".compare(VectorOperators.LT, 0L).and(" + reached + "));");
        yield new Lanes(r, false, valid);
      }
      case Expr.Cmp cmp -> {
        Lanes left = emitLanes(cmp.left());
        Lanes right = emitLanes(cmp.right());
        String test =
            left.value
                + ".compare(VectorOperators."
                + cmp.op().name()
                + ", "
                + right.value
                + ")"
                + (left.isDouble ? ".cast(L)" : "");
        String valid = maskAnd(left.valid, right.valid);
        line(
            "VectorMask c"
                + node
                + " = "
                + (valid == null ? test : test + ".and(" + valid + ")")
                + ";");
        yield new Lanes("c" + node, false, null);
      }
      case Expr.And and -> {
        String saved = active;
        for (Expr term : and.terms()) {
          Lanes value = emitLanes(term);
          String reached = "r" + node + "_" + temp++;
          line("VectorMask " + reached + " = " + active + ".and(" + value.value + ");");
          active = reached;
        }
        String result = active;
        active = saved;
        line("VectorMask c" + node + " = " + result + ";");
        yield new Lanes("c" + node, false, null);
      }
      case Expr.Rescale r -> throw new IllegalStateException("no vector form: " + r);
      case Expr.Case c -> throw new IllegalStateException("no vector form: " + c);
    };
  }

  private static String maskAnd(String left, String right) {
    if (left == null) {
      return right;
    }
    if (right == null) {
      return left;
    }
    return left + ".and(" + right + ")";
  }

  private void line(String text) {
    out.append(text).append('\n');
  }
}
