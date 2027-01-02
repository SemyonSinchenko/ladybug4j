package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorOps;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The trusted emitter of generated stages. It emits, through the JDK ClassFile API, one class per
 * validated {@link StageIR} and its {@link Partition}: a final class implementing {@link
 * CompiledStage} with one {@link StageConstants} field, a constructor, {@code run(StageFrame)}
 * calling {@code run<i>} in run order and returning {@code false} at the first failing run, and one
 * method per run. A rows run hoists its column fields into locals, loops over its domain's mask
 * words with a dense counted loop for an {@code ALL} selection and a set-bit loop otherwise,
 * evaluates a lone error-free filter a word at a time, collects Boolean and validity outputs in
 * word locals, counts each filter step's rows, and reports an emptied step; a batch run and a rows
 * run's prelude evaluate flat nodes once per batch. {@code CASE} is a branch-free select, or
 * guarded per-row branches when a branch node can fail.
 *
 * <p>Each operation is an {@code invokestatic} of its definition method, the method the build-time
 * kernels call; the null rules are applied around the call as {@link
 * io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter} applies them. A definition is
 * resolved by its owner class, its name, and the parameter and return types of the node's physical
 * types; one that does not resolve to exactly one public static method fails emission with {@link
 * EmitFailure}, which the compiler reports as {@link FallbackReason#EMIT_FAILED}.
 *
 * <p>The deferred first-error protocol: a failing definition records, per fallible node, the lowest
 * failing row and its native failure through {@link StageFrame#recordFailure}; a rows run then
 * continues with the next row and returns {@code false} after its loop, a batch run returns {@code
 * false} at once, and the region state raises the recorded error.
 *
 * <p>No literal value, identifier, query text, or path enters the class: values are read from the
 * constant slots. The only operands of the code are frame and slot indices, loop and word
 * constants, and the decimal kernels' precision bounds and rescaling factors, which are
 * compile-time constants of the stage.
 *
 * <p>Lifetime: stateless; one instance per emitted class.
 */
final class StageBytecodeEmitter {

  /** The package of every generated stage class, the package of {@code HiddenStageHost}. */
  static final String PACKAGE = "io.github.semyonsinchenko.ladybug4j.codegen.generated";

  /**
   * The emitter version, part of every stage cache key. Version 3 is the first bytecode emitter;
   * versions 1 and 2 were the source renderer's, so no key of a source-rendered stage can match.
   */
  static final int VERSION = 5;

  /** A stage this emitter cannot emit; the region falls back with {@code EMIT_FAILED}. */
  static final class EmitFailure extends RuntimeException {
    EmitFailure(String detail) {
      super(detail);
    }
  }

  private static final String KERNEL_PACKAGE =
      "io.github.semyonsinchenko.ladybug4j.function.kernel.";
  private static final ClassDesc CD_FRAME = desc(StageFrame.class);
  private static final ClassDesc CD_CONSTANTS = desc(StageConstants.class);
  private static final ClassDesc CD_OPS = desc(VectorOps.class);
  // By name: a class literal would load VectorFlavors, which needs the Vector API module.
  private static final ClassDesc CD_FLAVORS =
      ClassDesc.of("io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorFlavors");
  private static final ClassDesc CD_STAGE = desc(CompiledStage.class);
  private static final ClassDesc CD_OPERATOR_STAGE = desc(CompiledOperatorStage.class);
  private static final ClassDesc CD_OPERATOR_FRAME =
      desc(io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame.class);
  private static final ClassDesc CD_SINK = desc(ErrorSink.class);
  private static final ClassDesc CD_FAILURE = desc(FunctionValueException.class);
  private static final ClassDesc CD_SEGMENT = desc(MemorySegment.class);
  private static final ClassDesc CD_SEGMENTS = CD_SEGMENT.arrayType();
  private static final ClassDesc CD_INTS = ConstantDescs.CD_int.arrayType();
  private static final ClassDesc CD_LONGS = ConstantDescs.CD_long.arrayType();
  private static final ClassDesc CD_BOOLEANS = ConstantDescs.CD_boolean.arrayType();
  private static final ClassDesc CD_MATH = ClassDesc.of("java.lang.Math");
  private static final ClassDesc CD_LONG = ClassDesc.of("java.lang.Long");
  private static final ClassDesc CD_DOUBLE = ClassDesc.of("java.lang.Double");
  private static final ClassDesc CD_FLOAT = ClassDesc.of("java.lang.Float");
  private static final MethodTypeDesc RUN_TYPE =
      MethodTypeDesc.of(ConstantDescs.CD_boolean, CD_FRAME);
  private static final MethodTypeDesc INT_INT_TO_INT =
      MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int, ConstantDescs.CD_int);
  private static final MethodTypeDesc STORE_WORD =
      MethodTypeDesc.of(
          ConstantDescs.CD_void, CD_SEGMENT, ConstantDescs.CD_int, ConstantDescs.CD_long);
  private static final MethodTypeDesc SEGMENT_LONG_TO_BOOLEAN =
      MethodTypeDesc.of(ConstantDescs.CD_boolean, CD_SEGMENT, ConstantDescs.CD_long);
  private static final MethodTypeDesc SEGMENT_LONG_TO_LONG =
      MethodTypeDesc.of(ConstantDescs.CD_long, CD_SEGMENT, ConstantDescs.CD_long);
  private static final MethodTypeDesc SLOT_TO_BOOLEAN =
      MethodTypeDesc.of(ConstantDescs.CD_boolean, ConstantDescs.CD_int);
  private static final MethodTypeDesc SLOT_TO_LONG =
      MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_int);
  private static final MethodTypeDesc SLOT_TO_INT =
      MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int);

  private static final MethodTypeDesc RECORD_FAILURE =
      MethodTypeDesc.of(
          ConstantDescs.CD_void, CD_FRAME, ConstantDescs.CD_int, ConstantDescs.CD_int, CD_FAILURE);

  /** The frame local of every run method; local 0 is {@code this}. */
  private static final int FRAME = 1;

  private final StageIR ir;
  private final Partition partition;
  private final ClassDesc self;
  private final int[] failSlot;
  private final int[] outputOf;

  /** The guarded CASE that emits a node inside its branch, or -1. */
  private final int[] guardOwner;

  /** Whether rows runs also get the counted loop for {@code ALL} selections. */
  private final boolean denseLoops;

  /** Whether a dense word filter of one comparison uses the Vector API flavor. */
  private final boolean vectorFlavors;

  /** The fused arguments and update of the aggregate sink the region feeds, or {@code null}. */
  private final FusedArguments fused;

  /** The aggregates per update group method of a fused class. */
  private final int groupSize;

  private StageBytecodeEmitter(
      StageIR ir,
      Partition partition,
      FusedArguments fused,
      String simpleName,
      boolean denseLoops,
      boolean vectorFlavors,
      int groupSize) {
    this.ir = ir;
    this.partition = partition;
    this.fused = fused;
    this.groupSize = groupSize;
    this.self = ClassDesc.of(PACKAGE + "." + simpleName);
    this.denseLoops = denseLoops;
    this.vectorFlavors = vectorFlavors;
    this.failSlot = new int[ir.nodes().size()];
    int next = 0;
    for (StageIR.Node node : ir.nodes()) {
      failSlot[node.id()] = node.fallible() ? next++ : -1;
    }
    // Each unflat node of a guarded CASE's branches belongs to its innermost guarded CASE, which
    // emits it inside the branch's block; outer CASEs have higher IDs, so inner ones win.
    this.guardOwner = new int[ir.nodes().size()];
    Arrays.fill(guardOwner, -1);
    for (int id = ir.nodes().size() - 1; id >= 0; id--) {
      StageIR.Node node = ir.nodes().get(id);
      if (node.op() == StageIR.Op.CASE && node.domain() != StageIR.FLAT && ir.guardedCase(node)) {
        for (int branch = 0; branch < node.inputs().size(); branch++) {
          for (int member : ir.caseBranch(node, branch)) {
            if (ir.nodes().get(member).domain() != StageIR.FLAT) {
              guardOwner[member] = id;
            }
          }
        }
      }
    }
    this.outputOf = new int[ir.nodes().size()];
    Arrays.fill(outputOf, -1);
    for (StageIR.WriteColumn write : ir.writes()) {
      outputOf[write.node()] = write.output();
    }
  }

  /**
   * The class bytes of class {@code simpleName} in {@link #PACKAGE}; without {@code denseLoops}
   * every rows run has only its set-bit loop, the form a stage over its bytecode budget falls back
   * to.
   *
   * @throws EmitFailure for a node whose definition does not resolve, or a shape with no emitted
   *     form
   */
  static byte[] emit(StageIR ir, Partition partition, String simpleName, boolean denseLoops) {
    return emit(ir, partition, simpleName, denseLoops, true);
  }

  /**
   * {@link #emit(StageIR, Partition, String, boolean)} with the Vector API flavor of dense word
   * filters switched on or off; a test compares both forms of one stage.
   */
  static byte[] emit(
      StageIR ir,
      Partition partition,
      String simpleName,
      boolean denseLoops,
      boolean vectorFlavors) {
    return new StageBytecodeEmitter(ir, partition, null, simpleName, denseLoops, vectorFlavors, 1)
        .build();
  }

  /**
   * The class bytes of a region whose class also updates the aggregate sink it feeds: the region's
   * runs as {@link #emit(StageIR, Partition, String, boolean, boolean)} emits them, without the
   * fused nodes, and the sink's update with {@code groupSize} aggregates per group method,
   * evaluating the fused arguments per row.
   */
  static byte[] emit(
      StageIR ir,
      Partition partition,
      FusedArguments fused,
      String simpleName,
      boolean denseLoops,
      boolean vectorFlavors,
      int groupSize) {
    return new StageBytecodeEmitter(
            ir, partition, fused, simpleName, denseLoops, vectorFlavors, groupSize)
        .build();
  }

  private byte[] build() {
    return ClassFile.of()
        .build(
            self,
            clb -> {
              clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER);
              clb.withSuperclass(ConstantDescs.CD_Object);
              if (fused == null) {
                clb.withInterfaceSymbols(CD_STAGE);
              } else {
                clb.withInterfaceSymbols(CD_STAGE, CD_OPERATOR_STAGE);
              }
              clb.withField("c$", CD_CONSTANTS, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
              clb.withMethodBody(
                  ConstantDescs.INIT_NAME,
                  MethodTypeDesc.of(ConstantDescs.CD_void, CD_CONSTANTS),
                  ClassFile.ACC_PUBLIC,
                  cob ->
                      cob.aload(0)
                          .invokespecial(
                              ConstantDescs.CD_Object,
                              ConstantDescs.INIT_NAME,
                              ConstantDescs.MTD_void)
                          .aload(0)
                          .aload(1)
                          .putfield(self, "c$", CD_CONSTANTS)
                          .return_());
              clb.withMethodBody("run", RUN_TYPE, ClassFile.ACC_PUBLIC, this::runAll);
              for (Partition.Run run : partition.runs()) {
                clb.withMethodBody(
                    "run" + run.index(), RUN_TYPE, 0, cob -> new RunWriter(run, cob).write());
              }
              if (fused != null) {
                AggregateUpdateEmitter.methods(
                    clb,
                    fused.update(),
                    self,
                    groupSize,
                    fused.roots(),
                    (cob, from, to) -> new ArgumentWriter(cob, from, to));
              }
            });
  }

  /** {@code run(StageFrame)}: each run in order, {@code false} at the first failing one. */
  private void runAll(CodeBuilder cob) {
    for (Partition.Run run : partition.runs()) {
      Label next = cob.newLabel();
      cob.aload(0).aload(FRAME).invokevirtual(self, "run" + run.index(), RUN_TYPE);
      cob.ifne(next);
      cob.iconst_0().ireturn();
      cob.labelBinding(next);
    }
    cob.iconst_1().ireturn();
  }

  /** One pushed value: the code that pushes it and its Java type. */
  private record Operand(Runnable push, Class<?> type) {}

  /** The locals of a computed node: its value (the low word of a two-word value), high, valid. */
  private record Locals(int value, int high, int valid) {}

  /** Where control goes after a fallible definition recorded its failure. */
  private enum FailureExit {
    /** The rows loop's next row ({@code continue}). */
    NEXT_ROW,
    /** The run returns {@code false}. */
    RETURN,
    /** The flat prelude of a rows run goes on; the run fails after its loop. */
    FALL_THROUGH
  }

  /**
   * Renders nodes over one row local and one frame local: the operand reads, the null rules and the
   * definition calls, the CASE forms and the deferred failure recording that region runs and the
   * fused aggregate update share. A subclass says which nodes it computes itself (the others are
   * read from their storage) and what follows a computed node.
   */
  private abstract class NodeWriter {
    /** The local holding the {@link StageFrame}. */
    final int frame;

    final CodeBuilder cob;

    /** The hoisted frame fields of the input columns, by {@code field$column}. */
    final Map<String, Integer> columns = new HashMap<>();

    /** The node locals of the body being emitted, including the prelude's. */
    final Map<Integer, Locals> nodeLocals = new HashMap<>();

    /** The constants local. */
    int constants;

    /**
     * The magic and shift locals of each constant divisor slot ({@link #hoistDivisorReciprocals}).
     */
    final Map<Integer, int[]> divisorLocals = new HashMap<>();

    /** The row local, -1 outside a rows loop. */
    int row = -1;

    /** The {@code continue} target of the loop body being emitted. */
    Label next;

    /**
     * While emitting the word-at-a-time body of a dense loop: inputs read as valid, and the
     * refinement collects its result bit instead of branching (see {@code RunWriter.wordFilter}).
     */
    boolean wordMode;

    /**
     * The frame fields input column {@code column} may need, in locals: its data, validity, base
     * and null flag, the offsets of a string, the two ID buffers of an internal ID, and the flat
     * row of a flat column.
     */
    void hoistColumn(int column) {
      StageIR.Column spec = ir.columns().get(column);
      hoist("data", column, CD_SEGMENTS);
      hoist("validity", column, CD_SEGMENTS);
      hoist("base", column, CD_INTS);
      hoist("mayHaveNulls", column, CD_BOOLEANS);
      if (spec.physicalType() == PhysicalTypeId.STRING) {
        hoist("offsets", column, CD_SEGMENTS);
      }
      if (spec.physicalType() == PhysicalTypeId.INTERNAL_ID) {
        hoist("tableIds", column, CD_SEGMENTS);
        hoist("idOffsets", column, CD_SEGMENTS);
      }
      if (spec.domain() == StageIR.FLAT || spec.encoding() == StageIR.Encoding.FLAT) {
        hoist("flatRow", column, CD_INTS);
      }
    }

    void readColumns(StageIR.Node node, Set<Integer> read) {
      if (node.op() == StageIR.Op.COLUMN) {
        read.add(node.column());
      }
      for (int input : node.inputs()) {
        StageIR.Node in = ir.nodes().get(input);
        if (in.op() == StageIR.Op.COLUMN) {
          read.add(in.column());
        }
      }
    }

    void hoist(String field, int column, ClassDesc arrayType) {
      boolean reference = arrayType.equals(CD_SEGMENTS);
      int slot = cob.allocateLocal(reference ? TypeKind.REFERENCE : TypeKind.INT);
      cob.aload(frame).getfield(CD_FRAME, field, arrayType).loadConstant(column);
      if (reference) {
        cob.aaload().astore(slot);
      } else if (arrayType.equals(CD_BOOLEANS)) {
        cob.baload().istore(slot);
      } else {
        cob.iaload().istore(slot);
      }
      columns.put(field + "$" + column, slot);
    }

    /** The hoisted local of frame field {@code field} of input column {@code column}. */
    int column(String field, int column) {
      Integer slot = columns.get(field + "$" + column);
      if (slot == null) {
        throw new EmitFailure("frame field " + field + " of column " + column + " is not hoisted");
      }
      return slot;
    }

    void rowNode(int nodeId) {
      StageIR.Node node = ir.nodes().get(nodeId);
      Locals locals = declaration(node);
      if (node.op() == StageIR.Op.CASE) {
        if (ir.guardedCase(node)) {
          guardedBranches(node, 0, locals);
        } else {
          selectCase(node, locals);
        }
      } else {
        renderNode(node, locals, FailureExit.NEXT_ROW);
      }
      afterNode(node, locals);
    }

    /** Declares and zeroes a node's result and validity locals. */
    Locals declaration(StageIR.Node node) {
      Locals locals;
      if (wide(node.physicalType())) {
        locals =
            new Locals(
                cob.allocateLocal(TypeKind.LONG),
                cob.allocateLocal(TypeKind.LONG),
                cob.allocateLocal(TypeKind.INT));
        cob.lconst_0().lstore(locals.value());
        cob.lconst_0().lstore(locals.high());
      } else {
        TypeKind kind = kind(node.physicalType()).asLoadable();
        locals = new Locals(cob.allocateLocal(kind), -1, cob.allocateLocal(TypeKind.INT));
        zero(kind);
        cob.storeLocal(kind, locals.value());
      }
      cob.iconst_0().istore(locals.valid());
      nodeLocals.put(node.id(), locals);
      return locals;
    }

    /**
     * A branch-free CASE: value and validity of the first alternative whose WHEN is a valid true,
     * else of the ELSE; every branch value is already computed.
     */
    void selectCase(StageIR.Node node, Locals locals) {
      List<Integer> inputs = node.inputs();
      Label done = cob.newLabel();
      for (int i = 0; i + 1 < inputs.size(); i += 2) {
        StageIR.Node when = ir.nodes().get(inputs.get(i));
        StageIR.Node then = ir.nodes().get(inputs.get(i + 1));
        Label otherwise = cob.newLabel();
        validity(when);
        cob.ifeq(otherwise);
        value(when);
        cob.ifeq(otherwise);
        assignFrom(then, locals);
        cob.goto_(done);
        cob.labelBinding(otherwise);
      }
      assignFrom(ir.nodes().get(inputs.getLast()), locals);
      cob.labelBinding(done);
    }

    /** {@code result = value(source); valid = validity(source);} for a one-word CASE. */
    void assignFrom(StageIR.Node source, Locals locals) {
      value(source);
      cob.storeLocal(kind(source.physicalType()).asLoadable(), locals.value());
      validity(source);
      cob.istore(locals.valid());
    }

    /**
     * A guarded CASE from alternative {@code alternative} on: the WHEN's nodes, then a branch whose
     * THEN block computes only that branch's nodes, the ELSE innermost.
     */
    void guardedBranches(StageIR.Node node, int alternative, Locals locals) {
      List<Integer> inputs = node.inputs();
      int alternatives = (inputs.size() - 1) / 2;
      if (alternative == alternatives) {
        branchNodes(node, inputs.size() - 1);
        assignFrom(ir.nodes().get(inputs.getLast()), locals);
        return;
      }
      branchNodes(node, 2 * alternative);
      StageIR.Node when = ir.nodes().get(inputs.get(2 * alternative));
      StageIR.Node then = ir.nodes().get(inputs.get(2 * alternative + 1));
      Label otherwise = cob.newLabel();
      Label end = cob.newLabel();
      validity(when);
      cob.ifeq(otherwise);
      value(when);
      cob.ifeq(otherwise);
      branchNodes(node, 2 * alternative + 1);
      assignFrom(then, locals);
      cob.goto_(end);
      cob.labelBinding(otherwise);
      guardedBranches(node, alternative + 1, locals);
      cob.labelBinding(end);
    }

    /** The nodes of a guarded CASE's branch that the CASE itself emits, in node order. */
    void branchNodes(StageIR.Node node, int branch) {
      for (int member : ir.caseBranch(node, branch)) {
        if (guardOwner[member] == node.id()) {
          rowNode(member);
        }
      }
    }

    /**
     * One call node: its operands, then the null rule around the definition call, as {@code
     * KernelEmitter.render} applies it.
     */
    void renderNode(StageIR.Node node, Locals locals, FailureExit exit) {
      KernelDescriptor kernel = node.kernel();
      NullRule rule = kernel.nullRule();
      if (kernel.definition().isNone()) {
        throw new EmitFailure("no definition for " + StageIR.name(node));
      }
      List<Operand> arguments = new ArrayList<>();
      List<Operand> validities = new ArrayList<>();
      // A string column's offsets are read once per value into a range local, which under the
      // propagating rule is read only for a valid row.
      for (int k = 0; k < node.inputs().size(); k++) {
        StageIR.Node input = ir.nodes().get(node.inputs().get(k));
        Operand validity = new Operand(() -> validity(input), boolean.class);
        int range = -1;
        if (input.physicalType() == PhysicalTypeId.STRING
            && !input.constant()
            && rule != NullRule.NEVER_NULL_INPUT_SENSITIVE) {
          range = cob.allocateLocal(TypeKind.LONG);
          if (rule == NullRule.PROPAGATE) {
            int valid = cob.allocateLocal(TypeKind.INT);
            validity(input);
            cob.istore(valid);
            validity = new Operand(() -> cob.iload(valid), boolean.class);
            Label nullRow = cob.newLabel();
            Label read = cob.newLabel();
            cob.iload(valid).ifeq(nullRow);
            utf8Range(input);
            cob.goto_(read);
            cob.labelBinding(nullRow);
            cob.lconst_0();
            cob.labelBinding(read);
          } else {
            utf8Range(input);
          }
          cob.lstore(range);
        }
        if (rule != NullRule.NEVER_NULL_INPUT_SENSITIVE) {
          valueArguments(input, arguments, range);
        }
        validities.add(validity);
      }
      if (rule == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
        // The null-sensitive rule's definition arguments are the inputs' validity.
        arguments.addAll(validities);
      }
      // A decimal kernel's precision bound and rescaling factor are constants of the stage.
      for (long constant : ir.constants(node)) {
        arguments.add(new Operand(() -> cob.loadConstant(constant), long.class));
      }
      switch (rule) {
        case PROPAGATE -> propagate(node, arguments, validities, locals, exit);
        case THREE_VALUED_AND -> threeValued(node, arguments, validities, locals, false);
        case THREE_VALUED_OR -> threeValued(node, arguments, validities, locals, true);
        case NEVER_NULL_INPUT_SENSITIVE -> inputSensitive(node, validities, locals);
        case NEVER_NULL -> {
          requireOneWord(node);
          invoke(node, "", pushes(arguments), types(arguments), locals.value());
          cob.iconst_1().istore(locals.valid());
        }
        case IGNORE_NULLS ->
            throw new EmitFailure(
                kernel.implementation() + " has no scalar null rule and cannot be emitted");
      }
    }

    /**
     * The propagating rule: the definition runs only when every input is valid; with every input
     * known valid (a word-form body) it runs unconditionally. A two-word output calls its {@code
     * Low} and then its {@code High} definition; the high word's owns the sink and the failure.
     */
    void propagate(
        StageIR.Node node,
        List<Operand> arguments,
        List<Operand> validities,
        Locals locals,
        FailureExit exit) {
      Label skip = cob.newLabel();
      if (wordMode || validities.isEmpty()) {
        cob.iconst_1().istore(locals.valid());
      } else {
        int[] valid = new int[validities.size()];
        for (int i = 0; i < validities.size(); i++) {
          valid[i] = cob.allocateLocal(TypeKind.INT);
          validities.get(i).push().run();
          cob.istore(valid[i]);
        }
        cob.iload(valid[0]);
        for (int i = 1; i < valid.length; i++) {
          cob.iload(valid[i]).iand();
        }
        cob.istore(locals.valid());
        cob.iload(locals.valid()).ifeq(skip);
      }
      List<Class<?>> types = types(arguments);
      int[] temps = temps(arguments);
      List<Runnable> loads = loads(temps, types);
      boolean wideOutput = node.kernel().wideOutput();
      boolean carrying = node.kernel().carriesLowWord();
      int divisorSlot = constantDivisorSlot(node);
      if (divisorSlot >= 0) {
        // The constant divisor's reciprocal, computed when the constants were bound: high
        // multiplies per row instead of a division the JIT cannot strength-reduce.
        int[] reciprocal = divisorLocals.get(divisorSlot);
        List<Runnable> magicLoads = new ArrayList<>(loads);
        List<Class<?>> magicTypes = new ArrayList<>(types);
        magicLoads.add(() -> cob.lload(reciprocal[0]));
        magicTypes.add(long.class);
        magicLoads.add(() -> cob.iload(reciprocal[1]));
        magicTypes.add(int.class);
        if (carrying) {
          invoke(node, "ByMagicWide", magicLoads, magicTypes, locals.high());
          carriedLow(locals.value());
        } else {
          invoke(node, "ByMagic", magicLoads, magicTypes, locals.value());
        }
      } else if (carrying) {
        // One call computes both words: the high word returned, the low word carried by the sink.
        invoke(node, "Wide", loads, types, locals.high());
        carriedLow(locals.value());
      } else if (wideOutput) {
        invoke(node, "Low", loads, types, locals.value());
        invoke(node, "High", loads, types, locals.high());
      } else {
        invoke(node, "", loads, types, locals.value());
      }
      if (node.kernel().errorBehavior() != ErrorBehavior.NEVER) {
        failure(node, carrying ? "Wide" : wideOutput ? "High" : "", loads, types, exit);
      }
      cob.labelBinding(skip);
    }

    /** Stores the low word a carrying definition just handed to the frame's sink. */
    void carriedLow(int slot) {
      cob.aload(frame)
          .getfield(CD_FRAME, "errors", CD_SINK)
          .invokevirtual(CD_SINK, "carriedLow", MethodTypeDesc.of(ConstantDescs.CD_long))
          .lstore(slot);
    }

    /**
     * The constant slot of a node's divisor when its definition has a reciprocal overload and the
     * divisor is a stage constant, or -1.
     */
    int constantDivisorSlot(StageIR.Node node) {
      if (!node.kernel().hasReciprocalDivisorOverload()) {
        return -1;
      }
      StageIR.Node divisor = ir.nodes().get(node.inputs().get(1));
      return divisor.constant() ? divisor.slot() : -1;
    }

    /**
     * Whether a fallible node may run on every lane of a word-form body, with its failure checked
     * once per word: its definition never throws on any input bit pattern and at most records a
     * failure in the sink, so a null or unselected lane's garbage costs nothing but a failure the
     * word's per-row re-run discards. The fixed-width signed divisions and remainders by a constant
     * divisor run their {@code ByMagic} overload, a high multiply, or for a divisor without a
     * reciprocal the plain overload, which replaces a zero divisor before dividing.
     */
    boolean deferrable(StageIR.Node node) {
      KernelDescriptor kernel = node.kernel();
      if (kernel == null || kernel.wideOutput()) {
        return false;
      }
      return kernel.throwFree()
          || constantDivisorSlot(node) >= 0
              && kernel.definition().owner().equals("ArithmeticDefinitions");
    }

    /**
     * The reciprocal and shift of every constant divisor of the stage, in locals at method entry: a
     * row then reads two locals rather than the constants' arrays, which C2 must reload per row
     * when the loop stores to a heap array of the same type.
     */
    void hoistDivisorReciprocals() {
      for (StageIR.Node node : ir.nodes()) {
        int slot = node.kernel() == null ? -1 : constantDivisorSlot(node);
        if (slot < 0 || divisorLocals.containsKey(slot)) {
          continue;
        }
        int magic = cob.allocateLocal(TypeKind.LONG);
        int shift = cob.allocateLocal(TypeKind.INT);
        constantsCall(slot, "divisorMagicAt", ConstantDescs.CD_long);
        cob.lstore(magic);
        constantsCall(slot, "divisorShiftAt", ConstantDescs.CD_int);
        cob.istore(shift);
        divisorLocals.put(slot, new int[] {magic, shift});
      }
    }

    void constantsCall(int slot, String method, ClassDesc returnType) {
      cob.aload(constants).loadConstant(slot);
      cob.invokevirtual(CD_CONSTANTS, method, MethodTypeDesc.of(returnType, ConstantDescs.CD_int));
    }

    /**
     * Kleene logic over two Boolean inputs whose values are read even when null: the result is
     * valid when both inputs are, or when one valid input dominates.
     */
    void threeValued(
        StageIR.Node node,
        List<Operand> arguments,
        List<Operand> validities,
        Locals locals,
        boolean disjunction) {
      requireOneWord(node);
      if (arguments.size() < 2 || validities.size() < 2) {
        throw new EmitFailure(StageIR.name(node) + ": a three-valued rule needs two inputs");
      }
      List<Class<?>> types = new ArrayList<>();
      int[] values = new int[arguments.size()];
      for (int i = 0; i < arguments.size(); i++) {
        values[i] = cob.allocateLocal(TypeKind.INT);
        arguments.get(i).push().run();
        cob.istore(values[i]);
        types.add(boolean.class);
      }
      int[] valid = new int[validities.size()];
      for (int i = 0; i < validities.size(); i++) {
        valid[i] = cob.allocateLocal(TypeKind.INT);
        validities.get(i).push().run();
        cob.istore(valid[i]);
      }
      invoke(node, "", loads(values, types), types, locals.value());
      cob.iload(valid[0]).iload(valid[1]).iand();
      cob.iload(valid[0]).iload(values[0]);
      if (!disjunction) {
        cob.iconst_1().ixor();
      }
      cob.iand().ior();
      cob.iload(valid[1]).iload(values[1]);
      if (!disjunction) {
        cob.iconst_1().ixor();
      }
      cob.iand().ior().istore(locals.valid());
    }

    /** The null-sensitive rule: the definition reads the inputs' validity, the result is valid. */
    void inputSensitive(StageIR.Node node, List<Operand> validities, Locals locals) {
      requireOneWord(node);
      List<Class<?>> types = new ArrayList<>();
      int[] valid = new int[validities.size()];
      for (int i = 0; i < validities.size(); i++) {
        valid[i] = cob.allocateLocal(TypeKind.INT);
        validities.get(i).push().run();
        cob.istore(valid[i]);
        types.add(boolean.class);
      }
      invoke(node, "", loads(valid, types), types, locals.value());
      cob.iconst_1().istore(locals.valid());
    }

    void requireOneWord(StageIR.Node node) {
      if (node.kernel().wideOutput()) {
        throw new EmitFailure(
            StageIR.name(node) + ": a two-word output needs the propagating null rule");
      }
    }

    void utf8Range(StageIR.Node input) {
      int column = input.column();
      cob.aload(column("data", column));
      cob.aload(column("offsets", column));
      cob.iload(column("base", column));
      rowOf(input);
      cob.invokestatic(
          CD_OPS,
          "utf8Range",
          MethodTypeDesc.of(
              ConstantDescs.CD_long,
              CD_SEGMENT,
              CD_SEGMENT,
              ConstantDescs.CD_int,
              ConstantDescs.CD_int));
    }

    /** Hoists each argument into a local of its type, read by the call and the failure method. */
    int[] temps(List<Operand> arguments) {
      int[] temps = new int[arguments.size()];
      for (int i = 0; i < arguments.size(); i++) {
        TypeKind kind = TypeKind.from(desc(arguments.get(i).type())).asLoadable();
        arguments.get(i).push().run();
        temps[i] = cob.allocateLocal(kind);
        cob.storeLocal(kind, temps[i]);
      }
      return temps;
    }

    List<Runnable> loads(int[] temps, List<Class<?>> types) {
      List<Runnable> loads = new ArrayList<>(temps.length);
      for (int i = 0; i < temps.length; i++) {
        int temp = temps[i];
        TypeKind kind = TypeKind.from(desc(types.get(i))).asLoadable();
        loads.add(() -> cob.loadLocal(kind, temp));
      }
      return loads;
    }

    static List<Runnable> pushes(List<Operand> operands) {
      List<Runnable> pushes = new ArrayList<>(operands.size());
      for (Operand operand : operands) {
        pushes.add(operand.push());
      }
      return pushes;
    }

    static List<Class<?>> types(List<Operand> operands) {
      List<Class<?>> types = new ArrayList<>(operands.size());
      for (Operand operand : operands) {
        types.add(operand.type());
      }
      return types;
    }

    /**
     * {@code result = Owner.method<suffix>(arguments[, f.errors])}: the definition resolved exactly
     * from the argument types and the node's result type.
     */
    void invoke(
        StageIR.Node node,
        String suffix,
        List<Runnable> arguments,
        List<Class<?>> types,
        int result) {
      KernelMethod definition = node.kernel().definition();
      boolean fallible =
          node.kernel().errorBehavior() != ErrorBehavior.NEVER && !suffix.endsWith("Low");
      List<Class<?>> parameters = new ArrayList<>(types);
      if (fallible) {
        parameters.add(ErrorSink.class);
      }
      Class<?> returnType = wide(node.physicalType()) ? long.class : javaType(node.physicalType());
      Method method = definition(definition, definition.method() + suffix, parameters, returnType);
      for (Runnable argument : arguments) {
        argument.run();
      }
      if (fallible) {
        cob.aload(frame).getfield(CD_FRAME, "errors", CD_SINK);
      }
      callStatic(method);
      cob.storeLocal(TypeKind.from(desc(returnType)).asLoadable(), result);
    }

    /**
     * The failure branch of a fallible definition: record the first error of the node's failure
     * slot and the lowest failing node, then {@code exit}.
     */
    void failure(
        StageIR.Node node,
        String suffix,
        List<Runnable> arguments,
        List<Class<?>> types,
        FailureExit exit) {
      KernelMethod definition = node.kernel().definition();
      Method failure =
          definition(
              definition,
              definition.method() + suffix + "Failure",
              types,
              FunctionValueException.class);
      if (wordMode && deferrable(node)) {
        // Checked once per word after the dense loop (RunWriter.denseLoop).
        return;
      }
      int slot = failSlot[node.id()];
      Label ok = cob.newLabel();
      Label recorded = cob.newLabel();
      cob.aload(frame).getfield(CD_FRAME, "errors", CD_SINK);
      cob.invokevirtual(CD_SINK, "takeFailure", MethodTypeDesc.of(ConstantDescs.CD_boolean));
      cob.ifeq(ok);
      // The failure method runs only for the slot's first failure; the frame records it.
      cob.aload(frame).getfield(CD_FRAME, "errorRow", CD_INTS).loadConstant(slot).iaload();
      if (exit == FailureExit.NEXT_ROW && !rowsAscending()) {
        // Rows arrive in any order: a later failure at a lower row replaces the recorded one.
        Label record = cob.newLabel();
        int recordedRow = cob.allocateLocal(TypeKind.INT);
        cob.istore(recordedRow);
        cob.iload(recordedRow).iflt(record);
        cob.iload(recordedRow).iload(row).if_icmple(recorded);
        cob.labelBinding(record);
      } else {
        cob.ifge(recorded);
      }
      cob.aload(frame).loadConstant(slot);
      if (exit == FailureExit.NEXT_ROW) {
        cob.iload(row);
      } else {
        cob.iconst_0();
      }
      for (Runnable argument : arguments) {
        argument.run();
      }
      callStatic(failure);
      cob.invokestatic(CD_FRAME, "recordFailure", RECORD_FAILURE);
      cob.labelBinding(recorded);
      switch (exit) {
        case NEXT_ROW -> cob.goto_(next);
        case RETURN -> cob.iconst_0().ireturn();
        case FALL_THROUGH -> {}
      }
      cob.labelBinding(ok);
    }

    void callStatic(Method method) {
      Class<?>[] parameters = method.getParameterTypes();
      ClassDesc[] parameterDescs = new ClassDesc[parameters.length];
      for (int i = 0; i < parameters.length; i++) {
        parameterDescs[i] = desc(parameters[i]);
      }
      cob.invokestatic(
          desc(method.getDeclaringClass()),
          method.getName(),
          MethodTypeDesc.of(desc(method.getReturnType()), parameterDescs));
    }

    // ---------------------------------------------------------------------------------------
    // Operands.

    /**
     * The definition arguments of input {@code node}; a string column reads its start and length
     * from the {@code range} local {@link #renderNode} declared.
     */
    void valueArguments(StageIR.Node node, List<Operand> arguments, int range) {
      switch (node.physicalType()) {
        case BOOL, INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, DOUBLE, FLOAT ->
            arguments.add(new Operand(() -> value(node), javaType(node.physicalType())));
        case STRING -> stringArguments(node, arguments, range);
        case INTERNAL_ID -> {
          if (node.op() != StageIR.Op.COLUMN) {
            throw new EmitFailure("internal ID operand is not a column: " + StageIR.name(node));
          }
          for (String field : new String[] {"tableIds", "idOffsets"}) {
            arguments.add(
                new Operand(
                    () -> {
                      cob.aload(column(field, node.column()));
                      at(node);
                      cob.invokestatic(CD_OPS, "longAt", SEGMENT_LONG_TO_LONG);
                    },
                    long.class));
          }
        }
        case INT128, UINT128, INTERVAL -> {
          arguments.add(new Operand(() -> word(node, false), long.class));
          arguments.add(new Operand(() -> word(node, true), long.class));
        }
        case ANY -> {}
        case ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, JSON, LIST, ARRAY, STRUCT, POINTER ->
            throw new EmitFailure("no generated argument for " + node.physicalType());
      }
    }

    void stringArguments(StageIR.Node node, List<Operand> arguments, int range) {
      if (node.constant()) {
        int slot = node.slot();
        arguments.add(
            new Operand(
                () ->
                    cob.aload(frame)
                        .getfield(CD_FRAME, "utf8", CD_SEGMENTS)
                        .loadConstant(slot)
                        .aaload(),
                MemorySegment.class));
        arguments.add(new Operand(cob::lconst_0, long.class));
        arguments.add(
            new Operand(
                () ->
                    cob.aload(constants)
                        .loadConstant(slot)
                        .invokevirtual(CD_CONSTANTS, "utf8Length", SLOT_TO_INT),
                int.class));
        return;
      }
      if (range < 0 || node.op() != StageIR.Op.COLUMN) {
        throw new EmitFailure("string operand without a column range: " + StageIR.name(node));
      }
      int column = node.column();
      arguments.add(new Operand(() -> cob.aload(column("data", column)), MemorySegment.class));
      arguments.add(
          new Operand(
              () ->
                  cob.lload(range)
                      .invokestatic(
                          CD_OPS,
                          "utf8Start",
                          MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long)),
              long.class));
      arguments.add(
          new Operand(
              () ->
                  cob.lload(range)
                      .invokestatic(
                          CD_OPS,
                          "utf8Length",
                          MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_long)),
              int.class));
    }

    /** Pushes the low or high word of a two-word node. */
    void word(StageIR.Node node, boolean high) {
      if (node.constant()) {
        cob.aload(constants).loadConstant(node.slot());
        cob.invokevirtual(CD_CONSTANTS, high ? "highAt" : "longAt", SLOT_TO_LONG);
        return;
      }
      String reader = high ? "int128HighAt" : "int128LowAt";
      if (node.op() == StageIR.Op.COLUMN) {
        cob.aload(column("data", node.column()));
        at(node);
        cob.invokestatic(CD_OPS, reader, SEGMENT_LONG_TO_LONG);
        return;
      }
      Locals locals = local(node);
      if (locals != null) {
        cob.lload(high ? locals.high() : locals.value());
        return;
      }
      if (partition.storage(node.id()) == Partition.Storage.BATCH) {
        cob.aload(frame).getfield(CD_FRAME, high ? "batchHigh" : "batchValue", CD_LONGS);
        cob.loadConstant(partition.storageIndex(node.id())).laload();
        return;
      }
      frameArray(stored(node, false), partition.storageIndex(node.id()));
      rowOf(node);
      cob.i2l().invokestatic(CD_OPS, reader, SEGMENT_LONG_TO_LONG);
    }

    /** Pushes the buffer row of a column read: {@code (long) base + row}. */
    void at(StageIR.Node node) {
      cob.iload(column("base", node.column())).i2l();
      rowOf(node);
      cob.i2l().ladd();
    }

    /** The read row: the loop's row, or the flat row of a flat input. */
    void rowOf(StageIR.Node node) {
      if (node.domain() == StageIR.FLAT) {
        if (node.op() != StageIR.Op.COLUMN) {
          throw new EmitFailure("flat node is not a column: " + StageIR.name(node));
        }
        cob.iload(column("flatRow", node.column()));
        return;
      }
      if (row < 0) {
        throw new EmitFailure("row read outside a rows loop: " + StageIR.name(node));
      }
      cob.iload(row);
    }

    /** The locals of a node computed in this run, or {@code null} for one of another run. */
    Locals local(StageIR.Node node) {
      if (node.kernel() != null && node.kernel().definition().isNone()) {
        throw new EmitFailure("unsupported node emitted: " + StageIR.name(node));
      }
      if (!computedHere(node)) {
        return null;
      }
      Locals locals = nodeLocals.get(node.id());
      if (locals == null) {
        throw new EmitFailure("n" + node.id() + " is read before it is computed");
      }
      return locals;
    }

    /** Pushes the one-word value of {@code node}. */
    void value(StageIR.Node node) {
      PhysicalTypeId type = node.physicalType();
      if (node.constant()) {
        cob.aload(constants).loadConstant(node.slot());
        cob.invokevirtual(
            CD_CONSTANTS,
            constantGetter(type),
            MethodTypeDesc.of(desc(javaType(type)), ConstantDescs.CD_int));
        return;
      }
      if (node.op() == StageIR.Op.COLUMN) {
        cob.aload(column("data", node.column()));
        at(node);
        cob.invokestatic(CD_OPS, getter(type), getterType(type));
        return;
      }
      Locals locals = local(node);
      if (locals != null) {
        cob.loadLocal(kind(type).asLoadable(), locals.value());
        return;
      }
      if (partition.storage(node.id()) == Partition.Storage.BATCH) {
        batchValue(node);
        return;
      }
      frameArray(stored(node, false), partition.storageIndex(node.id()));
      rowOf(node);
      cob.i2l().invokestatic(CD_OPS, getter(type), getterType(type));
    }

    /** Pushes a flat node's value from its batch slot, converted from its {@code long} form. */
    void batchValue(StageIR.Node node) {
      PhysicalTypeId type = node.physicalType();
      cob.aload(frame).getfield(CD_FRAME, "batchValue", CD_LONGS);
      cob.loadConstant(partition.storageIndex(node.id())).laload();
      switch (type) {
        case BOOL -> {
          Label zero = cob.newLabel();
          Label done = cob.newLabel();
          cob.lconst_0().lcmp().ifeq(zero);
          cob.iconst_1().goto_(done);
          cob.labelBinding(zero);
          cob.iconst_0();
          cob.labelBinding(done);
        }
        case INT64, UINT64 -> {}
        case INT32, UINT32 -> cob.l2i();
        case INT16, UINT16 -> cob.l2i().i2s();
        case INT8, UINT8 -> cob.l2i().i2b();
        // Floating batch values are held as raw bits.
        case DOUBLE ->
            cob.invokestatic(
                CD_DOUBLE,
                "longBitsToDouble",
                MethodTypeDesc.of(ConstantDescs.CD_double, ConstantDescs.CD_long));
        case FLOAT ->
            cob.l2i()
                .invokestatic(
                    CD_FLOAT,
                    "intBitsToFloat",
                    MethodTypeDesc.of(ConstantDescs.CD_float, ConstantDescs.CD_int));
        case ANY,
            INT128,
            INTERVAL,
            INTERNAL_ID,
            STRING,
            ALP_EXCEPTION_FLOAT,
            ALP_EXCEPTION_DOUBLE,
            UINT128,
            JSON,
            LIST,
            ARRAY,
            STRUCT,
            POINTER ->
            throw new EmitFailure("no batch value for " + type);
      }
    }

    /** Pushes the validity of {@code node}. */
    void validity(StageIR.Node node) {
      if (wordMode) {
        // A word-form run applies its leaves' validity once per word (wordValidity).
        cob.iconst_1();
        return;
      }
      if (node.constant()) {
        cob.aload(constants).loadConstant(node.slot());
        cob.invokevirtual(CD_CONSTANTS, "isValid", SLOT_TO_BOOLEAN);
        return;
      }
      if (node.op() == StageIR.Op.COLUMN) {
        Label always = cob.newLabel();
        Label done = cob.newLabel();
        cob.iload(column("mayHaveNulls", node.column())).ifeq(always);
        cob.aload(column("validity", node.column()));
        at(node);
        cob.invokestatic(CD_OPS, "bit", SEGMENT_LONG_TO_BOOLEAN);
        cob.goto_(done);
        cob.labelBinding(always);
        cob.iconst_1();
        cob.labelBinding(done);
        return;
      }
      Locals locals = local(node);
      if (locals != null) {
        cob.iload(locals.valid());
        return;
      }
      if (partition.storage(node.id()) == Partition.Storage.BATCH) {
        cob.aload(frame).getfield(CD_FRAME, "batchValid", CD_BOOLEANS);
        cob.loadConstant(partition.storageIndex(node.id())).baload();
        return;
      }
      frameArray(stored(node, true), partition.storageIndex(node.id()));
      rowOf(node);
      cob.i2l().invokestatic(CD_OPS, "bit", SEGMENT_LONG_TO_BOOLEAN);
    }

    /** The frame field holding a materialized node's values or validity. */
    String stored(StageIR.Node node, boolean validity) {
      return switch (partition.storage(node.id())) {
        case SCRATCH -> validity ? "scratchValidity" : "scratchValues";
        case OUTPUT -> validity ? "outValidity" : "outValues";
        case LEAF, REGISTER, BATCH -> throw new EmitFailure("n" + node.id() + " is not stored");
      };
    }

    void frameArray(String field, int index) {
      cob.aload(frame).getfield(CD_FRAME, field, CD_SEGMENTS).loadConstant(index).aaload();
    }

    void zero(TypeKind kind) {
      TypeKind loadable = kind.asLoadable();
      if (loadable == TypeKind.LONG) {
        cob.lconst_0();
      } else if (loadable == TypeKind.DOUBLE) {
        cob.dconst_0();
      } else if (loadable == TypeKind.FLOAT) {
        cob.fconst_0();
      } else {
        cob.iconst_0();
      }
    }

    NodeWriter(CodeBuilder cob, int frame) {
      this.cob = cob;
      this.frame = frame;
    }

    /** Whether this writer computes {@code node} into its locals; the others are stored. */
    abstract boolean computedHere(StageIR.Node node);

    /** Whether rows are visited in ascending order, so a slot's first failure is its lowest row. */
    abstract boolean rowsAscending();

    /** What follows a computed node: a run stores a projected or scratch value. */
    abstract void afterNode(StageIR.Node node, Locals locals);
  }

  /** Writes one run's method. */
  private final class RunWriter extends NodeWriter {
    private final Partition.Run run;
    private final List<Integer> refinedSteps = new ArrayList<>();
    private final Map<Integer, Integer> stepLocal = new HashMap<>();
    private final Set<Integer> outputs = new LinkedHashSet<>();
    private final Set<Integer> scratch = new LinkedHashSet<>();
    private final Map<Integer, Integer> nullLocal = new HashMap<>();

    /** Per stored node: the word locals of its validity and, for a Boolean, its value, or -1. */
    private final Map<Integer, int[]> wordLocal = new LinkedHashMap<>();

    /** The prelude's node locals, live for the whole method. */
    private final Map<Integer, Locals> preludeLocals = new HashMap<>();

    /** The loop's lane, selection word and word-filter result locals, -1 outside a rows loop. */
    private int lane = -1;

    private int sel = -1;
    private int keep = -1;

    /**
     * The set-bit loop of the current word, entered from the dense loop when a word-form body
     * recorded a failure.
     */
    private Label perRow;

    RunWriter(Partition.Run run, CodeBuilder cob) {
      super(cob, FRAME);
      this.run = run;
    }

    @Override
    boolean computedHere(StageIR.Node node) {
      return partition.runOf(node.id()) == run.index();
    }

    @Override
    boolean rowsAscending() {
      return true;
    }

    @Override
    void afterNode(StageIR.Node node, Locals locals) {
      store(node, locals);
    }

    void write() {
      constants = cob.allocateLocal(TypeKind.REFERENCE);
      cob.aload(0).getfield(self, "c$", CD_CONSTANTS).astore(constants);
      hoistDivisorReciprocals();
      hoistColumns();
      boolean batchRun = run.kind() == Partition.Kind.BATCH;
      for (int node : run.prelude()) {
        batchNode(node, batchRun ? FailureExit.RETURN : FailureExit.FALL_THROUGH);
      }
      preludeLocals.putAll(nodeLocals);
      if (batchRun) {
        for (StageIR.Event event : run.events()) {
          event(event);
        }
      } else {
        rowsLoop();
      }
      cob.iconst_1().ireturn();
    }

    /**
     * Every frame field an input column the run reads may need, in a local at entry, so loops read
     * locals rather than frame arrays: the data, validity, base and null flag of every column, the
     * offsets of a string, the two ID buffers of an internal ID, and the flat row of a flat column.
     * Every frame array has one entry per input column, so a field the run does not read is still
     * in range.
     */
    private void hoistColumns() {
      Set<Integer> read = new LinkedHashSet<>();
      for (int node : run.prelude()) {
        readColumns(ir.nodes().get(node), read);
      }
      for (StageIR.Event event : run.events()) {
        if (event.action() instanceof StageIR.WriteColumn) {
          continue;
        }
        int nodeId = event.action() == null ? event.node() : event.action().node();
        readColumns(ir.nodes().get(nodeId), read);
      }
      for (int column : read) {
        hoistColumn(column);
      }
    }

    /**
     * The rows loop over one domain's mask words: at run entry the batch's exact selection form
     * chooses the counted loop of each word for an {@code ALL} selection, or the set-bit loop of
     * each word for a sparse one; both run the same row body. Only the first rows run of a domain
     * sees the input selection: a later run must honour the rows an earlier run's refinement
     * dropped, so it reads the refined mask with the set-bit loop. The first run derives an {@code
     * ALL} selection's words from its range, so a frame need not fill the mask of an {@code ALL}
     * domain, and writes every word back for the later runs and the caller.
     */
    private void rowsLoop() {
      int domain = ir.domainIndex(run.domain());
      boolean first = firstRunOfDomain();
      boolean dense = denseLoops && first;
      int mask = cob.allocateLocal(TypeKind.REFERENCE);
      int end = cob.allocateLocal(TypeKind.INT);
      int words = cob.allocateLocal(TypeKind.INT);
      cob.aload(frame).getfield(CD_FRAME, "mask", CD_LONGS.arrayType());
      cob.loadConstant(domain).aaload().astore(mask);
      cob.aload(frame).getfield(CD_FRAME, "end", CD_INTS).loadConstant(domain).iaload().istore(end);
      cob.iload(end).loadConstant(63).iadd().loadConstant(6).iushr().istore(words);
      int denseFlag = -1;
      int start = -1;
      if (first) {
        denseFlag = cob.allocateLocal(TypeKind.INT);
        start = cob.allocateLocal(TypeKind.INT);
        cob.aload(frame).getfield(CD_FRAME, "allSelected", CD_BOOLEANS);
        cob.loadConstant(domain).baload().istore(denseFlag);
        cob.aload(frame).getfield(CD_FRAME, "start", CD_INTS);
        cob.loadConstant(domain).iaload().istore(start);
      }
      for (StageIR.Event event : run.events()) {
        if (event.action() instanceof StageIR.RefineSelection refine
            && !refinedSteps.contains(refine.step())) {
          refinedSteps.add(refine.step());
          int local = cob.allocateLocal(TypeKind.LONG);
          cob.lconst_0().lstore(local);
          stepLocal.put(refine.step(), local);
        }
      }
      for (StageIR.Node node : ir.nodes()) {
        if (partition.runOf(node.id()) == run.index() && node.domain() != StageIR.FLAT) {
          if (partition.storage(node.id()) == Partition.Storage.OUTPUT) {
            outputs.add(node.id());
          } else if (partition.storage(node.id()) == Partition.Storage.SCRATCH) {
            scratch.add(node.id());
          }
        }
      }
      for (int nodeId : outputs) {
        clearOutputValidity(partition.storageIndex(nodeId), words);
      }
      for (int nodeId : outputs) {
        wordLocals(nodeId);
      }
      for (int nodeId : scratch) {
        wordLocals(nodeId);
      }
      WordFilter word = dense ? wordFilter() : null;
      int w = cob.allocateLocal(TypeKind.INT);
      sel = cob.allocateLocal(TypeKind.LONG);
      row = cob.allocateLocal(TypeKind.INT);
      lane = cob.allocateLocal(TypeKind.INT);
      Label wordHead = cob.newLabel();
      Label wordNext = cob.newLabel();
      Label wordExit = cob.newLabel();
      cob.iconst_0().istore(w);
      cob.labelBinding(wordHead);
      cob.iload(w).iload(words).if_icmpge(wordExit);
      if (first) {
        Label fromMask = cob.newLabel();
        Label loaded = cob.newLabel();
        Label some = cob.newLabel();
        cob.iload(denseFlag).ifeq(fromMask);
        cob.iload(start).iload(end).iload(w);
        cob.invokestatic(
            CD_OPS,
            "rangeWord",
            MethodTypeDesc.of(
                ConstantDescs.CD_long,
                ConstantDescs.CD_int,
                ConstantDescs.CD_int,
                ConstantDescs.CD_int));
        cob.goto_(loaded);
        cob.labelBinding(fromMask);
        cob.aload(mask).iload(w).laload();
        cob.labelBinding(loaded);
        cob.lstore(sel);
        cob.lload(sel).lconst_0().lcmp().ifne(some);
        cob.aload(mask).iload(w).lconst_0().lastore();
        cob.goto_(wordNext);
        cob.labelBinding(some);
      } else {
        cob.aload(mask).iload(w).laload().lstore(sel);
        cob.lload(sel).lconst_0().lcmp().ifeq(wordNext);
      }
      for (int[] locals : wordLocal.values()) {
        for (int local : locals) {
          if (local >= 0) {
            cob.lconst_0().lstore(local);
          }
        }
      }
      Label afterLoops = cob.newLabel();
      perRow = cob.newLabel();
      if (dense) {
        Label sparse = cob.newLabel();
        cob.iload(denseFlag).ifeq(sparse);
        denseLoop(word, w, start, end);
        // Two guarded blocks rather than an else branch: the sparse block re-tests the flag.
        cob.labelBinding(sparse);
        cob.iload(denseFlag).ifne(afterLoops);
      }
      cob.labelBinding(perRow);
      setBitLoop(w);
      cob.labelBinding(afterLoops);
      for (int nodeId : outputs) {
        wordStores(nodeId, "outValues", "outValidity", w);
      }
      for (int nodeId : scratch) {
        wordStores(nodeId, "scratchValues", "scratchValidity", w);
      }
      cob.aload(mask).iload(w).lload(sel).lastore();
      cob.labelBinding(wordNext);
      cob.iinc(w, 1).goto_(wordHead);
      cob.labelBinding(wordExit);
      rowsEpilogue();
    }

    /**
     * Zeroes an output's validity words before the loop, so words the loop skips read as null, and
     * declares the output's null flag.
     */
    private void clearOutputValidity(int output, int words) {
      int flag = cob.allocateLocal(TypeKind.INT);
      cob.iconst_0().istore(flag);
      nullLocal.put(output, flag);
      int i = cob.allocateLocal(TypeKind.INT);
      Label head = cob.newLabel();
      Label exit = cob.newLabel();
      cob.iconst_0().istore(i);
      cob.labelBinding(head);
      cob.iload(i).iload(words).if_icmpge(exit);
      frameArray("outValidity", output);
      cob.iload(i).lconst_0().invokestatic(CD_OPS, "storeWord", STORE_WORD);
      cob.iinc(i, 1).goto_(head);
      cob.labelBinding(exit);
    }

    /** The counted loop over one word's positions of an {@code ALL} selection. */
    private void denseLoop(WordFilter word, int w, int start, int end) {
      int valid = -1;
      if (word != null) {
        valid = cob.allocateLocal(TypeKind.LONG);
        wordValidity(word, valid, w);
        keep = cob.allocateLocal(TypeKind.LONG);
        cob.lconst_0().lstore(keep);
      }
      int hi = cob.allocateLocal(TypeKind.INT);
      cob.iload(end).iload(w).loadConstant(6).ishl().loadConstant(64).iadd();
      cob.invokestatic(CD_MATH, "min", INT_INT_TO_INT).istore(hi);
      cob.iload(start).iload(w).loadConstant(6).ishl();
      cob.invokestatic(CD_MATH, "max", INT_INT_TO_INT).istore(row);
      Label head = cob.newLabel();
      Label increment = cob.newLabel();
      Label exit = cob.newLabel();
      if (word != null && word.flavor() != null) {
        flavorWord(word.flavor(), w, hi, exit);
      }
      cob.labelBinding(head);
      cob.iload(row).iload(hi).if_icmpge(exit);
      cob.iload(row).loadConstant(63).iand().istore(lane);
      next = increment;
      wordMode = word != null;
      body();
      wordMode = false;
      cob.labelBinding(increment);
      cob.iinc(row, 1).goto_(head);
      cob.labelBinding(exit);
      if (word != null && word.deferred()) {
        // A failure of any lane, garbage or not, re-runs the word in the per-row form over its
        // selected rows: that form skips null rows and records the first real failure at its row,
        // and the word form has written nothing (a word filter has no output or scratch value).
        cob.aload(frame).getfield(CD_FRAME, "errors", CD_SINK);
        cob.invokevirtual(CD_SINK, "takeFailure", MethodTypeDesc.of(ConstantDescs.CD_boolean));
        cob.ifne(perRow);
      }
      if (word != null) {
        cob.lload(sel).lload(keep).land().lload(valid).land().lstore(sel);
        int step = stepLocal.get(word.step());
        cob.lload(step).lload(sel);
        cob.invokestatic(
            CD_LONG, "bitCount", MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_long));
        cob.i2l().ladd().lstore(step);
      }
    }

    /**
     * The flavor's whole-word path: when the word's 64 rows all lie inside the batch, {@code keep}
     * is the comparison word from {@code VectorFlavors} and the counted loop is skipped; a partial
     * word falls through to the counted loop. The frame counts the rows the flavor evaluated.
     */
    private void flavorWord(Flavor flavor, int w, int hi, Label exit) {
      Label scalar = cob.newLabel();
      cob.iload(row).iload(w).loadConstant(6).ishl().if_icmpne(scalar);
      cob.iload(hi).iload(row).isub().loadConstant(64).if_icmpne(scalar);
      StageIR.Node column = flavor.column();
      cob.aload(column("data", column.column()));
      cob.iload(column("base", column.column())).i2l().iload(row).i2l().ladd();
      value(flavor.constant());
      boolean wide = column.physicalType() == PhysicalTypeId.INT64;
      cob.invokestatic(
          CD_FLAVORS,
          VectorFlavorShapes.methodName(flavor.op(), wide),
          MethodTypeDesc.of(
              ConstantDescs.CD_long,
              CD_SEGMENT,
              ConstantDescs.CD_long,
              wide ? ConstantDescs.CD_long : ConstantDescs.CD_int));
      cob.lstore(keep);
      cob.aload(frame).dup().getfield(CD_FRAME, "flavorRows", ConstantDescs.CD_long);
      cob.loadConstant(64L).ladd().putfield(CD_FRAME, "flavorRows", ConstantDescs.CD_long);
      cob.goto_(exit);
      cob.labelBinding(scalar);
    }

    /** The loop over one word's set selection bits. */
    private void setBitLoop(int w) {
      int bits = cob.allocateLocal(TypeKind.LONG);
      Label head = cob.newLabel();
      Label exit = cob.newLabel();
      cob.lload(sel).lstore(bits);
      cob.labelBinding(head);
      cob.lload(bits).lconst_0().lcmp().ifeq(exit);
      cob.lload(bits);
      cob.invokestatic(
          CD_LONG,
          "numberOfTrailingZeros",
          MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_long));
      cob.istore(lane);
      cob.lload(bits).lload(bits).lconst_1().lsub().land().lstore(bits);
      cob.iload(w).loadConstant(6).ishl().iload(lane).iadd().istore(row);
      next = head;
      body();
      cob.goto_(head);
      cob.labelBinding(exit);
    }

    /**
     * After the loop: the output null flags, the step counts, a recorded failure, and an emptied
     * refinement.
     */
    private void rowsEpilogue() {
      for (int nodeId : outputs) {
        int output = partition.storageIndex(nodeId);
        Label skip = cob.newLabel();
        cob.iload(nullLocal.get(output)).ifeq(skip);
        cob.aload(frame).getfield(CD_FRAME, "outNulls", CD_BOOLEANS);
        cob.loadConstant(output).iconst_1().bastore();
        cob.labelBinding(skip);
      }
      for (int step : refinedSteps) {
        cob.aload(frame).getfield(CD_FRAME, "stepSelected", CD_LONGS);
        cob.loadConstant(step).lload(stepLocal.get(step)).lastore();
      }
      Label ok = cob.newLabel();
      cob.aload(frame).getfield(CD_FRAME, "failedNode", ConstantDescs.CD_int).iflt(ok);
      cob.iconst_0().ireturn();
      cob.labelBinding(ok);
      for (int step : refinedSteps) {
        Label kept = cob.newLabel();
        cob.lload(stepLocal.get(step)).lconst_0().lcmp().ifne(kept);
        cob.aload(frame).loadConstant(step).putfield(CD_FRAME, "droppedStep", ConstantDescs.CD_int);
        cob.iconst_0().ireturn();
        cob.labelBinding(kept);
      }
    }

    private boolean firstRunOfDomain() {
      for (Partition.Run other : partition.runs()) {
        if (other.index() >= run.index()) {
          return true;
        }
        if (other.kind() == Partition.Kind.ROWS && other.domain() == run.domain()) {
          return false;
        }
      }
      return true;
    }

    /** A rows run the dense loop evaluates a word at a time: its one refinement and its leaves. */
    private record WordFilter(
        int step, Set<Integer> columns, Set<Integer> constants, Flavor flavor, boolean deferred) {}

    /**
     * The compare-to-bitmask flavor of a word filter: the run is one signed 32- or 64-bit
     * comparison of a plain column with a constant, evaluated by {@code VectorFlavors} on every
     * whole word of the batch; {@code op} is the comparison with the column on the left.
     */
    private record Flavor(StageIR.Node column, StageIR.Node constant, int op) {}

    /**
     * The word form of this run, or {@code null}. It applies when the run is one filter over
     * error-free fixed-width nodes that all propagate nulls, with no projection, scratch value,
     * flat or CASE node: then a row's predicate is valid exactly where every column and constant it
     * reads is valid, so the dense loop computes every row's comparison without a validity branch
     * (a null row's data bytes are in bounds, and an error-free definition has no effect), collects
     * the result bits in a word, and ANDs that word once with the inputs' validity words and the
     * selection. The set-bit loop keeps the per-row form.
     */
    private WordFilter wordFilter() {
      if (!outputs.isEmpty() || !scratch.isEmpty()) {
        return null;
      }
      List<StageIR.Event> events = new ArrayList<>();
      for (StageIR.Event event : run.events()) {
        if (!(event.action() instanceof StageIR.WriteColumn)) {
          events.add(event);
        }
      }
      if (events.isEmpty()
          || !(events.getLast().action() instanceof StageIR.RefineSelection refine)) {
        return null;
      }
      Set<Integer> local = new LinkedHashSet<>();
      Set<Integer> wordColumns = new LinkedHashSet<>();
      Set<Integer> wordConstants = new LinkedHashSet<>();
      boolean deferred = false;
      for (StageIR.Event event : events.subList(0, events.size() - 1)) {
        if (event.action() instanceof StageIR.RefineSelection) {
          return null;
        }
        StageIR.Node node = ir.nodes().get(event.node());
        if (node.op() != StageIR.Op.CALL
            || node.domain() == StageIR.FLAT
            || guardOwner[node.id()] >= 0
            || node.fallible() && !deferrable(node)
            || node.kernel().nullRule() != NullRule.PROPAGATE
            || !wordValue(node.physicalType())) {
          return null;
        }
        for (int inputId : node.inputs()) {
          StageIR.Node input = ir.nodes().get(inputId);
          if (input.constant()) {
            if (!wordValue(input.physicalType())) {
              return null;
            }
            wordConstants.add(input.slot());
          } else if (input.op() == StageIR.Op.COLUMN
              && input.domain() != StageIR.FLAT
              && wordValue(input.physicalType())) {
            wordColumns.add(input.column());
          } else if (!local.contains(inputId)) {
            return null;
          }
        }
        deferred |= node.fallible();
        local.add(node.id());
      }
      StageIR.Node refined = ir.nodes().get(refine.node());
      if (!local.contains(refined.id()) || refined.physicalType() != PhysicalTypeId.BOOL) {
        return null;
      }
      return new WordFilter(
          refine.step(),
          wordColumns,
          wordConstants,
          vectorFlavors && !deferred ? flavor(refined) : null,
          deferred);
    }

    /** The flavor of a word filter whose one node is {@code refined}, or {@code null}. */
    private Flavor flavor(StageIR.Node refined) {
      int count = 0;
      for (StageIR.Event event : run.events()) {
        if (!(event.action() instanceof StageIR.WriteColumn)) {
          count++;
        }
      }
      // The refined comparison and its refinement, nothing else.
      if (count != 2 || refined.op() != StageIR.Op.CALL || refined.inputs().size() != 2) {
        return null;
      }
      int op = VectorFlavorShapes.comparisonCode(refined.kernel());
      if (op < 0) {
        return null;
      }
      StageIR.Node left = ir.nodes().get(refined.inputs().get(0));
      StageIR.Node right = ir.nodes().get(refined.inputs().get(1));
      if (left.constant() && plainColumn(right)) {
        StageIR.Node swap = left;
        left = right;
        right = swap;
        op = VectorFlavorShapes.flipped(op);
      }
      if (!plainColumn(left) || !right.constant()) {
        return null;
      }
      PhysicalTypeId type = left.physicalType();
      if ((type != PhysicalTypeId.INT64 && type != PhysicalTypeId.INT32)
          || right.physicalType() != type) {
        return null;
      }
      return new Flavor(left, right, op);
    }

    private boolean plainColumn(StageIR.Node node) {
      return node.op() == StageIR.Op.COLUMN
          && node.domain() != StageIR.FLAT
          && ir.columns().get(node.column()).encoding() == StageIR.Encoding.PLAIN;
    }

    /** Whether a value of {@code type} is one fixed-width local of a word-form run. */
    private static boolean wordValue(PhysicalTypeId type) {
      return type == PhysicalTypeId.BOOL
          || GeneratedRegionStage.isFixedWidthValue(type) && !wide(type);
    }

    /** The word's validity: every read column's validity word and every constant's validity. */
    private void wordValidity(WordFilter word, int valid, int w) {
      cob.loadConstant(-1L).lstore(valid);
      for (int column : word.columns()) {
        Label skip = cob.newLabel();
        cob.iload(column("mayHaveNulls", column)).ifeq(skip);
        cob.lload(valid).aload(column("validity", column));
        cob.iload(column("base", column)).i2l().iload(w).i2l().loadConstant(6).lshl().ladd();
        cob.invokestatic(CD_OPS, "word", SEGMENT_LONG_TO_LONG);
        cob.land().lstore(valid);
        cob.labelBinding(skip);
      }
      for (int slot : word.constants()) {
        Label ok = cob.newLabel();
        cob.aload(constants).loadConstant(slot);
        cob.invokevirtual(CD_CONSTANTS, "isValid", SLOT_TO_BOOLEAN);
        cob.ifne(ok);
        cob.lconst_0().lstore(valid);
        cob.labelBinding(ok);
      }
    }

    /** The word locals of a stored node: its validity bits and, for a Boolean, its value bits. */
    private void wordLocals(int nodeId) {
      int validity = cob.allocateLocal(TypeKind.LONG);
      int value =
          ir.nodes().get(nodeId).physicalType() == PhysicalTypeId.BOOL
              ? cob.allocateLocal(TypeKind.LONG)
              : -1;
      wordLocal.put(nodeId, new int[] {validity, value});
    }

    /** Stores a word's collected bits once. */
    private void wordStores(int nodeId, String values, String validity, int w) {
      int index = partition.storageIndex(nodeId);
      int[] locals = wordLocal.get(nodeId);
      frameArray(validity, index);
      cob.iload(w).lload(locals[0]).invokestatic(CD_OPS, "storeWord", STORE_WORD);
      if (locals[1] >= 0) {
        frameArray(values, index);
        cob.iload(w).lload(locals[1]).invokestatic(CD_OPS, "storeWord", STORE_WORD);
      }
    }

    /** One loop body: every event of the run, with the prelude's locals in scope. */
    private void body() {
      nodeLocals.clear();
      nodeLocals.putAll(preludeLocals);
      for (StageIR.Event event : run.events()) {
        event(event);
      }
    }

    private void event(StageIR.Event event) {
      if (event.action() instanceof StageIR.WriteColumn) {
        // Projections are written where their node is computed.
        return;
      }
      if (event.action() instanceof StageIR.RefineSelection refine) {
        refine(refine);
        return;
      }
      StageIR.Node node = ir.nodes().get(event.node());
      if (guardOwner[node.id()] >= 0) {
        return;
      }
      if (node.domain() == StageIR.FLAT) {
        batchNode(node.id(), FailureExit.RETURN);
      } else {
        rowNode(node.id());
      }
    }

    /**
     * A flat node, once per batch: computed, kept in its batch slot, written to row 0 of its
     * output, and with {@code RETURN} the run fails at a recorded failure.
     */
    private void batchNode(int nodeId, FailureExit exit) {
      StageIR.Node node = ir.nodes().get(nodeId);
      int slot = partition.storageIndex(node.id());
      Locals locals = declaration(node);
      if (node.op() == StageIR.Op.CASE) {
        // A flat CASE is classified only when no branch node can fail.
        selectCase(node, locals);
      } else {
        renderNode(node, locals, exit);
      }
      batchSlot(node, slot, locals);
      int output = outputOf[node.id()];
      if (output >= 0) {
        batchOutput(node, output, locals);
      }
      if (exit == FailureExit.RETURN) {
        Label ok = cob.newLabel();
        cob.aload(frame).getfield(CD_FRAME, "failedNode", ConstantDescs.CD_int).iflt(ok);
        cob.iconst_0().ireturn();
        cob.labelBinding(ok);
      }
    }

    /** {@code batchValue[slot]}, {@code batchHigh[slot]} and {@code batchValid[slot]}. */
    private void batchSlot(StageIR.Node node, int slot, Locals locals) {
      PhysicalTypeId type = node.physicalType();
      cob.aload(frame).getfield(CD_FRAME, "batchValue", CD_LONGS).loadConstant(slot);
      if (wide(type)) {
        cob.lload(locals.value()).lastore();
        cob.aload(frame).getfield(CD_FRAME, "batchHigh", CD_LONGS).loadConstant(slot);
        cob.lload(locals.high()).lastore();
      } else {
        TypeKind kind = kind(type);
        cob.loadLocal(kind.asLoadable(), locals.value());
        if (type == PhysicalTypeId.DOUBLE) {
          // Floating batch values are held as raw bits.
          cob.invokestatic(
              CD_DOUBLE,
              "doubleToRawLongBits",
              MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_double));
        } else if (type == PhysicalTypeId.FLOAT) {
          cob.invokestatic(
              CD_FLOAT,
              "floatToRawIntBits",
              MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_float));
          cob.i2l();
        } else if (kind.asLoadable() == TypeKind.INT) {
          cob.i2l();
        }
        cob.lastore();
      }
      cob.aload(frame).getfield(CD_FRAME, "batchValid", CD_BOOLEANS).loadConstant(slot);
      cob.iload(locals.valid()).bastore();
    }

    /** Writes a flat node's value and validity to row 0 of its output. */
    private void batchOutput(StageIR.Node node, int output, Locals locals) {
      PhysicalTypeId type = node.physicalType();
      frameArray("outValues", output);
      cob.lconst_0();
      if (wide(type)) {
        cob.lload(locals.value()).lload(locals.high());
        cob.invokestatic(CD_OPS, "setInt128", SET_INT128);
      } else if (type == PhysicalTypeId.BOOL) {
        cob.iload(locals.value()).invokestatic(CD_OPS, "setBit", SET_BIT);
      } else {
        cob.loadLocal(kind(type).asLoadable(), locals.value());
        cob.invokestatic(CD_OPS, setter(type), setterType(type));
      }
      frameArray("outValidity", output);
      cob.lconst_0().iload(locals.valid()).invokestatic(CD_OPS, "setBit", SET_BIT);
      Label valid = cob.newLabel();
      cob.iload(locals.valid()).ifne(valid);
      cob.aload(frame).getfield(CD_FRAME, "outNulls", CD_BOOLEANS);
      cob.loadConstant(output).iconst_1().bastore();
      cob.labelBinding(valid);
    }

    private void refine(StageIR.RefineSelection refine) {
      StageIR.Node node = ir.nodes().get(refine.node());
      if (run.kind() == Partition.Kind.BATCH) {
        Label drop = cob.newLabel();
        Label kept = cob.newLabel();
        validity(node);
        cob.ifeq(drop);
        value(node);
        cob.ifne(kept);
        cob.labelBinding(drop);
        cob.aload(frame).loadConstant(refine.step());
        cob.putfield(CD_FRAME, "droppedStep", ConstantDescs.CD_int);
        cob.iconst_0().ireturn();
        cob.labelBinding(kept);
        cob.aload(frame).getfield(CD_FRAME, "stepSelected", CD_LONGS);
        cob.loadConstant(refine.step()).lconst_1().lastore();
        return;
      }
      if (wordMode) {
        cob.lload(keep);
        value(node);
        cob.i2l().iload(lane).lshl().lor().lstore(keep);
        return;
      }
      Label drop = cob.newLabel();
      Label after = cob.newLabel();
      validity(node);
      cob.ifeq(drop);
      value(node);
      cob.ifeq(drop);
      int step = stepLocal.get(refine.step());
      cob.lload(step).lconst_1().ladd().lstore(step);
      cob.goto_(after);
      cob.labelBinding(drop);
      cob.lload(sel).lconst_1().iload(lane).lshl().loadConstant(-1L).lxor().land().lstore(sel);
      cob.goto_(next);
      cob.labelBinding(after);
    }

    /**
     * Writes a projected or scratch node's fixed-width value where it is computed, and collects its
     * validity, and a Boolean's value, into the run's word locals.
     */
    private void store(StageIR.Node node, Locals locals) {
      Partition.Storage storage = partition.storage(node.id());
      String values;
      if (storage == Partition.Storage.SCRATCH) {
        values = "scratchValues";
      } else if (storage == Partition.Storage.OUTPUT) {
        values = "outValues";
      } else {
        return;
      }
      int index = partition.storageIndex(node.id());
      int[] word = wordLocal.get(node.id());
      PhysicalTypeId type = node.physicalType();
      if (wide(type)) {
        frameArray(values, index);
        cob.iload(row).i2l().lload(locals.value()).lload(locals.high());
        cob.invokestatic(CD_OPS, "setInt128", SET_INT128);
      } else if (type == PhysicalTypeId.BOOL) {
        cob.lload(word[1]).iload(locals.value()).i2l().iload(lane).lshl().lor().lstore(word[1]);
      } else {
        frameArray(values, index);
        cob.iload(row).i2l();
        cob.loadLocal(kind(type).asLoadable(), locals.value());
        cob.invokestatic(CD_OPS, setter(type), setterType(type));
      }
      cob.lload(word[0]).iload(locals.valid()).i2l().iload(lane).lshl().lor().lstore(word[0]);
      if (storage == Partition.Storage.OUTPUT) {
        int flag = nullLocal.get(index);
        cob.iload(flag).iload(locals.valid()).iconst_1().ixor().ior().istore(flag);
      }
    }
  }

  /**
   * Writes the fused arguments of one aggregate update method: at method entry, the region's frame
   * from {@code OperatorFrame.expression}, the constants and every column the method's arguments
   * read, in locals; then per evaluation an argument's nodes over the row local, in node order. The
   * nodes it reads but does not compute are flat values, written outputs and leaves, which the
   * region's frame holds for the batch.
   */
  private final class ArgumentWriter extends NodeWriter
      implements AggregateUpdateEmitter.ArgumentSite {

    /** The nodes of the argument being evaluated. */
    private Set<Integer> computing = Set.of();

    ArgumentWriter(CodeBuilder cob, int from, int to) {
      super(cob, cob.allocateLocal(TypeKind.REFERENCE));
      cob.aload(1).getfield(CD_OPERATOR_FRAME, "expression", CD_FRAME).astore(frame);
      constants = cob.allocateLocal(TypeKind.REFERENCE);
      cob.aload(0).getfield(self, "c$", CD_CONSTANTS).astore(constants);
      hoistDivisorReciprocals();
      Set<Integer> read = new LinkedHashSet<>();
      for (int a = from; a < to; a++) {
        for (int id : fused.closures().get(a)) {
          readColumns(ir.nodes().get(id), read);
        }
      }
      for (int column : read) {
        hoistColumn(column);
      }
      row = cob.allocateLocal(TypeKind.INT);
    }

    @Override
    public int row() {
      return row;
    }

    @Override
    public int[] evaluate(int aggregate, Label skip) {
      List<Integer> members = fused.closures().get(aggregate);
      computing = Set.copyOf(members);
      next = skip;
      nodeLocals.clear();
      for (int id : members) {
        int owner = guardOwner[id];
        if (owner >= 0) {
          // A guarded CASE emits the nodes of its branches inside them.
          if (!computing.contains(owner)) {
            throw new EmitFailure("n" + id + " belongs to a CASE outside its fused argument");
          }
          continue;
        }
        rowNode(id);
      }
      Locals root = nodeLocals.get(fused.roots().get(aggregate));
      cob.iload(root.valid()).ifeq(skip);
      return new int[] {root.value(), root.high()};
    }

    @Override
    boolean computedHere(StageIR.Node node) {
      return computing.contains(node.id());
    }

    @Override
    boolean rowsAscending() {
      return false;
    }

    @Override
    void afterNode(StageIR.Node node, Locals locals) {}
  }

  // -----------------------------------------------------------------------------------------
  // Definitions.

  /**
   * The public static method {@code name} of definition {@code definition}'s owner class with
   * exactly {@code parameters} and {@code returnType}.
   *
   * @throws EmitFailure when the owner or such a method does not exist
   */
  static Method definition(
      KernelMethod definition, String name, List<Class<?>> parameters, Class<?> returnType) {
    Class<?> owner;
    try {
      owner =
          Class.forName(
              KERNEL_PACKAGE + definition.owner(),
              false,
              StageBytecodeEmitter.class.getClassLoader());
    } catch (ClassNotFoundException missing) {
      throw new EmitFailure("no definition class " + definition.owner());
    }
    Method method;
    try {
      method = owner.getMethod(name, parameters.toArray(Class<?>[]::new));
    } catch (NoSuchMethodException missing) {
      throw new EmitFailure(
          "no definition " + definition.owner() + "." + name + signature(parameters, returnType));
    }
    if (!Modifier.isStatic(method.getModifiers())
        || method.getDeclaringClass() != owner
        || method.getReturnType() != returnType) {
      throw new EmitFailure(
          "definition "
              + definition.owner()
              + "."
              + name
              + " is not a public static method"
              + signature(parameters, returnType));
    }
    return method;
  }

  private static String signature(List<Class<?>> parameters, Class<?> returnType) {
    StringBuilder out = new StringBuilder("(");
    for (int i = 0; i < parameters.size(); i++) {
      out.append(i == 0 ? "" : ", ").append(parameters.get(i).getSimpleName());
    }
    return out.append(") returning ").append(returnType.getSimpleName()).toString();
  }

  // -----------------------------------------------------------------------------------------
  // Types.

  private static final MethodTypeDesc SET_INT128 =
      MethodTypeDesc.of(
          ConstantDescs.CD_void,
          CD_SEGMENT,
          ConstantDescs.CD_long,
          ConstantDescs.CD_long,
          ConstantDescs.CD_long);
  private static final MethodTypeDesc SET_BIT =
      MethodTypeDesc.of(
          ConstantDescs.CD_void, CD_SEGMENT, ConstantDescs.CD_long, ConstantDescs.CD_boolean);

  private static ClassDesc desc(Class<?> type) {
    return type.describeConstable().orElseThrow(() -> new EmitFailure("no descriptor: " + type));
  }

  /** Whether values of {@code type} are two {@code long} words. */
  private static boolean wide(PhysicalTypeId type) {
    return type == PhysicalTypeId.INT128
        || type == PhysicalTypeId.UINT128
        || type == PhysicalTypeId.INTERVAL;
  }

  private static TypeKind kind(PhysicalTypeId type) {
    return TypeKind.from(desc(javaType(type)));
  }

  /** The Java type of a one-word value of {@code type}. */
  private static Class<?> javaType(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> boolean.class;
      case INT32, UINT32 -> int.class;
      case INT64, UINT64 -> long.class;
      case INT16, UINT16 -> short.class;
      case INT8, UINT8 -> byte.class;
      case DOUBLE -> double.class;
      case FLOAT -> float.class;
      case ANY,
          INT128,
          UINT128,
          INTERVAL,
          INTERNAL_ID,
          STRING,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new EmitFailure("no generated one-word type for " + type);
    };
  }

  private static String constantGetter(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> "booleanAt";
      case INT32, UINT32 -> "intAt";
      case INT64, UINT64 -> "longAt";
      case INT16, UINT16 -> "shortAt";
      case INT8, UINT8 -> "byteAt";
      case DOUBLE -> "doubleAt";
      case FLOAT -> "floatAt";
      case ANY,
          INT128,
          UINT128,
          INTERVAL,
          INTERNAL_ID,
          STRING,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new EmitFailure("no literal value for " + type);
    };
  }

  /** The {@code VectorOps} read of a one-word value of {@code type}. */
  private static String getter(PhysicalTypeId type) {
    return type == PhysicalTypeId.BOOL ? "bit" : constantGetter(type);
  }

  private static MethodTypeDesc getterType(PhysicalTypeId type) {
    return MethodTypeDesc.of(desc(javaType(type)), CD_SEGMENT, ConstantDescs.CD_long);
  }

  /** The {@code VectorOps} store of a fixed-width, non-Boolean value at its physical width. */
  private static String setter(PhysicalTypeId type) {
    return switch (type) {
      case INT32, UINT32 -> "setInt";
      case INT64, UINT64 -> "setLong";
      case INT16, UINT16 -> "setShort";
      case INT8, UINT8 -> "setByte";
      case DOUBLE -> "setDouble";
      case FLOAT -> "setFloat";
      case BOOL,
          ANY,
          INT128,
          UINT128,
          INTERVAL,
          INTERNAL_ID,
          STRING,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new EmitFailure("no generated store for " + type);
    };
  }

  private static MethodTypeDesc setterType(PhysicalTypeId type) {
    return MethodTypeDesc.of(
        ConstantDescs.CD_void, CD_SEGMENT, ConstantDescs.CD_long, desc(javaType(type)));
  }
}
