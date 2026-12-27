package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StateOps;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorOps;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.kernel.AggregateDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.Int128Definitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateStep;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * The part of the stage emitter that emits aggregate update stages: one class per {@link
 * AggregateUpdateIR}, whose {@code update} runs, per state area, one loop over the area's entries
 * in row order that updates every non-{@code DISTINCT} aggregate of each entry. Each update is the
 * interpreted per-area loop's step for its kind and value type - its argument load, null skip,
 * state loads and stores, seen bit - with every value operation an {@code invokestatic} of an
 * aggregate step, overflow test or comparison definition.
 *
 * <p>Overflow order: the interpreted updates run aggregate by aggregate, each over every area, sums
 * before counts within an area, and raise at the first overflow. The fused loop records each
 * aggregate's first failure in the frame ({@link OperatorFrame#recordSum}, {@link
 * OperatorFrame#recordCount}) and goes on; the caller then reports the lowest aggregate with a
 * failure, so a batch fails with the interpreted error. A row that overflows writes no state; the
 * query fails anyway.
 *
 * <p>Method size: the aggregates are split into groups of at most {@code groupSize}, one method
 * {@code group<g>(frame, area)} each; {@code update} runs, area by area, every group in order. The
 * compiler halves the group size until every method fits the bytecode budget.
 *
 * <p>Fused arguments: in the class of the region feeding the sink, an aggregate whose argument the
 * region does not write evaluates the argument's nodes per row through an {@link ArgumentSite} the
 * region's emitter supplies, in place of reading the argument vector.
 *
 * <p>Lifetime: one emission; not shared.
 */
final class AggregateUpdateEmitter {

  private static final ClassDesc CD_SEGMENT = desc(MemorySegment.class);
  private static final ClassDesc CD_FRAME = desc(OperatorFrame.class);
  private static final ClassDesc CD_CONSTANTS = desc(StageConstants.class);
  private static final ClassDesc CD_STAGE = desc(CompiledOperatorStage.class);
  private static final ClassDesc CD_OPS = desc(VectorOps.class);
  private static final ClassDesc CD_STATE = desc(StateOps.class);
  private static final ClassDesc CD_STEPS = desc(AggregateDefinitions.class);
  private static final ClassDesc CD_COMPARE = desc(ComparisonDefinitions.class);
  private static final ClassDesc CD_INT128 = desc(Int128Definitions.class);
  private static final ClassDesc CD_DOUBLE = ConstantDescs.CD_Double;
  private static final ClassDesc CD_FLOAT = ConstantDescs.CD_Float;
  private static final ClassDesc CD_INTS = ConstantDescs.CD_int.arrayType();
  private static final ClassDesc CD_LONGS = ConstantDescs.CD_long.arrayType();
  private static final ClassDesc CD_BOOLS = ConstantDescs.CD_boolean.arrayType();
  private static final ClassDesc CD_SEGMENTS = CD_SEGMENT.arrayType();
  private static final ClassDesc J = ConstantDescs.CD_long;
  private static final ClassDesc I = ConstantDescs.CD_int;
  private static final ClassDesc Z = ConstantDescs.CD_boolean;
  private static final ClassDesc D = ConstantDescs.CD_double;
  private static final ClassDesc F = ConstantDescs.CD_float;
  private static final ClassDesc V = ConstantDescs.CD_void;

  // Locals of update(OperatorFrame).
  private static final int FRAME = 1;
  private static final int AREAS = 2;
  private static final int BY_AREA = 3;
  private static final int AREA_ENDS = 4;
  private static final int ROWS = 5;
  private static final int REGIONS = 6;
  private static final int BASES = 7;
  private static final int CAPACITIES = 8;
  private static final int AREA = 9;
  private static final int FROM = 10;
  private static final int TO = 11;
  private static final int K = 12;
  private static final int INDEX = 13;
  private static final int ENTRY = 14;
  private static final int REGION = 16;
  private static final int BASE = 17;
  private static final int CAPACITY = 19;
  private static final int AT = 21;
  private static final int SUM_LOW = 23;
  private static final int SUM_HIGH = 25;
  private static final int VALUE = 27;
  private static final int VALUE_HIGH = 29;
  private static final int ROW = 31;
  private static final int SUM = 33;
  private static final int COMPENSATION = 35;
  private static final int FIRST_AGGREGATE = 37;

  // Per aggregate, from its first local.
  private static final int A_DATA = 0;
  private static final int A_VALIDITY = 1;
  private static final int A_ARG_BASE = 2;
  private static final int A_NULLABLE = 3;
  private static final int A_POSITIONS = 4;
  private static final int A_MULTIPLICITY = 5;
  private static final int A_FIRST_COLUMN = 7;
  private static final int A_SECOND_COLUMN = 9;
  private static final int A_PER_TUPLE = 11;
  private static final int PER_AGGREGATE = 12;

  // Locals of reduce<a>(frame), after the aggregate's own (local(a, ...) with groupFrom = a).
  private static final int R_SELECTED = FIRST_AGGREGATE + PER_AGGREGATE;
  private static final int R_COUNT = R_SELECTED + 1;
  private static final int R_SLOTS = R_SELECTED + 2;
  private static final int R_J = R_SELECTED + 3;
  private static final int R_ANY = R_SELECTED + 4;
  private static final int R_VALID = R_SELECTED + 5;
  private static final int R_TOTAL_LOW = R_SELECTED + 7;
  private static final int R_TOTAL_HIGH = R_SELECTED + 9;
  private static final int R_AMOUNT = R_SELECTED + 11;

  private static final MethodTypeDesc GROUP = MethodTypeDesc.of(Z, CD_FRAME, I);

  /** The fused argument nodes of one update method. */
  interface ArgumentSite {

    /** The {@code int} local the caller sets to the argument's row before each evaluation. */
    int row();

    /**
     * Evaluates aggregate {@code aggregate}'s argument at the row; jumps to {@code skip} when the
     * value is null or one of its nodes failed. Returns the locals of the value and its high word
     * (-1 for a one-word value).
     */
    int[] evaluate(int aggregate, Label skip);
  }

  /** Opens the argument site of a method's aggregates {@code [from, to)}. */
  interface ArgumentNodes {

    /** Called at method entry once every fixed local of the method is reserved. */
    ArgumentSite open(CodeBuilder cob, int from, int to);
  }

  private final List<AggregateStep> steps;
  private final ClassDesc self;
  private final int groupSize;

  /** Per aggregate, whether its argument is fused; empty without fused arguments. */
  private final List<Integer> roots;

  private final ArgumentNodes arguments;

  /** The argument site of the method being emitted, or {@code null}. */
  private ArgumentSite site;

  /** The value locals of the fused argument evaluated last. */
  private int[] fusedValue;

  /** The aggregates of the group being emitted: {@code [groupFrom, groupTo)}. */
  private int groupFrom;

  private int groupTo;

  private AggregateUpdateEmitter(
      AggregateUpdateIR ir,
      ClassDesc self,
      int groupSize,
      List<Integer> roots,
      ArgumentNodes arguments) {
    this.steps = ir.steps();
    this.self = self;
    this.groupSize = groupSize;
    this.roots = roots;
    this.arguments = arguments;
  }

