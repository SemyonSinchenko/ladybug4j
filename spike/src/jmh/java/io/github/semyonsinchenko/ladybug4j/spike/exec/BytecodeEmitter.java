package io.github.semyonsinchenko.ladybug4j.spike.exec;

import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_double;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_long;
import static java.lang.constant.ConstantDescs.CD_void;

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;

/**
 * Variant 4: the scalar fused loop of {@link JavaEmitter} in the {@link KernelForm#CALL} form,
 * emitted as bytecode with the JDK ClassFile API (JEP 484) and defined as a hidden class, so its
 * compile cost and class unloading can be compared with the Java-source variants. Same method
 * split, same body, same error-order protocol; {@code ROWS} stages only.
 */
public final class BytecodeEmitter {
  private static final ClassDesc CD_STAGE_ARGS = desc(StageArgs.class);
  private static final ClassDesc CD_FUSED_STAGE = desc(FusedStage.class);
  private static final ClassDesc CD_MEM = desc(Mem.class);
  private static final ClassDesc CD_KERNELS = desc(Kernels.class);
  private static final ClassDesc CD_SEGMENT = desc(MemorySegment.class);
  private static final MethodTypeDesc METHOD = MethodTypeDesc.of(CD_int, CD_STAGE_ARGS);
  private static final String[] NAMES = {
    "allNoNulls", "indexedNoNulls", "bitmaskNoNulls", "allNulls", "indexedNulls", "bitmaskNulls"
  };

  private final StagePlan plan;
  private final ClassDesc self;
  private CodeBuilder code;
  private boolean nullable;
  private int args;
  private int[] dataSlot;
  private int[] offsetSlot;
  private int[] validitySlot;
  private int[] constantSlot;
  private int[] doubleSlot;
  private int errSlot;
  private int rowSlot;
  private int countSlot;
  private int outSlot;
  private int outDataSlot;
  private int outOffsetSlot;
  private int outValiditySlot;
  private Label next;

  private BytecodeEmitter(StagePlan plan, ClassDesc self) {
    this.plan = plan;
    this.self = self;
  }

  private static ClassDesc desc(Class<?> type) {
    return ClassDesc.of(type.getName());
  }

  /** The class file of a hidden stage class in this package. */
  public static byte[] emit(StagePlan plan) {
    if (plan.stage.driver() != Stage.Driver.ROWS) {
      throw new IllegalArgumentException("the bytecode backend emits ROWS stages only");
    }
    ClassDesc self = ClassDesc.of(BytecodeEmitter.class.getPackageName() + ".HiddenStage");
    return new BytecodeEmitter(plan, self).emitClass();
  }

  /** Emits and defines the stage as a hidden class, unloadable once unreachable. */
  public static FusedStage define(StagePlan plan) {
    byte[] bytes = emit(plan);
    try {
      Class<?> type = MethodHandles.lookup().defineHiddenClass(bytes, true).lookupClass();
      return (FusedStage) type.getDeclaredConstructor().newInstance();
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("cannot define the hidden stage class", failure);
    }
  }

