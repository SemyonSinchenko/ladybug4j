package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.function.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBody;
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
    lookup.append("import java.util.Map;\n");
    lookup.append("import java.util.function.Function;\n\n");
    lookup.append("/**\n");
    lookup.append(
        " * Generated lookup of the interpreter's batch kernels, keyed by implementation\n");
    lookup.append(" * and physical input types. Do not edit.\n");
    lookup.append(" */\n");
    lookup.append("final class GeneratedKernels {\n\n");
    lookup.append(
        "  private static final Map<String, Function<long[], Kernel>> KERNELS = kernels();\n\n");
    lookup.append("  private static Map<String, Function<long[], Kernel>> kernels() {\n");
    lookup.append("    return Map.ofEntries(\n");
    for (int i = 0; i < descriptors.size(); i++) {
      KernelDescriptor descriptor = descriptors.get(i);
      String name = className(descriptor);
      String source = kernelSource(descriptor, name);
      Files.writeString(directory.resolve(name + ".java"), source, StandardCharsets.UTF_8);
      // A kernel without constants is shared; one with constants is built per evaluator.
      String factory =
          descriptor.constants().isEmpty() ? "shared(new " + name + "())" : name + "::new";
      lookup
          .append("        Map.entry(")
          .append(javaString(key(descriptor)))
          .append(", ")
          .append(factory)
          .append(")")
          .append(i == descriptors.size() - 1 ? "" : ",")
          .append('\n');
    }
    lookup.append("    );\n");
    lookup.append("  }\n\n");
    lookup.append("  private static Function<long[], Kernel> shared(Kernel kernel) {\n");
    lookup.append("    return constants -> kernel;\n");
    lookup.append("  }\n\n");
    lookup.append(
        "  /** The kernel of {@code descriptor}, or {@code IllegalArgumentException}. */\n");
    lookup.append("  static Kernel lookup(KernelDescriptor descriptor) {\n");
    lookup.append("    return lookup(descriptor, new long[0]);\n");
    lookup.append("  }\n\n");
    lookup.append(
        "  /** The kernel of {@code descriptor} over its decimal {@code constants}. */\n");
    lookup.append("  static Kernel lookup(KernelDescriptor descriptor, long[] constants) {\n");
    lookup.append("    Function<long[], Kernel> kernel = KERNELS.get(key(descriptor));\n");
    lookup.append("    if (kernel == null) {\n");
    lookup.append("      throw new IllegalArgumentException(\n");
    lookup.append(
        "          descriptor.implementation() + \" has no scalar evaluation kernel\");\n");
    lookup.append("    }\n");
    lookup.append("    if (constants.length != descriptor.constants().size()) {\n");
    lookup.append("      throw new IllegalArgumentException(\n");
    lookup.append(
        "          descriptor.implementation() + \" takes the constants \"\n"
            + "              + descriptor.constants());\n");
    lookup.append("    }\n");
    lookup.append("    return kernel.apply(constants);\n");
    lookup.append("  }\n\n");
    lookup.append("  private static String key(KernelDescriptor descriptor) {\n");
    lookup.append(
        "    return descriptor.implementation().name() + descriptor.inputTypes() + \"->\"\n"
            + "        + descriptor.outputType()\n"
            + "        + (descriptor.implementation().isTemporalCast()\n"
            + "            ? \" \" + descriptor.definition().reference()\n"
            + "            : \"\");\n");
    lookup.append("  }\n\n");
    lookup.append("  private GeneratedKernels() {}\n");
    lookup.append("}\n");
    Files.writeString(
        directory.resolve("GeneratedKernels.java"), lookup.toString(), StandardCharsets.UTF_8);
  }

  /**
   * The lookup key of a descriptor: implementation, physical input types, output type, and for a
   * temporal cast its definition, since the casts to one target share their physical types.
   */
  private static String key(KernelDescriptor descriptor) {
    return descriptor.implementation().name()
        + descriptor.inputTypes()
        + "->"
        + descriptor.outputType()
        + (descriptor.implementation().isTemporalCast()
            ? " " + descriptor.definition().reference()
            : "");
  }

  private static String kernelSource(KernelDescriptor descriptor, String name) {
    StringBuilder out = new StringBuilder();
    out.append("package ").append(PACKAGE).append(";\n\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;\n");
    boolean structural = descriptor.capability() == VectorCapability.STRUCTURAL;
    if (structural) {
      for (String type : STRUCTURAL_TYPES) {
        out.append("import io.github.semyonsinchenko.ladybug4j.function.kernel.")
            .append(type)
            .append(";\n");
      }
    }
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
    int constants = descriptor.constants().size();
    StringBuilder constantArguments = new StringBuilder();
    StringBuilder constantParameters = new StringBuilder();
    if (constants > 0) {
      // The decimal constants of one evaluator, read once per batch into the loop's locals.
      for (int i = 0; i < constants; i++) {
        out.append("  private final long constant").append(i).append(";\n");
        constantArguments.append(", constant").append(i);
        constantParameters.append(",\n      long constant").append(i);
      }
      out.append("\n  ").append(name).append("(long[] constants) {\n");
      for (int i = 0; i < constants; i++) {
        out.append("    this.constant").append(i).append(" = constants[").append(i).append("];\n");
      }
      out.append("  }\n\n");
    }
    out.append("  @Override\n");
    out.append("  public void execute(\n");
    out.append("      Operand[] operands,\n");
    out.append("      SelectionVector selection,\n");
    out.append("      VectorView out,\n");
    out.append("      StructuralContext context,\n");
    out.append("      SourceRef source,\n");
    out.append("      ErrorSink errors$) {\n");
    for (int i = 0; i < constants; i++) {
      out.append("    final long constant")
          .append(i)
          .append(" = this.constant")
          .append(i)
          .append(";\n");
    }
    out.append("    switch (selection.form()) {\n");
    out.append("      case ALL -> {\n");
    out.append("        final int end = selection.start() + selection.count();\n");
    out.append("        for (int position = selection.start(); position < end; position++) {\n");
    out.append(
        "          eval(operands, position, out, context, source, errors$"
            + constantArguments
            + ");\n");
    out.append("        }\n");
    out.append("      }\n");
    out.append("      case INDEXED -> {\n");
    out.append("        final MemorySegment positions = selection.positionsSegment();\n");
    out.append("        final int count = (int) selection.selectedCount();\n");
    out.append("        for (int i = 0; i < count; i++) {\n");
    out.append(
        "          eval(operands, positions.get(NativeLayouts.LE_INT, (long) i << 2), out,"
            + " context, source, errors$"
            + constantArguments
            + ");\n");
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
    out.append(
        "            eval(operands, position, out, context, source, errors$"
            + constantArguments
            + ");\n");
    out.append("          }\n");
    out.append("        }\n");
    out.append("      }\n");
    out.append("    }\n");
    out.append("  }\n\n");
    out.append("  private static void eval(\n");
    out.append("      Operand[] operands,\n");
    out.append("      int position,\n");
    out.append("      VectorView out,\n");
    out.append("      StructuralContext context,\n");
    out.append("      SourceRef source,\n");
    out.append("      ErrorSink errors$").append(constantParameters).append(") {\n");
    List<String> arguments = new ArrayList<>();
    List<String> validities = new ArrayList<>();
    boolean varLength = descriptor.implementation().isVarLength();
    int operands = descriptor.inputTypes().size();
    for (int i = 0; i < operands && !varLength; i++) {
      out.append("    final int row")
          .append(i)
          .append(" = operands[")
          .append(i)
          .append("].row(position);\n");
      PhysicalTypeId type = descriptor.inputTypes().get(i);
      if (structural && structuralOperand(type)) {
        arguments.add("operands[" + i + "].access");
        arguments.add("row" + i);
      } else {
        valueArguments(out, type, i, arguments);
      }
      validities.add("!operands[" + i + "].isNull(row" + i + ")");
    }
    if (varLength) {
      // A variable-arity kernel reads every argument, nulls included, through its arguments.
      validities.add("true");
    }
    for (int i = 0; i < constants; i++) {
      arguments.add("constant" + i);
    }
    if (descriptor.nullRule() == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
      // The null-sensitive rule passes the inputs' validity to the definition.
      arguments.clear();
      arguments.addAll(validities);
    }
    String writer = null;
    if (structural) {
      KernelBody body =
          KernelBodies.body(descriptor.definition().owner(), descriptor.definition().method());
      int parameters = body.parameterTypes().size() - (body.fallible() ? 1 : 0);
      for (int p = arguments.size(); p < parameters; p++) {
        String type = body.parameterTypes().get(p);
        String context = contextArgument(type, descriptor);
        arguments.add(context);
        if (type.endsWith("Writer")) {
          writer = context;
        }
      }
    }
    if (writer == null && descriptor.wideOutput()) {
      out.append("    long resultLow = 0L;\n");
      out.append("    long resultHigh = 0L;\n");
    } else {
      String resultType = writer != null ? "boolean" : resultType(descriptor.outputType());
      out.append("    ")
          .append(resultType)
          .append(" result = ")
          .append(defaultValue(resultType))
          .append(";\n");
    }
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
    if (writer != null) {
      // The definition wrote a valid value itself; only a null remains to be written.
      out.append("    if (!(valid && result)) {\n");
      out.append("      ").append(writer).append(".setNull(position);\n");
      out.append("    }\n");
    } else {
      out.append("    if (valid) {\n");
      out.append("      ").append(write(descriptor.outputType())).append('\n');
      out.append("    } else {\n");
      out.append("      out.setNull(position);\n");
      out.append("    }\n");
    }
    out.append("  }\n");
    out.append("}\n");
    return out.toString();
  }

  /** The borrowed structural types a structural definition takes, imported by its kernel. */
  private static final List<String> STRUCTURAL_TYPES =
      List.of(
          "ArgumentAccess",
          "ListWriter",
          "NestedComparator",
          "PathWriter",
          "StructWriter",
          "UnionWriter",
          "ValueAccess",
          "ValueWriter");

  /**
   * Whether a structural kernel receives the operand of {@code type} as its borrowed access and
   * row: a list, array, struct, map, or union, or an argument a list, struct, or union receives
   * whole.
   */
  private static boolean structuralOperand(PhysicalTypeId type) {
    return type == PhysicalTypeId.LIST
        || type == PhysicalTypeId.ARRAY
        || type == PhysicalTypeId.STRUCT
        || type == PhysicalTypeId.ANY;
  }

  /** The kernel argument of a definition parameter after the operands. */
  private static String contextArgument(String type, KernelDescriptor descriptor) {
    return switch (type) {
      case "ArgumentAccess" -> "context.arguments";
      case "ListWriter" -> "context.lists";
      case "ValueWriter" -> "context.values";
      case "StructWriter" -> "context.structs";
      case "PathWriter" -> "context.paths";
      case "UnionWriter" -> "context.unions";
      case "NestedComparator" -> "context.comparator";
      case "int" -> "position";
      default ->
          throw new IllegalStateException(
              descriptor.definition().reference() + " has an unexpected parameter " + type);
    };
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
      // Unsigned widths load their bit pattern into the same-width primitive.
      case INT64, UINT64 -> arguments.add(at + ".get(NativeLayouts.LE_LONG, " + row + " << 3)");
      case INT32, UINT32 -> arguments.add(at + ".get(NativeLayouts.LE_INT, " + row + " << 2)");
      case INT16, UINT16 -> arguments.add(at + ".get(NativeLayouts.LE_SHORT, " + row + " << 1)");
      case INT8, UINT8 ->
          arguments.add(at + ".get(java.lang.foreign.ValueLayout.JAVA_BYTE, " + row + ")");
      case DOUBLE -> arguments.add(at + ".get(NativeLayouts.LE_DOUBLE, " + row + " << 3)");
      case FLOAT -> arguments.add(at + ".get(NativeLayouts.LE_FLOAT, " + row + " << 2)");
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
      case INT128, UINT128 -> {
        // Two little-endian words, low first.
        arguments.add(at + ".get(NativeLayouts.LE_LONG, " + row + " << 4)");
        arguments.add(at + ".get(NativeLayouts.LE_LONG, (" + row + " << 4) + 8)");
      }
      case ANY -> {}
      case INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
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
    if (descriptor.capability() == VectorCapability.STRUCTURAL) {
      // Several structural kernels share an implementation and input types, such as the two RANGE
      // arities; the definition owner, the definition, and every input type keep their class
      // names apart.
      String owner = descriptor.definition().owner();
      String method = descriptor.definition().method();
      name.append(owner, 0, owner.length() - "Definitions".length())
          .append(Character.toUpperCase(method.charAt(0)))
          .append(method.substring(1));
      for (PhysicalTypeId type : descriptor.inputTypes()) {
        name.append(typeName(type));
      }
      return name.append("Kernel").toString();
    }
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
    if (descriptor.definition().owner().equals("DecimalDefinitions")) {
      // Decimal kernels share inputs and differ in their result width.
      name.append("To").append(typeName(descriptor.outputType()));
    }
    if (descriptor.implementation().isTemporalCast()) {
      // Temporal casts to one target share the physical input and differ in their definition.
      String method = descriptor.definition().method();
      name.append(Character.toUpperCase(method.charAt(0))).append(method.substring(1));
    }
    return name.append("Kernel").toString();
  }

  private static String typeName(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> "Bool";
      case INT64 -> "Int64";
      case INT32 -> "Int32";
      case INT16 -> "Int16";
      case INT8 -> "Int8";
      case UINT64 -> "UInt64";
      case UINT32 -> "UInt32";
      case UINT16 -> "UInt16";
      case UINT8 -> "UInt8";
      case DOUBLE -> "Double";
      case FLOAT -> "Float";
      case STRING -> "String";
      case INTERNAL_ID -> "InternalId";
      case ANY -> "Any";
      case LIST -> "List";
      case ARRAY -> "Array";
      case STRUCT -> "Struct";
      case INT128 -> "Int128";
      case UINT128 -> "UInt128";
      case INTERVAL, ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, JSON, POINTER ->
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
      case INT32, UINT32 -> "int";
      case INT64, UINT64 -> "long";
      case INT16, UINT16 -> "short";
      case INT8, UINT8 -> "byte";
      case DOUBLE -> "double";
      case FLOAT -> "float";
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
          throw new IllegalArgumentException("no interpreter result type for " + type);
    };
  }

  private static String defaultValue(String type) {
    return switch (type) {
      case "boolean" -> "false";
      case "int" -> "0";
      case "long" -> "0L";
      case "short" -> "(short) 0";
      case "byte" -> "(byte) 0";
      case "double" -> "0.0";
      case "float" -> "0.0f";
      default -> throw new IllegalArgumentException("no default for " + type);
    };
  }

  private static String write(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> "out.setBoolean(position, result);";
      case INT32, UINT32 -> "out.setInt(position, result);";
      case INT64, UINT64 -> "out.setLong(position, result);";
      case INT16, UINT16 -> "out.setShort(position, result);";
      case INT8, UINT8 -> "out.setByte(position, result);";
      case DOUBLE -> "out.setDouble(position, result);";
      case FLOAT -> "out.setFloat(position, result);";
      case INT128, UINT128 -> "out.setInt128(position, resultLow, resultHigh);";
      case ANY,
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
          throw new IllegalArgumentException("no interpreter output write for " + type);
    };
  }

  private static String javaString(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }
}