  /** The class bytes of {@code ir}'s update stage, named {@code simpleName}, in one group. */
  static byte[] emit(AggregateUpdateIR ir, String simpleName) {
    return emit(ir, simpleName, Math.max(1, ir.steps().size()));
  }

  /** The class bytes with at most {@code groupSize} aggregates per group method. */
  static byte[] emit(AggregateUpdateIR ir, String simpleName, int groupSize) {
    ClassDesc self = ClassDesc.of(StageBytecodeEmitter.PACKAGE, simpleName);
    return new AggregateUpdateEmitter(ir, self, groupSize, List.of(), null).build();
  }

  /**
   * Adds {@code ir}'s update methods to class {@code self}, the class of the region feeding the
   * sink: aggregate {@code a} with {@code roots.get(a) >= 0} evaluates its argument through {@code
   * arguments}.
   */
  static void methods(
      ClassBuilder clb,
      AggregateUpdateIR ir,
      ClassDesc self,
      int groupSize,
      List<Integer> roots,
      ArgumentNodes arguments) {
    new AggregateUpdateEmitter(ir, self, groupSize, roots, arguments).methods(clb);
  }

  private boolean fused(int aggregate) {
    return !roots.isEmpty() && roots.get(aggregate) >= 0;
  }

  /**
   * Reserves the method's fixed locals below {@code locals}, which are stored without allocation,
   * so the argument site's allocated locals land above them.
   */
  private static void reserve(CodeBuilder cob, int locals) {
    int slot = cob.allocateLocal(TypeKind.INT);
    while (slot < locals - 1) {
      slot = cob.allocateLocal(TypeKind.INT);
    }
  }

  private int groups() {
    return Math.max(1, (steps.size() + groupSize - 1) / groupSize);
  }

  private static ClassDesc desc(Class<?> type) {
    return ClassDesc.of(type.getName());
  }

  private int local(int aggregate, int field) {
    return FIRST_AGGREGATE + (aggregate - groupFrom) * PER_AGGREGATE + field;
  }