  private byte[] emitClass() {
    return ClassFile.of()
        .build(
            self,
            cb -> {
              cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL);
              cb.withInterfaceSymbols(CD_FUSED_STAGE);
              cb.withMethodBody(
                  "<init>",
                  MethodTypeDesc.of(CD_void),
                  ClassFile.ACC_PUBLIC,
                  c ->
                      c.aload(0)
                          .invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void))
                          .return_());
              cb.withMethodBody("run", METHOD, ClassFile.ACC_PUBLIC, this::emitDispatch);
              for (int i = 0; i < NAMES.length; i++) {
                boolean flavor = i >= 3;
                int kind = i % 3;
                cb.withMethodBody(
                    NAMES[i],
                    METHOD,
                    ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
                    c -> emitMethod(c, flavor, kind));
              }
            });
  }

  private void emitDispatch(CodeBuilder c) {
    Label nulls = c.newLabel();
    c.aload(1).getfield(CD_STAGE_ARGS, "noNulls", CD_boolean).ifeq(nulls);
    emitKindDispatch(c, 0);
    c.labelBinding(nulls);
    emitKindDispatch(c, 3);
  }

  private void emitKindDispatch(CodeBuilder c, int first) {
    Label notAll = c.newLabel();
    Label notIndexed = c.newLabel();
    c.aload(1).getfield(CD_STAGE_ARGS, "selKind", CD_int).ifne(notAll);
    c.aload(1).invokestatic(self, NAMES[first], METHOD).ireturn();
    c.labelBinding(notAll);
    c.aload(1).getfield(CD_STAGE_ARGS, "selKind", CD_int).iconst_1().if_icmpne(notIndexed);
    c.aload(1).invokestatic(self, NAMES[first + 1], METHOD).ireturn();
    c.labelBinding(notIndexed);
    c.aload(1).invokestatic(self, NAMES[first + 2], METHOD).ireturn();
  }

  private void emitMethod(CodeBuilder c, boolean flavorNullable, int kind) {
    code = c;
    nullable = flavorNullable;
    args = 0;
    emitPrologue();
    rowSlot = c.allocateLocal(TypeKind.INT);
    Label end = c.newLabel();
    next = c.newLabel();
    switch (kind) {
      case Selection.ALL -> {
        int n = c.allocateLocal(TypeKind.INT);
        c.aload(args).getfield(CD_STAGE_ARGS, "rowCount", CD_int).istore(n);
        c.iconst_0().istore(rowSlot);
        Label loop = c.newLabel();
        c.labelBinding(loop);
        c.iload(rowSlot).iload(n).if_icmpge(end);
        emitBody();
        c.labelBinding(next);
        c.iinc(rowSlot, 1).goto_(loop);
      }
      case Selection.INDEXED -> {
        int positions = c.allocateLocal(TypeKind.REFERENCE);
        int selected = c.allocateLocal(TypeKind.INT);
        int k = c.allocateLocal(TypeKind.INT);
        c.aload(args).getfield(CD_STAGE_ARGS, "selPositions", CD_int.arrayType()).astore(positions);
        c.aload(args).getfield(CD_STAGE_ARGS, "selCount", CD_int).istore(selected);
        c.iconst_0().istore(k);
        Label loop = c.newLabel();
        c.labelBinding(loop);
        c.iload(k).iload(selected).if_icmpge(end);
        c.aload(positions).iload(k).iaload().istore(rowSlot);
        emitBody();
        c.labelBinding(next);
        c.iinc(k, 1).goto_(loop);
      }
      default -> {
        int words = c.allocateLocal(TypeKind.REFERENCE);
        int wordCount = c.allocateLocal(TypeKind.INT);
        int w = c.allocateLocal(TypeKind.INT);
        int bits = c.allocateLocal(TypeKind.LONG);
        c.aload(args).getfield(CD_STAGE_ARGS, "selWords", CD_long.arrayType()).astore(words);
        c.aload(args).getfield(CD_STAGE_ARGS, "rowCount", CD_int);
        c.bipush(63).iadd().bipush(6).iushr().istore(wordCount);
        c.iconst_0().istore(w);
        Label wordLoop = c.newLabel();
        Label wordNext = c.newLabel();
        c.labelBinding(wordLoop);
        c.iload(w).iload(wordCount).if_icmpge(end);
        c.aload(words).iload(w).laload().lstore(bits);
        c.labelBinding(next);
        c.lload(bits).lconst_0().lcmp().ifeq(wordNext);
        c.iload(w).bipush(6).ishl();
        c.lload(bits)
            .invokestatic(
                ClassDesc.of("java.lang.Long"),
                "numberOfTrailingZeros",
                MethodTypeDesc.of(CD_int, CD_long));
        c.iadd().istore(rowSlot);
        c.lload(bits).lload(bits).lconst_1().lsub().land().lstore(bits);
        emitBody();
        c.goto_(next);
        c.labelBinding(wordNext);
        c.iinc(w, 1).goto_(wordLoop);
      }
    }
    c.labelBinding(end);
    c.iload(countSlot).ireturn();
  }

  private void emitPrologue() {
    CodeBuilder c = code;
    dataSlot = new int[plan.columnCount];
    offsetSlot = new int[plan.columnCount];
    validitySlot = new int[plan.columnCount];
    for (int column : plan.columns) {
      dataSlot[column] = c.allocateLocal(TypeKind.REFERENCE);
      offsetSlot[column] = c.allocateLocal(TypeKind.LONG);
      c.aload(args).getfield(CD_STAGE_ARGS, "data", CD_SEGMENT.arrayType());
      c.loadConstant(column).aaload().astore(dataSlot[column]);
      c.aload(args).getfield(CD_STAGE_ARGS, "rowOffset", CD_long.arrayType());
      c.loadConstant(column).laload().lstore(offsetSlot[column]);
      if (nullable) {
        validitySlot[column] = c.allocateLocal(TypeKind.REFERENCE);
        c.aload(args).getfield(CD_STAGE_ARGS, "validity", CD_SEGMENT.arrayType());
        c.loadConstant(column).aaload().astore(validitySlot[column]);
      }
    }
    constantSlot = new int[plan.constants.length];
    doubleSlot = new int[plan.constants.length];
    for (int slot = 0; slot < plan.constants.length; slot++) {
      constantSlot[slot] = c.allocateLocal(TypeKind.LONG);
      c.aload(args).getfield(CD_STAGE_ARGS, "constants", CD_long.arrayType());
      c.loadConstant(slot).laload().lstore(constantSlot[slot]);
    }
    for (Expr node : plan.nodes) {
      if (node instanceof Expr.Lit lit && lit.type() == Type.DOUBLE) {
        int slot = plan.constantSlot(lit);
        doubleSlot[slot] = c.allocateLocal(TypeKind.DOUBLE);
        c.lload(constantSlot[slot])
            .invokestatic(
                ClassDesc.of("java.lang.Double"),
                "longBitsToDouble",
                MethodTypeDesc.of(CD_double, CD_long))
            .dstore(doubleSlot[slot]);
      }
    }
    errSlot = c.allocateLocal(TypeKind.REFERENCE);
    c.aload(args).getfield(CD_STAGE_ARGS, "errorRow", CD_int.arrayType()).astore(errSlot);
    countSlot = c.allocateLocal(TypeKind.INT);
    c.iconst_0().istore(countSlot);
    switch (plan.stage.kind()) {
      case FILTER, COUNT -> {
        outSlot = c.allocateLocal(TypeKind.REFERENCE);
        c.aload(args).getfield(CD_STAGE_ARGS, "outPositions", CD_int.arrayType()).astore(outSlot);
      }
      case PROJECT -> {
        outDataSlot = c.allocateLocal(TypeKind.REFERENCE);
        outOffsetSlot = c.allocateLocal(TypeKind.LONG);
        c.aload(args).getfield(CD_STAGE_ARGS, "outData", CD_SEGMENT).astore(outDataSlot);
        c.aload(args).getfield(CD_STAGE_ARGS, "outOffset", CD_long).lstore(outOffsetSlot);
        if (nullable) {
          outValiditySlot = c.allocateLocal(TypeKind.REFERENCE);
          c.aload(args).getfield(CD_STAGE_ARGS, "outValidity", CD_SEGMENT).astore(outValiditySlot);
        }
      }
    }
  }

  /** Slots of a node's value; {@code valid} is -1 when the value is always valid. */
  private record Val(int valid, int a, int b) {}

  private void emitBody() {
    CodeBuilder c = code;
    Val result = emit(plan.stage.expr());
    Label skip = c.newLabel();
    switch (plan.stage.kind()) {
      case FILTER -> {
        c.iload(result.a).ifeq(skip);
        c.aload(outSlot).iload(countSlot).iload(rowSlot).iastore();
        c.iinc(countSlot, 1);
        c.labelBinding(skip);
      }
      case COUNT -> {
        c.iload(result.a).ifeq(skip);
        c.iinc(countSlot, 1);
        c.labelBinding(skip);
      }
      case PROJECT -> {
        if (result.valid >= 0) {
          c.iload(result.valid).ifeq(skip);
        }
        c.aload(outDataSlot);
        outPosition();
        switch (plan.stage.expr().type()) {
          case DOUBLE -> {
            c.dload(result.a);
            c.invokestatic(
                CD_MEM, "setF64", MethodTypeDesc.of(CD_void, CD_SEGMENT, CD_long, CD_double));
          }
          case DEC128 -> {
            c.lload(result.a).lload(result.b);
            c.invokestatic(
                CD_MEM,
                "set128",
                MethodTypeDesc.of(CD_void, CD_SEGMENT, CD_long, CD_long, CD_long));
          }
          default -> {
            c.lload(result.a);
            c.invokestatic(
                CD_MEM, "setI64", MethodTypeDesc.of(CD_void, CD_SEGMENT, CD_long, CD_long));
          }
        }
        c.labelBinding(skip);
        if (nullable) {
          c.aload(outValiditySlot);
          outPosition();
          loadValid(result.valid);
          c.invokestatic(
              CD_MEM, "setBit", MethodTypeDesc.of(CD_void, CD_SEGMENT, CD_long, CD_boolean));
        }
      }
    }
  }

  private void outPosition() {
    code.lload(outOffsetSlot).iload(rowSlot).i2l().ladd();
  }

  private void loadValid(int valid) {
    if (valid < 0) {
      code.iconst_1();
    } else {
      code.iload(valid);
    }
  }

  private Val emit(Expr expr) {
    CodeBuilder c = code;
    int node = plan.number(expr);
    return switch (expr) {
      case Expr.Col col -> {
        int column = col.column();
        int valid = -1;
        if (nullable) {
          valid = c.allocateLocal(TypeKind.INT);
          c.aload(validitySlot[column]);
          rowIndex(column);
          c.invokestatic(CD_MEM, "bit", MethodTypeDesc.of(CD_boolean, CD_SEGMENT, CD_long));
          c.istore(valid);
        }
        yield switch (col.type()) {
          case DOUBLE -> {
            int x = c.allocateLocal(TypeKind.DOUBLE);
            c.aload(dataSlot[column]);
            rowIndex(column);
            c.invokestatic(CD_MEM, "f64", MethodTypeDesc.of(CD_double, CD_SEGMENT, CD_long));
            c.dstore(x);
            yield new Val(valid, x, -1);
          }
          case DEC128 -> {
            int low = c.allocateLocal(TypeKind.LONG);
            int high = c.allocateLocal(TypeKind.LONG);
            c.aload(dataSlot[column]);
            rowIndex(column);
            c.invokestatic(CD_MEM, "lo128", MethodTypeDesc.of(CD_long, CD_SEGMENT, CD_long));
            c.lstore(low);
            c.aload(dataSlot[column]);
            rowIndex(column);
            c.invokestatic(CD_MEM, "hi128", MethodTypeDesc.of(CD_long, CD_SEGMENT, CD_long));
            c.lstore(high);
            yield new Val(valid, high, low);
          }
          default -> {
            int x = c.allocateLocal(TypeKind.LONG);
            c.aload(dataSlot[column]);
            rowIndex(column);
            c.invokestatic(CD_MEM, "i64", MethodTypeDesc.of(CD_long, CD_SEGMENT, CD_long));
            c.lstore(x);
            yield new Val(valid, x, -1);
          }
        };
      }
      case Expr.Lit lit -> {
        int slot = plan.constantSlot(lit);
        yield switch (lit.type()) {
          case DOUBLE -> new Val(-1, doubleSlot[slot], -1);
          case DEC128 -> new Val(-1, constantSlot[slot + 1], constantSlot[slot]);
          default -> new Val(-1, constantSlot[slot], -1);
        };
      }
      case Expr.Arith arith -> emitArith(arith, node);
      case Expr.Rescale rescale -> emitRescale(rescale, node);
      case Expr.Cmp cmp -> emitCompare(cmp);
      case Expr.And and -> {
        int truth = c.allocateLocal(TypeKind.INT);
        Label done = c.newLabel();
        c.iconst_0().istore(truth);
        for (Expr term : and.terms()) {
          Val value = emit(term);
          c.iload(value.a).ifeq(done);
        }
        c.iconst_1().istore(truth);
        c.labelBinding(done);
        yield new Val(-1, truth, -1);
      }
      case Expr.Case cs -> emitCase(cs);
    };
  }

  private void rowIndex(int column) {
    code.lload(offsetSlot[column]).iload(rowSlot).i2l().ladd();
  }

  /** The conjunction of two validity slots in a new slot, or -1 when both are always valid. */
  private int validAnd(int left, int right) {
    if (left < 0) {
      return right;
    }
    if (right < 0) {
      return left;
    }
    int valid = code.allocateLocal(TypeKind.INT);
    code.iload(left).iload(right).iand().istore(valid);
    return valid;
  }

  /** Records the row for {@code node} if it is the node's first error, then skips the row. */
  private void emitFailure(int node) {
    CodeBuilder c = code;
    Label recorded = c.newLabel();
    c.aload(errSlot).loadConstant(node).iaload().ifge(recorded);
    c.aload(errSlot).loadConstant(node).iload(rowSlot).iastore();
    c.labelBinding(recorded);
    c.goto_(next);
  }

  private Val emitArith(Expr.Arith arith, int node) {
    CodeBuilder c = code;
    Val left = emit(arith.left());
    Val right = emit(arith.right());
    int valid = validAnd(left.valid, right.valid);
    String name =
        switch (arith.op()) {
          case ADD -> "add";
          case SUB -> "sub";
          case MUL -> "mul";
        };
    if (arith.type() == Type.DOUBLE) {
      int x = c.allocateLocal(TypeKind.DOUBLE);
      c.dload(left.a).dload(right.a);
      c.invokestatic(
          CD_KERNELS, name + "Double", MethodTypeDesc.of(CD_double, CD_double, CD_double));
      c.dstore(x);
      return new Val(valid, x, -1);
    }
    Label skip = c.newLabel();
    Label ok = c.newLabel();
    if (arith.type() == Type.DEC128) {
      int low = c.allocateLocal(TypeKind.LONG);
      int high = c.allocateLocal(TypeKind.LONG);
      c.lconst_0().lstore(low).lconst_0().lstore(high);
      if (valid >= 0) {
        c.iload(valid).ifeq(skip);
      }
      String wide = name + "128";
      c.lload(left.b).lload(right.b);
      c.invokestatic(CD_KERNELS, wide + "Low", MethodTypeDesc.of(CD_long, CD_long, CD_long));
      c.lstore(low);
      c.lload(left.a).lload(left.b).lload(right.a).lload(right.b);
      c.invokestatic(
          CD_KERNELS,
          wide + "High",
          MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_long, CD_long));
      c.lstore(high);
      c.lload(left.a).lload(right.a).lload(high);
      c.invokestatic(
          CD_KERNELS, wide + "Overflows", MethodTypeDesc.of(CD_boolean, CD_long, CD_long, CD_long));
      c.ifeq(ok);
      emitFailure(node);
      c.labelBinding(ok);
      c.labelBinding(skip);
      return new Val(valid, high, low);
    }
    int x = c.allocateLocal(TypeKind.LONG);
    c.lconst_0().lstore(x);
    if (valid >= 0) {
      c.iload(valid).ifeq(skip);
    }
    c.lload(left.a).lload(right.a);
    c.invokestatic(CD_KERNELS, name, MethodTypeDesc.of(CD_long, CD_long, CD_long));
    c.lstore(x);
    c.lload(left.a).lload(right.a).lload(x);
    c.invokestatic(
        CD_KERNELS, name + "Overflows", MethodTypeDesc.of(CD_boolean, CD_long, CD_long, CD_long));
    c.ifeq(ok);
    emitFailure(node);
    c.labelBinding(ok);
    c.labelBinding(skip);
    return new Val(valid, x, -1);
  }

  private Val emitRescale(Expr.Rescale rescale, int node) {
    CodeBuilder c = code;
    Val input = emit(rescale.input());
    int from = rescale.input().scale();
    int to = rescale.scale();
    if (from == to) {
      return input;
    }
    int x = c.allocateLocal(TypeKind.LONG);
    Label skip = c.newLabel();
    c.lconst_0().lstore(x);
    if (input.valid >= 0) {
      c.iload(input.valid).ifeq(skip);
    }
    if (to > from) {
      long factor = Kernels.POWERS_OF_TEN[to - from];
      Label ok = c.newLabel();
      c.lload(input.a).loadConstant(factor);
      c.invokestatic(CD_KERNELS, "mul", MethodTypeDesc.of(CD_long, CD_long, CD_long));
      c.lstore(x);
      c.lload(input.a).loadConstant(factor).lload(x);
      c.invokestatic(
          CD_KERNELS, "mulOverflows", MethodTypeDesc.of(CD_boolean, CD_long, CD_long, CD_long));
      c.ifeq(ok);
      emitFailure(node);
      c.labelBinding(ok);
    } else {
      c.lload(input.a).loadConstant(Kernels.POWERS_OF_TEN[from - to]);
      c.invokestatic(CD_KERNELS, "rescaleDown", MethodTypeDesc.of(CD_long, CD_long, CD_long));
      c.lstore(x);
    }
    c.labelBinding(skip);
    return new Val(input.valid, x, -1);
  }

  private Val emitCompare(Expr.Cmp cmp) {
    CodeBuilder c = code;
    Val left = emit(cmp.left());
    Val right = emit(cmp.right());
    int truth = c.allocateLocal(TypeKind.INT);
    Label isFalse = c.newLabel();
    Label done = c.newLabel();
    if (left.valid >= 0) {
      c.iload(left.valid).ifeq(isFalse);
    }
    if (right.valid >= 0) {
      c.iload(right.valid).ifeq(isFalse);
    }
    Type type = cmp.left().type();
    if (type == Type.DOUBLE) {
      c.dload(left.a).dload(right.a);
      boolean lessFamily = cmp.op() == Expr.CmpOp.LT || cmp.op() == Expr.CmpOp.LE;
      if (lessFamily) {
        c.dcmpg();
      } else {
        c.dcmpl();
      }
    } else if (type == Type.DEC128) {
      c.lload(left.a).lload(left.b).lload(right.a).lload(right.b);
      c.invokestatic(
          CD_KERNELS, "compare128", MethodTypeDesc.of(CD_int, CD_long, CD_long, CD_long, CD_long));
    } else {
      c.lload(left.a).lload(right.a).lcmp();
    }
    switch (cmp.op()) {
      case LT -> c.ifge(isFalse);
      case LE -> c.ifgt(isFalse);
      case GT -> c.ifle(isFalse);
      case GE -> c.iflt(isFalse);
      case EQ -> c.ifne(isFalse);
      case NE -> c.ifeq(isFalse);
    }
    c.iconst_1().istore(truth).goto_(done);
    c.labelBinding(isFalse);
    c.iconst_0().istore(truth);
    c.labelBinding(done);
    return new Val(-1, truth, -1);
  }

  private Val emitCase(Expr.Case cs) {
    CodeBuilder c = code;
    boolean isDouble = cs.type() == Type.DOUBLE;
    boolean wide = cs.type() == Type.DEC128;
    int x = c.allocateLocal(isDouble ? TypeKind.DOUBLE : TypeKind.LONG);
    int low = wide ? c.allocateLocal(TypeKind.LONG) : -1;
    int valid = c.allocateLocal(TypeKind.INT);
    if (isDouble) {
      c.dconst_0().dstore(x);
    } else {
      c.lconst_0().lstore(x);
    }
    if (wide) {
      c.lconst_0().lstore(low);
    }
    c.iconst_0().istore(valid);
    Label done = c.newLabel();
    for (int i = 0; i < cs.whens().size(); i++) {
      Val when = emit(cs.whens().get(i));
      Label notTaken = c.newLabel();
      c.iload(when.a).ifeq(notTaken);
      assignCase(emit(cs.thens().get(i)), x, low, valid, isDouble);
      c.goto_(done);
      c.labelBinding(notTaken);
    }
    assignCase(emit(cs.otherwise()), x, low, valid, isDouble);
    c.labelBinding(done);
    return new Val(nullable ? valid : -1, x, low);
  }

  private void assignCase(Val value, int x, int low, int valid, boolean isDouble) {
    CodeBuilder c = code;
    if (isDouble) {
      c.dload(value.a).dstore(x);
    } else {
      c.lload(value.a).lstore(x);
    }
    if (low >= 0) {
      c.lload(value.b).lstore(low);
    }
    loadValid(value.valid);
    c.istore(valid);
  }
}
