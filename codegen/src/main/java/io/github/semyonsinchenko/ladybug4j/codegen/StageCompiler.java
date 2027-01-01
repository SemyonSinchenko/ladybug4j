package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.generated.HiddenStageHost;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.NameAndTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.function.IntFunction;

/**
 * Emits, budgets, defines, and audits one generated stage class.
 *
 * <ul>
 *   <li>Emission: {@link StageBytecodeEmitter} emits the class bytes; a definition that does not
 *       resolve falls back with {@link FallbackReason#EMIT_FAILED}.
 *   <li>Split: a class with a method over {@link CodegenOptions#SPLIT_METHOD_BYTES} (or the budget,
 *       when smaller) is emitted again with half the aggregates per update group method, and then
 *       from the partition under each smaller node cap per run ({@link #NODES_PER_RUN}) that
 *       changes the runs, until its largest method fits. The emitted form with the smallest largest
 *       method is kept, the first one on a tie.
 *   <li>Budget: no method of the class may have more than {@code maxMethodBytes} bytes of code, by
 *       default {@link CodegenOptions#HUGE_METHOD_LIMIT}, above which C2 does not compile a method.
 *       A class whose split forms are all over the budget is split again with the set-bit loop
 *       only; still over, the stage falls back with {@link FallbackReason#BYTECODE_BUDGET}.
 *   <li>Definition: the class is defined as a hidden class in {@link StageBytecodeEmitter#PACKAGE}
 *       through {@link HiddenStageHost}, so it has no loader of its own and is unloaded when
 *       unreachable. A hidden class resolves through the codegen module's loader, so its constant
 *       pool is checked first: it may name only {@code java.lang} and {@code java.lang.foreign},
 *       {@code codegen.runtime}, {@link CompiledStage}, {@link ErrorSink}, {@link
 *       FunctionValueException}, and the {@code *Definitions} classes. A rejected or failing
 *       definition falls back with {@link FallbackReason#COMPILE_FAILED}.
 *   <li>Audit: the defined class is reflected once. Static fields must be final primitives, and the
 *       only instance field is the final constants reference.
 * </ul>
 */
final class StageCompiler {

  /**
   * One compilation's outcome: a factory, or a fallback reason with its detail, and in both cases
   * the class size in bytes and the render (emission) and compile (definition) times. It keeps no
   * class bytes, so a cached outcome costs only its class.
   */
  record Outcome(
      CompiledStageFactory factory,
      FallbackReason failure,
      String detail,
      int classBytes,
      long renderNanos,
      long compileNanos) {

    static Outcome compiled(CompiledStageFactory factory) {
      return new Outcome(
          factory, null, null, factory.classBytes(), factory.renderNanos(), factory.compileNanos());
    }

    static Outcome failed(
        FallbackReason reason, String detail, int classBytes, long renderNanos, long compileNanos) {
      return new Outcome(null, reason, detail, classBytes, renderNanos, compileNanos);
    }
  }

  private static final String RUNTIME = "io.github.semyonsinchenko.ladybug4j.codegen.runtime.";

  /** The node caps per run a class over the split size is partitioned with, in order. */
  static final int[] NODES_PER_RUN = {CodegenOptions.MAX_NODES_PER_RUN, 32, 16, 8};

  private StageCompiler() {}

  /**
   * Emits and defines the class {@code simpleName} of {@code ir} and {@code partition} under the
   * bytecode budget {@code maxMethodBytes}, with the Vector API flavors.
   */
  static Outcome compile(StageIR ir, Partition partition, String simpleName, int maxMethodBytes) {
    return compile(ir, partition, simpleName, maxMethodBytes, true);
  }

  /**
   * {@link #compile(StageIR, Partition, String, int)}, with or without the Vector API flavors of
   * dense word filters. The flavor counts against the budget; the set-bit-only form has none.
   */
  static Outcome compile(
      StageIR ir,
      Partition partition,
      String simpleName,
      int maxMethodBytes,
      boolean vectorFlavors) {
    return compile(ir, partition, null, simpleName, maxMethodBytes, vectorFlavors);
  }

  /**
   * {@link #compile(StageIR, Partition, String, int, boolean)} for a region whose class also
   * updates the aggregate sink it feeds with {@code fused} arguments, or none when {@code fused} is
   * null. The partition is fixed: only the update's group methods are split.
   */
  static Outcome compile(
      StageIR ir,
      Partition partition,
      FusedArguments fused,
      String simpleName,
      int maxMethodBytes,
      boolean vectorFlavors) {
    return compile(ir, nodesPerRun -> partition, fused, simpleName, maxMethodBytes, vectorFlavors);
  }