  private byte[] build() {
    return ClassFile.of()
        .build(
            self,
            clb -> {
              clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER);
              clb.withSuperclass(ConstantDescs.CD_Object);
              clb.withInterfaceSymbols(CD_STAGE);
              clb.withMethodBody(
                  ConstantDescs.INIT_NAME,
                  MethodTypeDesc.of(V, CD_CONSTANTS),
                  ClassFile.ACC_PUBLIC,
                  cob ->
                      cob.aload(0)
                          .invokespecial(
                              ConstantDescs.CD_Object,
                              ConstantDescs.INIT_NAME,
                              ConstantDescs.MTD_void)
                          .return_());
              methods(clb);
            });
  }

  private void methods(ClassBuilder clb) {
    clb.withMethodBody(
        "update", MethodTypeDesc.of(Z, CD_FRAME), ClassFile.ACC_PUBLIC, this::update);
    for (int a = 0; a < steps.size(); a++) {
      AggregateStep step = steps.get(a);
      if (step.distinct() || !reads(step)) {
        continue;
      }
      int aggregate = a;
      clb.withMethodBody(
          "reduce" + a,
          MethodTypeDesc.of(V, CD_FRAME),
          ClassFile.ACC_PRIVATE,
          cob -> {
            groupFrom = aggregate;
            groupTo = aggregate + 1;
            reduce(cob, aggregate);
          });
    }
    for (int g = 0; g < groups(); g++) {
      int from = g * groupSize;
      int to = Math.min(steps.size(), from + groupSize);
      clb.withMethodBody(
          "group" + g,
          GROUP,
          ClassFile.ACC_PRIVATE,
          cob -> {
            groupFrom = from;
            groupTo = to;
            group(cob);
          });
    }
  }

  private static boolean reads(AggregateStep step) {
    return switch (step.kind()) {
      case COUNT_STAR -> false;
      case COUNT, SUM, AVG, MIN, MAX -> true;
      case PLUGIN -> throw new IllegalStateException(AggregateUpdateIR.PLUGIN_REFUSED);
      case COLLECT -> throw new IllegalStateException("COLLECT keeps the interpreted update");
    };
  }

  /** {@code update(frame)}: area by area, every group in order; false at the first overflow. */
  private void update(CodeBuilder cob) {
    int areas = 2;
    int area = 3;
    cob.aload(FRAME).getfield(CD_FRAME, "areas", I).istore(areas);
    Label test = cob.newLabel();
    Label body = cob.newLabel();
    cob.iconst_0().istore(area).goto_(test);
    cob.labelBinding(body);
    for (int g = 0; g < groups(); g++) {
      cob.aload(0).aload(FRAME).iload(area).invokevirtual(self, "group" + g, GROUP);
      cob.pop();
    }
    cob.iinc(area, 1);
    cob.labelBinding(test);
    cob.iload(area).iload(areas).if_icmplt(body);
    for (int a = 0; a < steps.size(); a++) {
      AggregateStep step = steps.get(a);
      if (step.distinct() || !reads(step)) {
        continue;
      }
      Label grouped = cob.newLabel();
      cob.aload(FRAME).getfield(CD_FRAME, "perTuple", CD_BOOLS).loadConstant(a).baload();
      cob.ifeq(grouped);
      cob.aload(0).aload(FRAME).invokevirtual(self, "reduce" + a, MethodTypeDesc.of(V, CD_FRAME));
      cob.labelBinding(grouped);
    }
    cob.iconst_1().ireturn();
  }

  /** {@code group<g>(frame, area)}: the group's aggregates over one area. */
  private void group(CodeBuilder cob) {
    // The area parameter arrives in local 2, where the area count lives in update.
    cob.iload(2).istore(AREA);
    cob.aload(FRAME).getfield(CD_FRAME, "byArea", CD_INTS).astore(BY_AREA);
    cob.aload(FRAME).getfield(CD_FRAME, "areaEnds", CD_INTS).astore(AREA_ENDS);
    cob.aload(FRAME).getfield(CD_FRAME, "rows", CD_LONGS).astore(ROWS);
    cob.aload(FRAME).getfield(CD_FRAME, "regions", CD_SEGMENTS).astore(REGIONS);
    cob.aload(FRAME).getfield(CD_FRAME, "bases", CD_LONGS).astore(BASES);
    cob.aload(FRAME).getfield(CD_FRAME, "capacities", CD_LONGS).astore(CAPACITIES);
    for (int a = groupFrom; a < groupTo; a++) {
      AggregateStep step = steps.get(a);
      if (step.distinct()) {
        continue;
      }
      if (reads(step) && !fused(a)) {
        cob.aload(FRAME).getfield(CD_FRAME, "argData", CD_SEGMENTS).loadConstant(a).aaload();
        cob.astore(local(a, A_DATA));
        cob.aload(FRAME).getfield(CD_FRAME, "argValidity", CD_SEGMENTS).loadConstant(a).aaload();
        cob.astore(local(a, A_VALIDITY));
        cob.aload(FRAME).getfield(CD_FRAME, "argBase", CD_INTS).loadConstant(a).iaload();
        cob.istore(local(a, A_ARG_BASE));
        cob.aload(FRAME).getfield(CD_FRAME, "argMayHaveNulls", CD_BOOLS).loadConstant(a).baload();
        cob.istore(local(a, A_NULLABLE));
      }
      if (reads(step)) {
        cob.aload(FRAME)
            .getfield(CD_FRAME, "argPositions", CD_INTS.arrayType())
            .loadConstant(a)
            .aaload();
        cob.astore(local(a, A_POSITIONS));
      }
      cob.aload(FRAME).getfield(CD_FRAME, "multiplicity", CD_LONGS).loadConstant(a).laload();
      cob.lstore(local(a, A_MULTIPLICITY));
      cob.aload(FRAME).getfield(CD_FRAME, "perTuple", CD_BOOLS).loadConstant(a).baload();
      cob.istore(local(a, A_PER_TUPLE));
    }
    site = null;
    for (int a = groupFrom; a < groupTo; a++) {
      if (!steps.get(a).distinct() && fused(a)) {
        reserve(cob, local(groupTo, 0));
        site = arguments.open(cob, groupFrom, groupTo);
        break;
      }
    }
    area(cob);
    cob.iconst_1().ireturn();
  }

  /** One area: its bounds and columns, the entries loop, then the area's first overflow. */
  private void area(CodeBuilder cob) {
    Label later = cob.newLabel();
    Label bounded = cob.newLabel();
    cob.iload(AREA).ifne(later);
    cob.iconst_0().istore(FROM).goto_(bounded);
    cob.labelBinding(later);
    cob.aload(AREA_ENDS).iload(AREA).iconst_1().isub().iaload().istore(FROM);
    cob.labelBinding(bounded);
    cob.aload(AREA_ENDS).iload(AREA).iaload().istore(TO);
    cob.aload(REGIONS).iload(AREA).aaload().astore(REGION);
    cob.aload(BASES).iload(AREA).laload().lstore(BASE);
    cob.aload(CAPACITIES).iload(AREA).laload().lstore(CAPACITY);
    for (int a = groupFrom; a < groupTo; a++) {
      AggregateStep step = steps.get(a);
      if (step.distinct()) {
        continue;
      }
      column(cob, step.first(), local(a, A_FIRST_COLUMN));
      if (step.second() >= 0) {
        column(cob, step.second(), local(a, A_SECOND_COLUMN));
      }
    }
    Label test = cob.newLabel();
    Label body = cob.newLabel();
    cob.iload(FROM).istore(K).goto_(test);
    cob.labelBinding(body);
    cob.aload(BY_AREA).iload(K).iaload().istore(INDEX);
    cob.aload(ROWS).iload(INDEX).laload().lstore(ENTRY);
    for (int a = groupFrom; a < groupTo; a++) {
      if (!steps.get(a).distinct()) {
        Label next = cob.newLabel();
        step(cob, a, next);
        cob.labelBinding(next);
      }
    }
    cob.iinc(K, 1);
    cob.labelBinding(test);
    cob.iload(K).iload(TO).if_icmplt(body);
  }

  /**
   * {@code reduce<a>(frame)}: the one-entry update of aggregate {@code a} for every tuple, over its
   * factorized argument group's selected rows, as {@code AggregateFunction.updateAll} applies it
   * tuple by tuple. Failures are recorded with the tuple in place of the area, so the first tuple's
   * wins, as the interpreted loop raises at it.
   */
  private void reduce(CodeBuilder cob, int a) {
    AggregateStep step = steps.get(a);
    cob.aload(FRAME).getfield(CD_FRAME, "rows", CD_LONGS).astore(ROWS);
    cob.aload(FRAME).getfield(CD_FRAME, "regions", CD_SEGMENTS).astore(REGIONS);
    cob.aload(FRAME).getfield(CD_FRAME, "bases", CD_LONGS).astore(BASES);
    cob.aload(FRAME).getfield(CD_FRAME, "capacities", CD_LONGS).astore(CAPACITIES);
    cob.aload(FRAME).getfield(CD_FRAME, "slots", CD_INTS).astore(R_SLOTS);
    cob.aload(FRAME).getfield(CD_FRAME, "count", I).istore(R_COUNT);
    if (!fused(a)) {
      cob.aload(FRAME).getfield(CD_FRAME, "argData", CD_SEGMENTS).loadConstant(a).aaload();
      cob.astore(local(a, A_DATA));
      cob.aload(FRAME).getfield(CD_FRAME, "argValidity", CD_SEGMENTS).loadConstant(a).aaload();
      cob.astore(local(a, A_VALIDITY));
      cob.aload(FRAME).getfield(CD_FRAME, "argBase", CD_INTS).loadConstant(a).iaload();
      cob.istore(local(a, A_ARG_BASE));
      cob.aload(FRAME).getfield(CD_FRAME, "argMayHaveNulls", CD_BOOLS).loadConstant(a).baload();
      cob.istore(local(a, A_NULLABLE));
    }
    cob.aload(FRAME)
        .getfield(CD_FRAME, "argPositions", CD_INTS.arrayType())
        .loadConstant(a)
        .aaload();
    cob.astore(local(a, A_POSITIONS));
    cob.aload(FRAME).getfield(CD_FRAME, "argSelected", CD_INTS).loadConstant(a).iaload();
    cob.istore(R_SELECTED);
    cob.aload(FRAME).getfield(CD_FRAME, "multiplicity", CD_LONGS).loadConstant(a).laload();
    cob.lstore(local(a, A_MULTIPLICITY));
    site = null;
    if (fused(a)) {
      reserve(cob, R_AMOUNT + 2);
      site = arguments.open(cob, a, a + 1);
    }
    switch (step.kind()) {
      case COUNT_STAR -> throw new IllegalStateException("COUNT_STAR reads no argument");
      case COUNT -> reduceCount(cob, a);
      case SUM, AVG -> {
        KeyType type = step.valueType();
        if (type == KeyType.FLOAT || type == KeyType.DOUBLE) {
          reduceFloatingSum(cob, a, step);
        } else if (type == KeyType.INT128 || type == KeyType.UINT128) {
          reduceWideSum(cob, a, step);
        } else {
          reduceIntegerSum(cob, a, step);
        }
      }
      case MIN, MAX -> reduceExtreme(cob, a, step);
      case PLUGIN -> throw new IllegalStateException(AggregateUpdateIR.PLUGIN_REFUSED);
      case COLLECT -> throw new IllegalStateException("COLLECT keeps the interpreted update");
    }
    cob.return_();
  }

  /** A loop over the selected argument rows; {@code body} runs for each valid row's {@code ROW}. */
  private void rowsLoop(CodeBuilder cob, int a, Runnable body) {
    Label test = cob.newLabel();
    Label loop = cob.newLabel();
    Label skip = cob.newLabel();
    cob.iconst_0().istore(R_J).goto_(test);
    cob.labelBinding(loop);
    if (fused(a)) {
      cob.aload(local(a, A_POSITIONS)).iload(R_J).iaload().istore(site.row());
      fusedValue = site.evaluate(a, skip);
    } else {
      cob.aload(local(a, A_POSITIONS)).iload(R_J).iaload();
      cob.iload(local(a, A_ARG_BASE)).iadd().i2l().lstore(ROW);
      Label valid = cob.newLabel();
      cob.iload(local(a, A_NULLABLE)).ifeq(valid);
      cob.aload(local(a, A_VALIDITY)).lload(ROW);
      cob.invokestatic(CD_OPS, "bit", MethodTypeDesc.of(Z, CD_SEGMENT, J));
      cob.ifeq(skip);
      cob.labelBinding(valid);
    }
    body.run();
    cob.labelBinding(skip);
    cob.iinc(R_J, 1);
    cob.labelBinding(test);
    cob.iload(R_J).iload(R_SELECTED).if_icmplt(loop);
  }

  /** A loop over the tuples; {@code body} runs with tuple {@code t}'s entry and columns set. */
  private void tuplesLoop(CodeBuilder cob, int a, java.util.function.Consumer<Label> body) {
    Label test = cob.newLabel();
    Label loop = cob.newLabel();
    Label next = cob.newLabel();
    cob.iconst_0().istore(AREA).goto_(test);
    cob.labelBinding(loop);
    // The tuple's slot names its state area, as entries.region(t) and column(t) do.
    cob.aload(R_SLOTS).iload(AREA).iaload().istore(INDEX);
    cob.aload(REGIONS).iload(INDEX).aaload().astore(REGION);
    cob.aload(BASES).iload(INDEX).laload().lstore(BASE);
    cob.aload(CAPACITIES).iload(INDEX).laload().lstore(CAPACITY);
    cob.aload(ROWS).iload(AREA).laload().lstore(ENTRY);
    AggregateStep step = steps.get(a);
    column(cob, step.first(), local(a, A_FIRST_COLUMN));
    if (step.second() >= 0) {
      column(cob, step.second(), local(a, A_SECOND_COLUMN));
    }
    body.accept(next);
    cob.labelBinding(next);
    cob.iinc(AREA, 1);
    cob.labelBinding(test);
    cob.iload(AREA).iload(R_COUNT).if_icmplt(loop);
  }

  /**
   * {@code valid * multiplicity} into {@code R_AMOUNT}, or the recorded overflow and {@code skip}.
   */
  private void validTimesMultiplicity(CodeBuilder cob, int a, Label skip) {
    Label fits = cob.newLabel();
    cob.lload(R_VALID).lload(local(a, A_MULTIPLICITY));
    cob.invokestatic(CD_STEPS, "multiplyCountOverflows", MethodTypeDesc.of(Z, J, J));
    cob.ifeq(fits);
    cob.aload(FRAME).loadConstant(a).iload(AREA).lload(R_VALID).lload(local(a, A_MULTIPLICITY));
    cob.invokevirtual(CD_FRAME, "recordMultiply", MethodTypeDesc.of(V, I, I, J, J));
    cob.goto_(skip);
    cob.labelBinding(fits);
    cob.lload(R_VALID).lload(local(a, A_MULTIPLICITY));
    cob.invokestatic(CD_STEPS, "multiplyCount", MethodTypeDesc.of(J, J, J)).lstore(R_AMOUNT);
  }

  private void countValid(CodeBuilder cob) {
    cob.lload(R_VALID).lconst_1().ladd().lstore(R_VALID);
  }

  /** {@code COUNT}: the valid rows times the multiplicity, added to every tuple's count. */
  private void reduceCount(CodeBuilder cob, int a) {
    cob.lconst_0().lstore(R_VALID);
    rowsLoop(cob, a, () -> countValid(cob));
    Label done = cob.newLabel();
    cob.iconst_0().istore(AREA);
    cob.iload(R_COUNT).ifeq(done);
    validTimesMultiplicity(cob, a, done);
    tuplesLoop(cob, a, next -> countStep(cob, a, local(a, A_FIRST_COLUMN), R_AMOUNT));
    cob.labelBinding(done);
  }

  /**
   * An integer {@code SUM} or {@code AVG}: the exact 128-bit total of the valid rows, through the
   * sum step with multiplicity 1, then one 128-bit step times the multiplicity per tuple.
   */
  private void reduceIntegerSum(CodeBuilder cob, int a, AggregateStep step) {
    KeyType type = step.valueType();
    String total = signed(type) ? "sumSigned" : "sumUnsigned";
    String apply = signed(type) ? "sumInt128" : "sumUInt128";
    cob.lconst_0().lstore(R_VALID);
    cob.lconst_0().lstore(R_TOTAL_LOW);
    cob.lconst_0().lstore(R_TOTAL_HIGH);
    rowsLoop(
        cob,
        a,
        () -> {
          widened(cob, a, type);
          cob.lstore(VALUE);
          cob.lload(R_TOTAL_LOW).lload(R_TOTAL_HIGH).lload(VALUE).lconst_1();
          cob.invokestatic(CD_STEPS, total + "Low", MethodTypeDesc.of(J, J, J, J, J));
          cob.lload(R_TOTAL_LOW).lload(R_TOTAL_HIGH).lload(VALUE).lconst_1();
          cob.invokestatic(CD_STEPS, total + "High", MethodTypeDesc.of(J, J, J, J, J));
          cob.lstore(R_TOTAL_HIGH).lstore(R_TOTAL_LOW);
          countValid(cob);
        });
    Label done = cob.newLabel();
    cob.lload(R_VALID).lconst_0().lcmp().ifeq(done);
    tuplesLoop(
        cob,
        a,
        next -> {
          cob.lload(local(a, A_FIRST_COLUMN)).lload(ENTRY).iconst_4().lshl().ladd().lstore(AT);
          loadSum(cob);
          MethodTypeDesc test = MethodTypeDesc.of(Z, J, J, J, J, J);
          MethodTypeDesc word = MethodTypeDesc.of(J, J, J, J, J, J);
          Label fits = cob.newLabel();
          pushTotal(cob, a);
          cob.invokestatic(CD_STEPS, apply + "Overflows", test).ifeq(fits);
          recordSum(cob, a, next);
          cob.labelBinding(fits);
          cob.aload(REGION).lload(AT);
          pushTotal(cob, a);
          cob.invokestatic(CD_STEPS, apply + "Low", word);
          cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
          cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
          pushTotal(cob, a);
          cob.invokestatic(CD_STEPS, apply + "High", word);
          cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
          reducedTail(cob, a, step, next);
        });
    cob.labelBinding(done);
  }

  private void loadSum(CodeBuilder cob) {
    cob.aload(REGION).lload(AT);
    cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J)).lstore(SUM_LOW);
    cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
    cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J)).lstore(SUM_HIGH);
  }

  private void pushTotal(CodeBuilder cob, int a) {
    cob.lload(SUM_LOW).lload(SUM_HIGH).lload(R_TOTAL_LOW).lload(R_TOTAL_HIGH);
    cob.lload(local(a, A_MULTIPLICITY));
  }

  /** {@code SUM} marks the tuple seen; {@code AVG} adds its valid rows times the multiplicity. */
  private void reducedTail(CodeBuilder cob, int a, AggregateStep step, Label next) {
    if (step.kind() == AggregateKind.AVG) {
      validTimesMultiplicity(cob, a, next);
      countStep(cob, a, local(a, A_SECOND_COLUMN), R_AMOUNT);
      return;
    }
    cob.aload(REGION).lload(local(a, A_SECOND_COLUMN)).lload(ENTRY);
    cob.invokestatic(CD_STATE, "testAndSetSeen", MethodTypeDesc.of(Z, CD_SEGMENT, J, J));
    cob.pop();
  }

  /** A 128-bit {@code SUM} or {@code AVG}: row by row, in native's overflow order. */
  private void reduceWideSum(CodeBuilder cob, int a, AggregateStep step) {
    String name = step.valueType() == KeyType.INT128 ? "sumInt128" : "sumUInt128";
    Label done = cob.newLabel();
    cob.lload(local(a, A_MULTIPLICITY)).lconst_0().lcmp().ifeq(done);
    tuplesLoop(
        cob,
        a,
        next ->
            rowsLoop(
                cob,
                a,
                () -> {
                  Label fits = cob.newLabel();
                  Label rowDone = cob.newLabel();
                  argument(cob, a, "int128LowAt", J);
                  cob.lstore(VALUE);
                  argument(cob, a, "int128HighAt", J);
                  cob.lstore(VALUE_HIGH);
                  cob.lload(local(a, A_FIRST_COLUMN)).lload(ENTRY).iconst_4().lshl().ladd();
                  cob.lstore(AT);
                  loadSum(cob);
                  pushSumOperands(cob, a, true);
                  cob.invokestatic(
                      CD_STEPS, name + "Overflows", MethodTypeDesc.of(Z, J, J, J, J, J));
                  cob.ifeq(fits);
                  cob.aload(FRAME).loadConstant(a).iload(AREA);
                  cob.invokevirtual(CD_FRAME, "recordSum", MethodTypeDesc.of(V, I, I));
                  cob.goto_(rowDone);
                  cob.labelBinding(fits);
                  MethodTypeDesc word = MethodTypeDesc.of(J, J, J, J, J, J);
                  cob.aload(REGION).lload(AT);
                  pushSumOperands(cob, a, true);
                  cob.invokestatic(CD_STEPS, name + "Low", word);
                  cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
                  cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
                  pushSumOperands(cob, a, true);
                  cob.invokestatic(CD_STEPS, name + "High", word);
                  cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
                  sumTail(cob, a, step);
                  cob.labelBinding(rowDone);
                }));
    cob.labelBinding(done);
  }

  /**
   * A floating {@code SUM} or {@code AVG}: each valid row's value times the multiplicity added as
   * one term to the compensated sum.
   */
  private void reduceFloatingSum(CodeBuilder cob, int a, AggregateStep step) {
    KeyType type = step.valueType();
    Label done = cob.newLabel();
    cob.lload(local(a, A_MULTIPLICITY)).lconst_0().lcmp().ifeq(done);
    tuplesLoop(
        cob,
        a,
        next -> {
          cob.lload(local(a, A_FIRST_COLUMN)).lload(ENTRY).iconst_4().lshl().ladd().lstore(AT);
          cob.aload(REGION).lload(AT);
          cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J));
          cob.invokestatic(CD_DOUBLE, "longBitsToDouble", MethodTypeDesc.of(D, J)).dstore(SUM);
          cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
          cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J));
          cob.invokestatic(CD_DOUBLE, "longBitsToDouble", MethodTypeDesc.of(D, J))
              .dstore(COMPENSATION);
          cob.lconst_0().lstore(R_VALID);
          rowsLoop(
              cob,
              a,
              () -> {
                if (type == KeyType.FLOAT) {
                  argument(cob, a, "floatAt", F);
                  cob.f2d();
                } else {
                  argument(cob, a, "doubleAt", D);
                }
                cob.lload(local(a, A_MULTIPLICITY)).l2d().dmul().dstore(VALUE);
                compensatedStep(cob);
                countValid(cob);
              });
          cob.lload(R_VALID).lconst_0().lcmp().ifeq(next);
          storeCompensated(cob);
          reducedTail(cob, a, step, next);
        });
    cob.labelBinding(done);
  }

  /**
   * {@code MIN} or {@code MAX}: the extreme of the valid rows under the comparison definition,
   * whose order is total, so offering it equals offering every row; then offered to every tuple.
   */
  private void reduceExtreme(CodeBuilder cob, int a, AggregateStep step) {
    KeyType type = step.valueType();
    boolean min = step.kind() == AggregateKind.MIN;
    Shape shape = Shape.of(type);
    cob.iconst_0().istore(R_ANY);
    // The extreme is read only once a row set it, but the verifier needs it assigned on every path.
    shape.zero(cob, R_TOTAL_LOW, R_TOTAL_HIGH);
    rowsLoop(
        cob,
        a,
        () -> {
          Label first = cob.newLabel();
          Label keep = cob.newLabel();
          shape.loadArgument(cob, (method, result) -> argument(cob, a, method, result));
          cob.iload(R_ANY).ifeq(first);
          shape.compareLocals(cob, type, min, VALUE, VALUE_HIGH, R_TOTAL_LOW, R_TOTAL_HIGH);
          cob.ifeq(keep);
          cob.labelBinding(first);
          shape.copy(cob, VALUE, VALUE_HIGH, R_TOTAL_LOW, R_TOTAL_HIGH);
          cob.iconst_1().istore(R_ANY);
          cob.labelBinding(keep);
        });
    Label done = cob.newLabel();
    cob.iload(R_ANY).ifeq(done);
    tuplesLoop(
        cob,
        a,
        next -> {
          shape.copy(cob, R_TOTAL_LOW, R_TOTAL_HIGH, VALUE, VALUE_HIGH);
          cob.lload(local(a, A_FIRST_COLUMN)).lload(ENTRY);
          if (shape.shift > 0) {
            cob.loadConstant(shape.shift).lshl();
          }
          cob.ladd().lstore(AT);
          Label seen = cob.newLabel();
          cob.aload(REGION).lload(local(a, A_SECOND_COLUMN)).lload(ENTRY);
          cob.invokestatic(CD_STATE, "testAndSetSeen", MethodTypeDesc.of(Z, CD_SEGMENT, J, J));
          cob.ifne(seen);
          shape.store(cob);
          cob.goto_(next);
          cob.labelBinding(seen);
          shape.compare(cob, type, min);
          cob.ifeq(next);
          shape.store(cob);
        });
    cob.labelBinding(done);
  }

  /** {@code local = base + capacity * offset}: the start of a state column in the area. */
  private static void column(CodeBuilder cob, int offset, int local) {
    cob.lload(BASE).lload(CAPACITY).loadConstant((long) offset).lmul().ladd().lstore(local);
  }

  /** Aggregate {@code a}'s update of the current entry; jumps to {@code next} when it skips. */
  private void step(CodeBuilder cob, int a, Label next) {
    AggregateStep step = steps.get(a);
    if (reads(step)) {
      // A factorized argument outside the key group is reduced by reduce<a> instead.
      cob.iload(local(a, A_PER_TUPLE)).ifne(next);
      if (fused(a)) {
        // The fused argument's nodes at the tuple's row; a null or failed value is skipped.
        cob.aload(local(a, A_POSITIONS)).iload(INDEX).iaload().istore(site.row());
        fusedValue = site.evaluate(a, next);
      } else {
        // row = argument base + position of the tuple; a null argument is skipped.
        cob.aload(local(a, A_POSITIONS)).iload(INDEX).iaload();
        cob.iload(local(a, A_ARG_BASE)).iadd().i2l().lstore(ROW);
        Label valid = cob.newLabel();
        cob.iload(local(a, A_NULLABLE)).ifeq(valid);
        cob.aload(local(a, A_VALIDITY)).lload(ROW);
        cob.invokestatic(CD_OPS, "bit", MethodTypeDesc.of(Z, CD_SEGMENT, J));
        cob.ifeq(next);
        cob.labelBinding(valid);
      }
    }
    switch (step.kind()) {
      case COUNT_STAR, COUNT ->
          countStep(cob, a, local(a, A_FIRST_COLUMN), local(a, A_MULTIPLICITY));
      case SUM, AVG -> sumStep(cob, a, step, next);
      case MIN, MAX -> extremeStep(cob, a, step, next);
      case PLUGIN -> throw new IllegalStateException(AggregateUpdateIR.PLUGIN_REFUSED);
      case COLLECT -> throw new IllegalStateException("COLLECT keeps the interpreted update");
    }
  }

  /** Adds long local {@code amount} to the count column at {@code column}, or records overflow. */
  private void countStep(CodeBuilder cob, int a, int column, int amount) {
    Label fits = cob.newLabel();
    Label done = cob.newLabel();
    cob.lload(column).lload(ENTRY).iconst_3().lshl().ladd().lstore(AT);
    cob.aload(REGION)
        .lload(AT)
        .invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J));
    cob.lstore(SUM_LOW);
    cob.lload(SUM_LOW).lload(amount);
    cob.invokestatic(CD_STEPS, "addCountOverflows", MethodTypeDesc.of(Z, J, J));
    cob.ifeq(fits);
    cob.aload(FRAME).loadConstant(a).iload(AREA).lload(SUM_LOW).lload(amount);
    cob.invokevirtual(CD_FRAME, "recordCount", MethodTypeDesc.of(V, I, I, J, J));
    cob.goto_(done);
    cob.labelBinding(fits);
    cob.aload(REGION).lload(AT);
    cob.lload(SUM_LOW).lload(amount);
    cob.invokestatic(CD_STEPS, "addCount", MethodTypeDesc.of(J, J, J));
    cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
    cob.labelBinding(done);
  }

  private void recordSum(CodeBuilder cob, int a, Label next) {
    cob.aload(FRAME).loadConstant(a).iload(AREA);
    cob.invokevirtual(CD_FRAME, "recordSum", MethodTypeDesc.of(V, I, I));
    cob.goto_(next);
  }

  /** {@code SUM} marks the entry seen; {@code AVG} counts the multiplicity. */
  private void sumTail(CodeBuilder cob, int a, AggregateStep step) {
    if (step.kind() == AggregateKind.AVG) {
      countStep(cob, a, local(a, A_SECOND_COLUMN), local(a, A_MULTIPLICITY));
      return;
    }
    cob.aload(REGION).lload(local(a, A_SECOND_COLUMN)).lload(ENTRY);
    cob.invokestatic(CD_STATE, "testAndSetSeen", MethodTypeDesc.of(Z, CD_SEGMENT, J, J));
    cob.pop();
  }

  private void sumStep(CodeBuilder cob, int a, AggregateStep step, Label next) {
    KeyType type = step.valueType();
    boolean floating = type == KeyType.FLOAT || type == KeyType.DOUBLE;
    boolean wide = type == KeyType.INT128 || type == KeyType.UINT128;
    if (floating || wide) {
      // A floating or 128-bit value with multiplicity 0 is not added, nor counted or marked.
      cob.lload(local(a, A_MULTIPLICITY)).lconst_0().lcmp().ifeq(next);
    }
    cob.lload(local(a, A_FIRST_COLUMN)).lload(ENTRY).iconst_4().lshl().ladd().lstore(AT);
    if (floating) {
      floatingSum(cob, a, type);
    } else {
      cob.aload(REGION).lload(AT);
      cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J)).lstore(SUM_LOW);
      cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
      cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J)).lstore(SUM_HIGH);
      String name;
      MethodTypeDesc test;
      MethodTypeDesc word;
      if (wide) {
        argument(cob, a, "int128LowAt", J);
        cob.lstore(VALUE);
        argument(cob, a, "int128HighAt", J);
        cob.lstore(VALUE_HIGH);
        name = type == KeyType.INT128 ? "sumInt128" : "sumUInt128";
        test = MethodTypeDesc.of(Z, J, J, J, J, J);
        word = MethodTypeDesc.of(J, J, J, J, J, J);
      } else {
        widened(cob, a, type);
        cob.lstore(VALUE);
        name = signed(type) ? "sumSigned" : "sumUnsigned";
        test = MethodTypeDesc.of(Z, J, J, J, J);
        word = MethodTypeDesc.of(J, J, J, J, J);
      }
      Label fits = cob.newLabel();
      pushSumOperands(cob, a, wide);
      cob.invokestatic(CD_STEPS, name + "Overflows", test);
      cob.ifeq(fits);
      recordSum(cob, a, next);
      cob.labelBinding(fits);
      cob.aload(REGION).lload(AT);
      pushSumOperands(cob, a, wide);
      cob.invokestatic(CD_STEPS, name + "Low", word);
      cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
      cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
      pushSumOperands(cob, a, wide);
      cob.invokestatic(CD_STEPS, name + "High", word);
      cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
    }
    sumTail(cob, a, step);
  }

  private void pushSumOperands(CodeBuilder cob, int a, boolean wide) {
    cob.lload(SUM_LOW).lload(SUM_HIGH).lload(VALUE);
    if (wide) {
      cob.lload(VALUE_HIGH);
    }
    cob.lload(local(a, A_MULTIPLICITY));
  }

  /** The compensated {@code double} sum plus the value times the multiplicity, as one term. */
  private void floatingSum(CodeBuilder cob, int a, KeyType type) {
    if (type == KeyType.FLOAT) {
      argument(cob, a, "floatAt", F);
      cob.f2d();
    } else {
      argument(cob, a, "doubleAt", D);
    }
    cob.lload(local(a, A_MULTIPLICITY)).l2d().dmul().dstore(VALUE);
    cob.aload(REGION).lload(AT);
    cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J));
    cob.invokestatic(CD_DOUBLE, "longBitsToDouble", MethodTypeDesc.of(D, J)).dstore(SUM);
    cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
    cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J));
    cob.invokestatic(CD_DOUBLE, "longBitsToDouble", MethodTypeDesc.of(D, J)).dstore(COMPENSATION);
    compensatedStep(cob);
    storeCompensated(cob);
  }

  /**
   * {@code (SUM, COMPENSATION) += VALUE} through the compensated-sum steps; both words are computed
   * from the words before the step.
   */
  private static void compensatedStep(CodeBuilder cob) {
    MethodTypeDesc step = MethodTypeDesc.of(D, D, D, D);
    cob.dload(SUM).dload(COMPENSATION).dload(VALUE);
    cob.invokestatic(CD_STEPS, "compensatedCompensation", step);
    cob.dload(SUM).dload(COMPENSATION).dload(VALUE);
    cob.invokestatic(CD_STEPS, "compensatedSum", step).dstore(SUM);
    cob.dstore(COMPENSATION);
  }

  /** Stores {@code SUM} and {@code COMPENSATION} at {@code AT} and {@code AT + 8}. */
  private static void storeCompensated(CodeBuilder cob) {
    cob.aload(REGION).lload(AT);
    cob.dload(SUM).invokestatic(CD_DOUBLE, "doubleToRawLongBits", MethodTypeDesc.of(J, D));
    cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
    cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
    cob.dload(COMPENSATION).invokestatic(CD_DOUBLE, "doubleToRawLongBits", MethodTypeDesc.of(J, D));
    cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
  }

  /**
   * Pushes {@code VectorOps.<method>(data, row)} of aggregate {@code a}'s argument, or for a fused
   * argument the evaluated value's word that {@code method} would read.
   */
  private void argument(CodeBuilder cob, int a, String method, ClassDesc result) {
    if (!fused(a)) {
      argumentAt(cob, local(a, A_DATA), method, result);
      return;
    }
    switch (method) {
      case "byteAt", "shortAt", "intAt" -> cob.iload(fusedValue[0]);
      case "longAt", "int128LowAt" -> cob.lload(fusedValue[0]);
      case "int128HighAt" -> cob.lload(fusedValue[1]);
      case "floatAt" -> cob.fload(fusedValue[0]);
      case "doubleAt" -> cob.dload(fusedValue[0]);
      default -> throw new IllegalArgumentException("no fused argument read " + method);
    }
  }

  /**
   * Pushes {@code VectorOps.<method>(data, row)} of the argument whose data is local {@code data}.
   */
  private static void argumentAt(CodeBuilder cob, int data, String method, ClassDesc result) {
    cob.aload(data).lload(ROW);
    cob.invokestatic(CD_OPS, method, MethodTypeDesc.of(result, CD_SEGMENT, J));
  }

  private static boolean signed(KeyType type) {
    return switch (type) {
      case INT8, INT16, INT32, INT64, INT128 -> true;
      case UINT8, UINT16, UINT32, UINT64, UINT128 -> false;
      case BOOL, FLOAT, DOUBLE, STRING, INTERNAL_ID, INTERVAL ->
          throw new IllegalArgumentException("no integer sum over " + type);
    };
  }

  /**
   * Pushes the integer argument widened to 64 bits: sign-extended, or zero-extended if unsigned.
   */
  private void widened(CodeBuilder cob, int a, KeyType type) {
    switch (type) {
      case INT8, UINT8 -> {
        argument(cob, a, "byteAt", ConstantDescs.CD_byte);
        if (type == KeyType.UINT8) {
          cob.loadConstant(0xFF).iand();
        }
        cob.i2l();
      }
      case INT16, UINT16 -> {
        argument(cob, a, "shortAt", ConstantDescs.CD_short);
        if (type == KeyType.UINT16) {
          cob.loadConstant(0xFFFF).iand();
        }
        cob.i2l();
      }
      case INT32, UINT32 -> {
        argument(cob, a, "intAt", I);
        cob.i2l();
        if (type == KeyType.UINT32) {
          cob.loadConstant(0xFFFF_FFFFL).land();
        }
      }
      case INT64, UINT64 -> argument(cob, a, "longAt", J);
      case BOOL, FLOAT, DOUBLE, STRING, INTERNAL_ID, INTERVAL, INT128, UINT128 ->
          throw new IllegalArgumentException("no integer sum over " + type);
    }
  }

  /**
   * {@code MIN} or {@code MAX}: the first value of an entry is stored and marks it seen; a later
   * one is stored when the comparison definition orders it before (after) the stored value.
   */
  private void extremeStep(CodeBuilder cob, int a, AggregateStep step, Label next) {
    KeyType type = step.valueType();
    boolean min = step.kind() == AggregateKind.MIN;
    Shape shape = Shape.of(type);
    cob.lload(local(a, A_FIRST_COLUMN)).lload(ENTRY);
    if (shape.shift > 0) {
      cob.loadConstant(shape.shift).lshl();
    }
    cob.ladd().lstore(AT);
    shape.loadArgument(cob, (method, result) -> argument(cob, a, method, result));
    Label seen = cob.newLabel();
    cob.aload(REGION).lload(local(a, A_SECOND_COLUMN)).lload(ENTRY);
    cob.invokestatic(CD_STATE, "testAndSetSeen", MethodTypeDesc.of(Z, CD_SEGMENT, J, J));
    cob.ifne(seen);
    shape.store(cob);
    cob.goto_(next);
    cob.labelBinding(seen);
    shape.compare(cob, type, min);
    cob.ifeq(next);
    shape.store(cob);
  }

  /** How a {@code MIN}/{@code MAX} value type is loaded, stored and compared. */
  private enum Shape {
    BYTE(0, ConstantDescs.CD_byte, "getByte"),
    SHORT(1, ConstantDescs.CD_short, "getShort"),
    INT(2, ConstantDescs.CD_int, "getInt"),
    LONG(3, ConstantDescs.CD_long, "getLong"),
    FLOAT(2, ConstantDescs.CD_int, "getInt"),
    DOUBLE(3, ConstantDescs.CD_long, "getLong"),
    WIDE(4, ConstantDescs.CD_long, "getLong");

    final int shift;

    /** The type of one stored value word and the {@link StateOps} method that loads it. */
    final ClassDesc stateType;

    final String getter;

    Shape(int shift, ClassDesc stateType, String getter) {
      this.shift = shift;
      this.stateType = stateType;
      this.getter = getter;
    }

    static Shape of(KeyType type) {
      return switch (type) {
        case INT8, UINT8 -> BYTE;
        case INT16, UINT16 -> SHORT;
        case INT32, UINT32 -> INT;
        case INT64, UINT64 -> LONG;
        case FLOAT -> FLOAT;
        case DOUBLE -> DOUBLE;
        case INT128, UINT128 -> WIDE;
        case BOOL, STRING, INTERNAL_ID, INTERVAL ->
            throw new IllegalArgumentException("no generated MIN or MAX over " + type);
      };
    }

    /**
     * Loads the argument into {@code VALUE} (and high); {@code read} pushes the value the {@code
     * VectorOps} method it names would read.
     */
    void loadArgument(CodeBuilder cob, java.util.function.BiConsumer<String, ClassDesc> read) {
      switch (this) {
        case BYTE -> {
          read.accept("byteAt", ConstantDescs.CD_byte);
          cob.istore(VALUE);
        }
        case SHORT -> {
          read.accept("shortAt", ConstantDescs.CD_short);
          cob.istore(VALUE);
        }
        case INT -> {
          read.accept("intAt", I);
          cob.istore(VALUE);
        }
        case LONG -> {
          read.accept("longAt", J);
          cob.lstore(VALUE);
        }
        case FLOAT -> {
          read.accept("floatAt", F);
          cob.fstore(VALUE);
        }
        case DOUBLE -> {
          read.accept("doubleAt", D);
          cob.dstore(VALUE);
        }
        case WIDE -> {
          read.accept("int128LowAt", J);
          cob.lstore(VALUE);
          read.accept("int128HighAt", J);
          cob.lstore(VALUE_HIGH);
        }
      }
    }

    /** Stores {@code VALUE} at {@code AT}, in the state layout of the interpreted updates. */
    void store(CodeBuilder cob) {
      cob.aload(REGION).lload(AT);
      switch (this) {
        case BYTE -> {
          cob.iload(VALUE).i2b();
          cob.invokestatic(
              CD_STATE, "setByte", MethodTypeDesc.of(V, CD_SEGMENT, J, ConstantDescs.CD_byte));
        }
        case SHORT -> {
          cob.iload(VALUE).i2s();
          cob.invokestatic(
              CD_STATE, "setShort", MethodTypeDesc.of(V, CD_SEGMENT, J, ConstantDescs.CD_short));
        }
        case INT -> {
          cob.iload(VALUE);
          cob.invokestatic(CD_STATE, "setInt", MethodTypeDesc.of(V, CD_SEGMENT, J, I));
        }
        case LONG -> {
          cob.lload(VALUE);
          cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
        }
        case FLOAT -> {
          cob.fload(VALUE).invokestatic(CD_FLOAT, "floatToIntBits", MethodTypeDesc.of(I, F));
          cob.invokestatic(CD_STATE, "setInt", MethodTypeDesc.of(V, CD_SEGMENT, J, I));
        }
        case DOUBLE -> {
          cob.dload(VALUE).invokestatic(CD_DOUBLE, "doubleToLongBits", MethodTypeDesc.of(J, D));
          cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
        }
        case WIDE -> {
          cob.lload(VALUE);
          cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
          cob.aload(REGION).lload(AT).loadConstant(8L).ladd().lload(VALUE_HIGH);
          cob.invokestatic(CD_STATE, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
        }
      }
    }

    /** Pushes whether {@code VALUE} wins over the stored value. */
    void compare(CodeBuilder cob, KeyType type, boolean min) {
      String order = min ? "lessThan" : "greaterThan";
      switch (this) {
        case BYTE, SHORT, INT, LONG -> {
          ClassDesc width = stateType;
          if (this == LONG) {
            cob.lload(VALUE);
          } else {
            cob.iload(VALUE);
          }
          cob.aload(REGION).lload(AT);
          cob.invokestatic(CD_STATE, getter, MethodTypeDesc.of(width, CD_SEGMENT, J));
          cob.invokestatic(
              CD_COMPARE, order + definitionType(type), MethodTypeDesc.of(Z, width, width));
        }
        case FLOAT -> {
          cob.fload(VALUE);
          cob.aload(REGION).lload(AT);
          cob.invokestatic(CD_STATE, "getInt", MethodTypeDesc.of(I, CD_SEGMENT, J));
          cob.invokestatic(CD_FLOAT, "intBitsToFloat", MethodTypeDesc.of(F, I));
          cob.invokestatic(
              CD_COMPARE,
              (min ? "totalLessThan" : "totalGreaterThan") + "Float",
              MethodTypeDesc.of(Z, F, F));
        }
        case DOUBLE -> {
          cob.dload(VALUE);
          cob.aload(REGION).lload(AT);
          cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J));
          cob.invokestatic(CD_DOUBLE, "longBitsToDouble", MethodTypeDesc.of(D, J));
          cob.invokestatic(
              CD_COMPARE,
              (min ? "totalLessThan" : "totalGreaterThan") + "Double",
              MethodTypeDesc.of(Z, D, D));
        }
        case WIDE -> {
          cob.lload(VALUE).lload(VALUE_HIGH);
          cob.aload(REGION).lload(AT);
          cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J));
          cob.aload(REGION).lload(AT).loadConstant(8L).ladd();
          cob.invokestatic(CD_STATE, "getLong", MethodTypeDesc.of(J, CD_SEGMENT, J));
          cob.invokestatic(
              CD_INT128,
              order + (type == KeyType.INT128 ? "Int128" : "UInt128"),
              MethodTypeDesc.of(Z, J, J, J, J));
        }
      }
    }

    /** Stores this shape's zero in {@code to} (and {@code toHigh}). */
    void zero(CodeBuilder cob, int to, int toHigh) {
      switch (this) {
        case BYTE, SHORT, INT -> cob.iconst_0().istore(to);
        case LONG -> cob.lconst_0().lstore(to);
        case FLOAT -> cob.fconst_0().fstore(to);
        case DOUBLE -> cob.dconst_0().dstore(to);
        case WIDE -> {
          cob.lconst_0().lstore(to);
          cob.lconst_0().lstore(toHigh);
        }
      }
    }

    /**
     * Copies the value in {@code from} (and {@code fromHigh}) to {@code to} (and {@code toHigh}).
     */
    void copy(CodeBuilder cob, int from, int fromHigh, int to, int toHigh) {
      switch (this) {
        case BYTE, SHORT, INT -> cob.iload(from).istore(to);
        case LONG -> cob.lload(from).lstore(to);
        case FLOAT -> cob.fload(from).fstore(to);
        case DOUBLE -> cob.dload(from).dstore(to);
        case WIDE -> {
          cob.lload(from).lstore(to);
          cob.lload(fromHigh).lstore(toHigh);
        }
      }
    }

    /** Pushes whether the value in {@code left} wins over the value in {@code right}. */
    void compareLocals(
        CodeBuilder cob,
        KeyType type,
        boolean min,
        int left,
        int leftHigh,
        int right,
        int rightHigh) {
      String order = min ? "lessThan" : "greaterThan";
      switch (this) {
        case BYTE, SHORT, INT -> {
          cob.iload(left).iload(right);
          cob.invokestatic(
              CD_COMPARE, order + definitionType(type), MethodTypeDesc.of(Z, stateType, stateType));
        }
        case LONG -> {
          cob.lload(left).lload(right);
          cob.invokestatic(CD_COMPARE, order + definitionType(type), MethodTypeDesc.of(Z, J, J));
        }
        case FLOAT -> {
          cob.fload(left).fload(right);
          cob.invokestatic(
              CD_COMPARE,
              (min ? "totalLessThan" : "totalGreaterThan") + "Float",
              MethodTypeDesc.of(Z, F, F));
        }
        case DOUBLE -> {
          cob.dload(left).dload(right);
          cob.invokestatic(
              CD_COMPARE,
              (min ? "totalLessThan" : "totalGreaterThan") + "Double",
              MethodTypeDesc.of(Z, D, D));
        }
        case WIDE -> {
          cob.lload(left).lload(leftHigh).lload(right).lload(rightHigh);
          cob.invokestatic(
              CD_INT128,
              order + (type == KeyType.INT128 ? "Int128" : "UInt128"),
              MethodTypeDesc.of(Z, J, J, J, J));
        }
      }
    }

    private static String definitionType(KeyType type) {
      return switch (type) {
        case INT8 -> "Int8";
        case INT16 -> "Int16";
        case INT32 -> "Int32";
        case INT64 -> "Int64";
        case UINT8 -> "UInt8";
        case UINT16 -> "UInt16";
        case UINT32 -> "UInt32";
        case UINT64 -> "UInt64";
        case BOOL, FLOAT, DOUBLE, INT128, UINT128, STRING, INTERNAL_ID, INTERVAL ->
            throw new IllegalArgumentException("no integer comparison over " + type);
      };
    }
  }
}
