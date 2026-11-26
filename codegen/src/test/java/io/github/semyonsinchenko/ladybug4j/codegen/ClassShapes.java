package io.github.semyonsinchenko.ladybug4j.codegen;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.DoubleEntry;
import java.lang.classfile.constantpool.FloatEntry;
import java.lang.classfile.constantpool.IntegerEntry;
import java.lang.classfile.constantpool.LongEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.StringEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.util.ArrayList;
import java.util.List;

/**
 * The class-shape view of an emitted stage for tests: its methods' instructions, the methods its
 * run methods invoke, and the values and texts of its constant pool.
 */
final class ClassShapes {

  private ClassShapes() {}

  /** The class bytes the production path emits for an analyzed region, with dense loops. */
  static byte[] bytes(RegionCompilation compilation, String simpleName) {
    return StageBytecodeEmitter.emit(compilation.ir, compilation.partition, simpleName, true);
  }

  /** The class bytes of {@code region}, analyzed and emitted with dense loops. */
  static byte[] bytes(io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion region) {
    RegionCompilation compilation = RegionCompilation.analyze(null, region);
    if (!compilation.eligible()) {
      throw new AssertionError(compilation.fallback() + " " + compilation.analysisDetail);
    }
    return bytes(compilation, "Stage_shape");
  }

  /** The {@code Owner.method} names every {@code run<i>} method invokes, in order. */
  static List<String> invoked(byte[] bytes) {
    List<String> calls = new ArrayList<>();
    for (CodeElement element : runInstructions(bytes)) {
      if (element instanceof InvokeInstruction invoke) {
        String owner = invoke.owner().asInternalName();
        calls.add(owner.substring(owner.lastIndexOf('/') + 1) + "." + invoke.name().stringValue());
      }
    }
    return calls;
  }

  /** Every instruction of the {@code run<i>} methods, in method order. */
  static List<CodeElement> runInstructions(byte[] bytes) {
    List<CodeElement> elements = new ArrayList<>();
    for (MethodModel method : model(bytes).methods()) {
      String name = method.methodName().stringValue();
      if (!name.startsWith("run") || name.equals("run")) {
        continue;
      }
      for (CodeElement element : method.code().map(CodeModel::elementList).orElse(List.of())) {
        elements.add(element);
      }
    }
    return elements;
  }

  /** The integer values the run methods load as instruction operands or pool constants. */
  static List<Long> loadedIntegers(byte[] bytes) {
    List<Long> values = new ArrayList<>();
    for (CodeElement element : runInstructions(bytes)) {
      if (element instanceof ConstantInstruction constant
          && constant.constantValue() instanceof Number number
          && !(number instanceof Double)
          && !(number instanceof Float)) {
        values.add(number.longValue());
      }
    }
    return values;
  }

  /**
   * The numeric constants of the constant pool ({@code Integer}, {@code Long}, {@code Float} and
   * {@code Double} entries) and its string constants, as text.
   */
  static List<String> poolValues(byte[] bytes) {
    List<String> values = new ArrayList<>();
    for (PoolEntry entry : model(bytes).constantPool()) {
      switch (entry) {
        case IntegerEntry value -> values.add(Integer.toString(value.intValue()));
        case LongEntry value -> values.add(Long.toString(value.longValue()));
        case FloatEntry value -> values.add(Float.toString(value.floatValue()));
        case DoubleEntry value -> values.add(Double.toString(value.doubleValue()));
        case StringEntry value -> values.add(value.stringValue());
        default -> {}
      }
    }
    return values;
  }

  /** Every UTF-8 entry of the constant pool: names, descriptors and string constants. */
  static List<String> poolTexts(byte[] bytes) {
    List<String> texts = new ArrayList<>();
    for (PoolEntry entry : model(bytes).constantPool()) {
      if (entry instanceof Utf8Entry utf8) {
        texts.add(utf8.stringValue());
      }
    }
    return texts;
  }

  static ClassModel model(byte[] bytes) {
    return ClassFile.of().parse(bytes);
  }
}
