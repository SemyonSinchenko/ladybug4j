package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.function.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter.FailureHandler;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter.Form;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Generates the interpreter's batch kernels at build time: one class per scalar descriptor, with
 * one loop per selection form that calls the descriptor's definition through {@link KernelEmitter}
 * in {@link Form#CALL} form, plus the {@code GeneratedKernels.lookup} table.
 *
 * <p>The output is reproducible: descriptors are visited in registry order and no timestamp is
 * written. The generated sources are build outputs; they are never committed.
 */
public final class InterpreterKernelGenerator {

  private static final String PACKAGE = "io.github.semyonsinchenko.ladybug4j.expression";

  private InterpreterKernelGenerator() {}

  /** Command line: {@code <output-dir>}. */
  public static void main(String[] args) throws IOException {
    if (args.length != 1) {
      throw new IllegalArgumentException("usage: InterpreterKernelGenerator <output-dir>");
    }
    generate(Path.of(args[0]));
  }

  /** Writes every generated kernel and {@code GeneratedKernels} under {@code output}. */
  public static void generate(Path output) throws IOException {
    Path directory = output.resolve(PACKAGE.replace('.', '/'));
    Files.createDirectories(directory);
    List<KernelDescriptor> descriptors = new ArrayList<>();
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (!descriptor.definition().isNone()) {
        descriptors.add(descriptor);
      }
    }
    StringBuilder lookup = new StringBuilder();
    lookup.append("package ").append(PACKAGE).append(";\n\n");
    lookup.append("import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;\n");
    lookup.append("import java.util.Map;\n\n");
    lookup.append("/**\n");
    lookup.append(
        " * Generated lookup of the interpreter's batch kernels, keyed by implementation\n");
    lookup.append(" * and physical input types. Do not edit.\n");
    lookup.append(" */\n");
    lookup.append("final class GeneratedKernels {\n\n");
    lookup.append("  private static final Map<String, Kernel> KERNELS = kernels();\n\n");
    lookup.append("  private static Map<String, Kernel> kernels() {\n");
    lookup.append("    return Map.ofEntries(\n");
    for (int i = 0; i < descriptors.size(); i++) {
      KernelDescriptor descriptor = descriptors.get(i);
      String name = className(descriptor);
      String source = kernelSource(descriptor, name);
      Files.writeString(directory.resolve(name + ".java"), source, StandardCharsets.UTF_8);
      lookup
          .append("        Map.entry(")
          .append(javaString(key(descriptor)))
          .append(", new ")
          .append(name)
          .append("())")
          .append(i == descriptors.size() - 1 ? "" : ",")
          .append('\n');
    }
    lookup.append("    );\n");
    lookup.append("  }\n\n");
    lookup.append(
        "  /** The kernel of {@code descriptor}, or {@code IllegalArgumentException}. */\n");
    lookup.append("  static Kernel lookup(KernelDescriptor descriptor) {\n");
    lookup.append("    Kernel kernel = KERNELS.get(key(descriptor));\n");
    lookup.append("    if (kernel == null) {\n");
    lookup.append("      throw new IllegalArgumentException(\n");
    lookup.append(
        "          descriptor.implementation() + \" has no scalar evaluation kernel\");\n");
    lookup.append("    }\n");
    lookup.append("    return kernel;\n");
    lookup.append("  }\n\n");
    lookup.append("  private static String key(KernelDescriptor descriptor) {\n");
    lookup.append("    return descriptor.implementation().name() + descriptor.inputTypes();\n");
    lookup.append("  }\n\n");
    lookup.append("  private GeneratedKernels() {}\n");
    lookup.append("}\n");
    Files.writeString(
        directory.resolve("GeneratedKernels.java"), lookup.toString(), StandardCharsets.UTF_8);
  }

  /** The lookup key of a descriptor: implementation and physical input types. */
  private static String key(KernelDescriptor descriptor) {
    return descriptor.implementation().name() + descriptor.inputTypes();
  }

  private static String kernelSource(KernelDescriptor descriptor, String name) {
    StringBuilder out = new StringBuilder();
    out.append("package ").append(PACKAGE).append(";\n\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;\n");
    out.append("import java.lang.foreign.MemorySegment;\n");
    for (String owner : owners(descriptor)) {
      out.append("import io.github.semyonsinchenko.ladybug4j.function.kernel.")
          .append(owner)
          .append(";\n");
    }
    out.append("\n/** Generated batch kernel of ")
        .append(descriptor.implementation())
        .append(descriptor.inputTypes())
        .append(". Do not edit. */\n");
    out.append("final class ").append(name).append(" implements Kernel {\n\n");
    out.append("  @Override\n");
    out.append("  public void execute(\n");
    out.append("      Operand[] operands,\n");
    out.append("      SelectionVector selection,\n");
    out.append("      VectorView out,\n");
    out.append("      SourceRef source,\n");
    out.append("      ErrorSink errors$) {\n");
    out.append("    switch (selection.form()) {\n");
    out.append("      case ALL -> {\n");
    out.append("        final int end = selection.start() + selection.count();\n");
    out.append("        for (int position = selection.start(); position < end; position++) {\n");
    out.append("          eval(operands, position, out, source, errors$);\n");
    out.append("        }\n");
    out.append("      }\n");
    out.append("      case INDEXED -> {\n");
    out.append("        final MemorySegment positions = selection.positionsSegment();\n");
    out.append("        final int count = (int) selection.selectedCount();\n");
    out.append("        for (int i = 0; i < count; i++) {\n");
    out.append(
        "          eval(operands, positions.get(NativeLayouts.LE_INT, (long) i << 2), out, source,"
            + " errors$);\n");
    out.append("        }\n");
    out.append("      }\n");
    out.append("      case BITMASK -> {\n");
    out.append("        final MemorySegment words = selection.bitmaskWords();\n");
    out.append("        final int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);\n");
    out.append("        for (int w = 0; w < wordCount; w++) {\n");
    out.append("          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);\n");
    out.append("          while (word != 0) {\n");
    out.append("            final int position = (w << 6) + Long.numberOfTrailingZeros(word);\n");
    out.append("            word &= word - 1;\n");
    out.append("            eval(operands, position, out, source, errors$);\n");
    out.append("          }\n");
    out.append("        }\n");
    out.append("      }\n");
    out.append("    }\n");
    out.append("  }\n\n");
    out.append("  private static void eval(\n");
    out.append("      Operand[] operands,\n");
    out.append("      int position,\n");
    out.append("      VectorView out,\n");
    out.append("      SourceRef source,\n");
    out.append("      ErrorSink errors$) {\n");
    List<String> arguments = new ArrayList<>();
    List<String> validities = new ArrayList<>();
    int operands = descriptor.inputTypes().size();
    for (int i = 0; i < operands; i++) {
      out.append("    final int row")
          .append(i)
          .append(" = operands[")
          .append(i)
          .append("].row(position);\n");
      valueArguments(out, descriptor.inputTypes().get(i), i, arguments);
      validities.add("!operands[" + i + "].isNull(row" + i + ")");
    }
    if (descriptor.nullRule() == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
      // The null-sensitive rule passes the inputs' validity to the definition.
      arguments.clear();
      arguments.addAll(validities);
    }
    String resultType = resultType(descriptor.outputType());
    out.append("    ")
        .append(resultType)
        .append(" result = ")
        .append(defaultValue(resultType))
        .append(";\n");
    out.append("    boolean valid = false;\n");
    String rendered =
        KernelEmitter.render(
            Form.CALL,
            descriptor,
            arguments,
            validities,
            "result",
            "valid",
            "errors$",
            "    ",
            failureHandler());
    out.append(rendered);
    out.append("    if (valid) {\n");
    out.append("      ").append(write(descriptor.outputType())).append('\n');
    out.append("    } else {\n");
    out.append("      out.setNull(position);\n");
    out.append("    }\n");
    out.append("  }\n");
    out.append("}\n");
    return out.toString();
  }

  private static FailureHandler failureHandler() {
    return failureCall ->
        "throw new ExpressionEvaluationException(source, position, " + failureCall + ");";
  }

  private static void valueArguments(
      StringBuilder out, PhysicalTypeId type, int operand, List<String> arguments) {
    String at = "operands[" + operand + "].data";
    String row = "((long) operands[" + operand + "].base + row" + operand + ")";
    switch (type) {
      case BOOL -> arguments.add("Validity.isValid(" + at + ", " + row + ")");
      case INT64 -> arguments.add(at + ".get(NativeLayouts.LE_LONG, " + row + " << 3)");
      case INT32 -> arguments.add(at + ".get(NativeLayouts.LE_INT, " + row + " << 2)");
      case STRING -> {
        arguments.add(at);
        arguments.add("operands[" + operand + "].utf8Start(row" + operand + ")");
        arguments.add(
            "operands["
                + operand
                + "].utf8Length(row"
                + operand
                + ", operands["
                + operand
                + "].utf8Start(row"
                + operand
                + "))");
      }
      case INTERNAL_ID -> {
        arguments.add("operands[" + operand + "].view.tableIdAt(row" + operand + ")");
        arguments.add("operands[" + operand + "].view.offsetAt(row" + operand + ")");
      }
      case ANY -> {}
      case INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalArgumentException("no interpreter kernel for " + type);
    }
  }

  private static String className(KernelDescriptor descriptor) {
    StringBuilder name = new StringBuilder();
    for (String part : descriptor.implementation().name().split("_")) {
      name.append(Character.toUpperCase(part.charAt(0)))
          .append(part.substring(1).toLowerCase(java.util.Locale.ROOT));
    }
    Set<String> types = new LinkedHashSet<>();
    for (PhysicalTypeId type : descriptor.inputTypes()) {
      types.add(typeName(type));
    }
    for (String type : types) {
      name.append(type);
    }
    return name.append("Kernel").toString();
  }

  private static String typeName(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> "Bool";
      case INT64 -> "Int64";
      case INT32 -> "Int32";
      case STRING -> "String";
      case INTERNAL_ID -> "InternalId";
      case ANY -> "Any";
      case INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalArgumentException("no interpreter kernel type name for " + type);
    };
  }

  private static Set<String> owners(KernelDescriptor descriptor) {
    Set<String> owners = new LinkedHashSet<>();
    KernelMethod definition = descriptor.definition();
    owners.add(definition.owner());
    return owners;
  }

  private static String resultType(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> "boolean";
      case INT32 -> "int";
      case INT64 -> "long";
      case ANY,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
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
          throw new IllegalArgumentException("no interpreter result type for " + type);
    };
  }

  private static String defaultValue(String type) {
    return switch (type) {
      case "boolean" -> "false";
      case "int" -> "0";
      case "long" -> "0L";
      default -> throw new IllegalArgumentException("no default for " + type);
    };
  }

  private static String write(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> "out.setBoolean(position, result);";
      case INT32 -> "out.setInt(position, result);";
      case INT64 -> "out.setLong(position, result);";
      case ANY,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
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
          throw new IllegalArgumentException("no interpreter output write for " + type);
    };
  }

  private static String javaString(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }
}