  /**
   * Emits and defines the class {@code simpleName} of {@code ir}, with {@code partitions} the
   * region's partition under a node cap per run, and {@code fused} the arguments of the aggregate
   * sink the class also updates, or none when null. The class is split to {@link
   * CodegenOptions#SPLIT_METHOD_BYTES} and must fit {@code maxMethodBytes}; see the class comment.
   */
  static Outcome compile(
      StageIR ir,
      IntFunction<Partition> partitions,
      FusedArguments fused,
      String simpleName,
      int maxMethodBytes,
      boolean vectorFlavors) {
    int splitBytes = Math.min(CodegenOptions.SPLIT_METHOD_BYTES, maxMethodBytes);
    long start = System.nanoTime();
    Emitted best = null;
    try {
      for (boolean dense : new boolean[] {true, false}) {
        // Over budget with both rows-loop forms: keep only the set-bit loop.
        boolean flavors = dense && vectorFlavors;
        Partition previous = null;
        for (int nodesPerRun : NODES_PER_RUN) {
          Partition partition = partitions.apply(nodesPerRun);
          if (previous != null && partition.ineligible() != null) {
            break;
          }
          if (previous != null && partition.runs().size() == previous.runs().size()) {
            // No run had more nodes than the smaller cap: the same partition.
            continue;
          }
          previous = partition;
          Emitted emitted = emitSplit(ir, partition, fused, simpleName, dense, flavors, splitBytes);
          if (best == null || emitted.largest < best.largest) {
            best = new Emitted(emitted.bytes, emitted.largest, nodesPerRun);
          }
          if (emitted.largest <= splitBytes) {
            break;
          }
        }
        if (best.largest <= maxMethodBytes) {
          break;
        }
      }
    } catch (StageBytecodeEmitter.EmitFailure failure) {
      return Outcome.failed(
          FallbackReason.EMIT_FAILED, failure.getMessage(), 0, System.nanoTime() - start, 0);
    } catch (RuntimeException failure) {
      return Outcome.failed(
          FallbackReason.COMPILE_FAILED,
          "emitting failed: " + describe(failure),
          0,
          System.nanoTime() - start,
          0);
    }
    long renderNanos = System.nanoTime() - start;
    if (best.largest > maxMethodBytes) {
      return Outcome.failed(
          FallbackReason.BYTECODE_BUDGET,
          "a method of "
              + best.largest
              + " bytes of code exceeds the budget of "
              + maxMethodBytes
              + " even with the set-bit loop only",
          best.bytes.length,
          renderNanos,
          0);
    }
    return define(best.bytes, simpleName, renderNanos, best.nodesPerRun);
  }

  /** Emitted class bytes, the code length of their largest method, and the partition's node cap. */
  private record Emitted(byte[] bytes, int largest, int nodesPerRun) {}

  /**
   * The class of {@code partition}, with the update's aggregates per group method halved until
   * every method fits {@code splitBytes} or a group holds one aggregate.
   */
  private static Emitted emitSplit(
      StageIR ir,
      Partition partition,
      FusedArguments fused,
      String simpleName,
      boolean dense,
      boolean flavors,
      int splitBytes) {
    int groupSize = fused == null ? 1 : Math.max(1, fused.update().steps().size());
    byte[] bytes = emit(ir, partition, fused, simpleName, dense, flavors, groupSize);
    int largest = largestMethod(bytes);
    while (largest > splitBytes && fused != null && groupSize > 1) {
      groupSize = (groupSize + 1) / 2;
      bytes = emit(ir, partition, fused, simpleName, dense, flavors, groupSize);
      largest = largestMethod(bytes);
    }
    return new Emitted(bytes, largest, 0);
  }

  /**
   * Emits and defines the operator stage class {@code simpleName} of {@code ir} under the bytecode
   * budget {@code maxMethodBytes}.
   */
  static Outcome compileOperator(OperatorIR ir, String simpleName, int maxMethodBytes) {
    long start = System.nanoTime();
    byte[] bytes;
    int largest;
    try {
      bytes = OperatorStageEmitter.emit(ir, simpleName);
      largest = largestMethod(bytes);
      if (ir instanceof AggregateUpdateIR update) {
        // Halve the aggregates per group method until every method fits the split size.
        int groupSize = update.steps().size();
        int splitBytes = Math.min(CodegenOptions.SPLIT_METHOD_BYTES, maxMethodBytes);
        while (largest > splitBytes && groupSize > 1) {
          groupSize = (groupSize + 1) / 2;
          bytes = AggregateUpdateEmitter.emit(update, simpleName, groupSize);
          largest = largestMethod(bytes);
        }
      }
    } catch (RuntimeException failure) {
      return Outcome.failed(
          FallbackReason.EMIT_FAILED,
          "emitting failed: " + describe(failure),
          0,
          System.nanoTime() - start,
          0);
    }
    long renderNanos = System.nanoTime() - start;
    if (largest > maxMethodBytes) {
      return Outcome.failed(
          FallbackReason.BYTECODE_BUDGET,
          "a method of " + largest + " bytes of code exceeds the budget of " + maxMethodBytes,
          bytes.length,
          renderNanos,
          0);
    }
    return define(bytes, simpleName, renderNanos);
  }

  private static byte[] emit(
      StageIR ir,
      Partition partition,
      FusedArguments fused,
      String simpleName,
      boolean dense,
      boolean flavors,
      int groupSize) {
    return fused == null
        ? StageBytecodeEmitter.emit(ir, partition, simpleName, dense, flavors)
        : StageBytecodeEmitter.emit(ir, partition, fused, simpleName, dense, flavors, groupSize);
  }

  /** The code length of the largest method of {@code bytes}. */
  static int largestMethod(byte[] bytes) {
    ClassModel model = ClassFile.of().parse(bytes);
    int largest = 0;
    for (MethodModel method : model.methods()) {
      int size = method.code().map(code -> ((CodeAttribute) code).codeLength()).orElse(0);
      largest = Math.max(largest, size);
    }
    return largest;
  }

  /** {@link #define(byte[], String, long, int)} for bytes of the default node cap per run. */
  static Outcome define(byte[] bytes, String simpleName, long renderNanos) {
    return define(bytes, simpleName, renderNanos, CodegenOptions.MAX_NODES_PER_RUN);
  }

  /**
   * Defines emitted class bytes: the constant-pool check, the hidden-class definition and the
   * audit. The outcome's compile time covers all three; {@code nodesPerRun} is the node cap per run
   * of the partition the bytes were emitted for.
   */
  static Outcome define(byte[] bytes, String simpleName, long renderNanos, int nodesPerRun) {
    long start = System.nanoTime();
    String className = StageBytecodeEmitter.PACKAGE + "." + simpleName;
    try {
      requireAdmittedConstantPool(bytes, className);
      MethodHandles.Lookup host =
          MethodHandles.privateLookupIn(HiddenStageHost.class, MethodHandles.lookup());
      Class<?> type = host.defineHiddenClass(bytes, true).lookupClass();
      audit(type);
      recordMethods(bytes, className);
      Constructor<?> constructor = type.getConstructor(StageConstants.class);
      return Outcome.compiled(
          new CompiledStageFactory(
              type,
              constructor,
              bytes.length,
              renderNanos,
              System.nanoTime() - start,
              nodesPerRun));
    } catch (Exception | LinkageError failure) {
      return Outcome.failed(
          FallbackReason.COMPILE_FAILED,
          describe(failure),
          bytes.length,
          renderNanos,
          System.nanoTime() - start);
    }
  }

  /** Emits one {@link StageMethodEvent} per method of a defined class when a recording wants it. */
  private static void recordMethods(byte[] bytes, String className) {
    if (!PlatformSupport.JFR) {
      return;
    }
    StageMethodEvent probe = new StageMethodEvent();
    if (!probe.isEnabled()) {
      return;
    }
    for (MethodModel method : ClassFile.of().parse(bytes).methods()) {
      StageMethodEvent event = new StageMethodEvent();
      event.stageClass = className;
      event.method = method.methodName().stringValue();
      event.bytecodeBytes =
          method.code().map(code -> ((CodeAttribute) code).codeLength()).orElse(0);
      event.commit();
    }
  }

  /** The failure and its causes, so the fallback detail names the actual problem. */
  private static String describe(Throwable failure) {
    StringBuilder out = new StringBuilder();
    Throwable current = failure;
    for (int depth = 0; current != null && depth < 4; depth++) {
      if (depth > 0) {
        out.append("; caused by ");
      }
      out.append(current.getClass().getName()).append(": ").append(current.getMessage());
      current = current.getCause();
    }
    return out.toString();
  }

  /**
   * Rejects a class reference outside the allowlist: every class constant, and every class a field,
   * method, or member-reference descriptor names. The generated class itself is admitted, as is a
   * primitive (array) type; every other class must pass {@link #permitted(String)}.
   */
  static void requireAdmittedConstantPool(byte[] bytes, String className) {
    ClassModel model = ClassFile.of().parse(bytes);
    String generatedInternal = className.replace('.', '/');
    for (PoolEntry entry : model.constantPool()) {
      if (entry instanceof ClassEntry classEntry) {
        requireAdmitted(classEntry.asInternalName(), generatedInternal, className);
      } else if (entry instanceof NameAndTypeEntry member) {
        requireAdmittedDescriptor(member.type().stringValue(), generatedInternal, className);
      }
    }
    for (FieldModel field : model.fields()) {
      requireAdmittedDescriptor(field.fieldType().stringValue(), generatedInternal, className);
    }
    for (MethodModel method : model.methods()) {
      requireAdmittedDescriptor(method.methodType().stringValue(), generatedInternal, className);
    }
  }

  /** Checks every {@code L...;} class a field or method descriptor names. */
  private static void requireAdmittedDescriptor(
      String descriptor, String generatedInternal, String className) {
    int start = descriptor.indexOf('L');
    while (start >= 0) {
      int end = descriptor.indexOf(';', start);
      requireAdmitted(descriptor.substring(start + 1, end), generatedInternal, className);
      start = descriptor.indexOf('L', end);
    }
  }

  private static void requireAdmitted(String internal, String generatedInternal, String className) {
    if (internal.equals(generatedInternal)) {
      return;
    }
    String name = binaryName(internal);
    if (name != null && !permitted(name)) {
      throw new IllegalStateException(
          "forbidden constant-pool class reference " + internal + " in " + className);
    }
  }

  /** The binary name of a class internal name, or {@code null} for an array of a primitive. */
  private static String binaryName(String internal) {
    if (!internal.startsWith("[")) {
      return internal.replace('/', '.');
    }
    String rest = internal;
    while (rest.startsWith("[")) {
      rest = rest.substring(1);
    }
    if (rest.startsWith("L") && rest.endsWith(";")) {
      return rest.substring(1, rest.length() - 1).replace('/', '.');
    }
    return null;
  }

  /**
   * Rejects a generated class with state: a static field that is not a final primitive, an instance
   * field other than the final constants, or a class that is not a {@link CompiledStage}.
   */
  static void audit(Class<?> type) {
    if (!CompiledStage.class.isAssignableFrom(type)
        && !CompiledOperatorStage.class.isAssignableFrom(type)) {
      throw new IllegalStateException(
          type.getName() + " implements neither CompiledStage nor CompiledOperatorStage");
    }
    for (Field field : type.getDeclaredFields()) {
      int modifiers = field.getModifiers();
      Class<?> fieldType = field.getType();
      if (!Modifier.isFinal(modifiers)) {
        throw new IllegalStateException(
            "generated field " + field.getName() + " of " + type.getName() + " is not final");
      }
      if (Modifier.isStatic(modifiers)) {
        if (!fieldType.isPrimitive()) {
          throw new IllegalStateException(
              "generated static field " + field.getName() + " has type " + fieldType.getName());
        }
      } else if (fieldType != StageConstants.class) {
        throw new IllegalStateException(
            "generated instance field " + field.getName() + " has type " + fieldType.getName());
      }
    }
  }

  /** Whether generated stages may reference the binary class {@code name}. */
  static boolean permitted(String name) {
    String javaLang = "java.lang.";
    if (name.startsWith(javaLang)) {
      String rest = name.substring(javaLang.length());
      return rest.indexOf('.') < 0
          || rest.startsWith("foreign.") && rest.indexOf('.', "foreign.".length()) < 0;
    }
    return (name.startsWith(RUNTIME) && name.indexOf('.', RUNTIME.length()) < 0)
        || name.equals(CompiledStage.class.getName())
        || name.equals(CompiledOperatorStage.class.getName())
        || name.equals(ErrorSink.class.getName())
        || name.equals(FunctionValueException.class.getName())
        || definitionClass(name);
  }

  /** A {@code function.kernel.*Definitions} class, for the definition and failure methods. */
  private static boolean definitionClass(String name) {
    String kernel = "io.github.semyonsinchenko.ladybug4j.function.kernel.";
    if (!name.startsWith(kernel)) {
      return false;
    }
    String simple = name.substring(kernel.length());
    return simple.indexOf('.') < 0 && simple.endsWith("Definitions");
  }
}
