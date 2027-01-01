package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBody;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter.FailureHandler;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Generates the interpreter's batch kernels at build time: one class per operation family (the
 * descriptors of one implementation), holding each descriptor's loops as methods named after the
 * descriptor and dispatching once per batch on the descriptor's index, plus the {@code
 * GeneratedKernels.lookup} table. One class per family rather than per descriptor keeps the class
 * count and the jar small: per-class files repeat their constant pools. Every loop calls the
 * descriptor's definition through {@link KernelEmitter}, as calls of the definition methods:
 *
 * <ul>
 *   <li>a kernel over one or two fixed-width or Boolean operands has one dense loop per operand
 *       flatness combination, chosen once per batch from the batch's exact facts. It walks 64-row
 *       words with a counted inner loop over linear addresses, builds Boolean and validity results
 *       in registers, and for a filter writes the survivors in the same pass. A throw-free fallible
 *       definition takes its error sink once per word and re-runs a failing word's selected valid
 *       lanes, so null and unselected lanes cannot fail;
 *   <li>every kernel has per-row loops over each selection form for the batches no dense loop
 *       takes, writing Boolean and validity outputs a word at a time through {@link RowOutput};
 *   <li>a structural kernel that writes through an output writer keeps per-row loops only.
 * </ul>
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
    // Declared before KERNELS, which its initializer reads.
    lookup.append("  private static final long[] NO_CONSTANTS = new long[0];\n\n");
    lookup.append(
        "  private static final Map<String, Function<long[], Kernel>> KERNELS = kernels();\n\n");
    lookup.append("  private static Map<String, Function<long[], Kernel>> kernels() {\n");
    lookup.append("    return Map.ofEntries(\n");
    Map<String, List<KernelDescriptor>> families = new LinkedHashMap<>();
    for (KernelDescriptor descriptor : descriptors) {
      families.computeIfAbsent(familyName(descriptor), family -> new ArrayList<>()).add(descriptor);
    }
    for (Map.Entry<String, List<KernelDescriptor>> family : families.entrySet()) {
      Files.writeString(
          directory.resolve(family.getKey() + ".java"),
          familySource(family.getKey(), family.getValue()),
          StandardCharsets.UTF_8);
    }
    for (int i = 0; i < descriptors.size(); i++) {
      KernelDescriptor descriptor = descriptors.get(i);
      String family = familyName(descriptor);
      int index = families.get(family).indexOf(descriptor);
      // A kernel without constants is shared; one with constants is built per evaluator.
      String factory =
          descriptor.constants().isEmpty()
              ? "shared(new " + family + "(" + index + ", NO_CONSTANTS))"
              : "constants -> new " + family + "(" + index + ", constants)";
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

  /**
   * The class of one operation family: the members of each descriptor, suffixed with {@code $} and
   * the descriptor's name, a {@code run} that dispatches once per batch on the descriptor's index,
   * and the decimal constants of the evaluator that built it.
   */
  private static String familySource(String family, List<KernelDescriptor> descriptors) {
    Set<String> imports = new java.util.TreeSet<>();
    imports.add("io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts");
    imports.add("io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm");
    imports.add("io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector");
    imports.add("io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity");
    imports.add("io.github.semyonsinchenko.ladybug4j.common.vector.VectorView");
    imports.add("io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink");
    imports.add("java.lang.foreign.MemorySegment");
    int constants = 0;
    List<String> filters = new ArrayList<>();
    for (int i = 0; i < descriptors.size(); i++) {
      KernelDescriptor descriptor = descriptors.get(i);
      if (descriptor.capability() == VectorCapability.STRUCTURAL) {
        for (String type : STRUCTURAL_TYPES) {
          imports.add("io.github.semyonsinchenko.ladybug4j.function.kernel." + type);
        }
      }
      for (String owner : owners(descriptor)) {
        imports.add("io.github.semyonsinchenko.ladybug4j.function.kernel." + owner);
      }
      if (descriptor.hasReciprocalDivisorOverload()) {
        imports.add("io.github.semyonsinchenko.ladybug4j.function.kernel.DivisorMagic");
      }
      if (vectorArithmetic(descriptor) >= 0) {
        imports.add("io.github.semyonsinchenko.ladybug4j.function.kernel.ArithmeticFlavor");
        imports.add("io.github.semyonsinchenko.ladybug4j.function.kernel.VectorArithmetic");
      }
      constants = Math.max(constants, descriptor.constants().size());
      if (writer(descriptor) == null && descriptor.outputType() == PhysicalTypeId.BOOL) {
        filters.add("case " + i);
      }
    }
    StringBuilder out = new StringBuilder();
    out.append("package ").append(PACKAGE).append(";\n\n");
    for (String imported : imports) {
      out.append("import ").append(imported).append(";\n");
    }
    out.append("\n/**\n * Generated batch kernels of ")
        .append(descriptors.getFirst().implementation())
        .append(". Do not edit.\n *\n * <ol start=\"0\">\n");
    for (KernelDescriptor descriptor : descriptors) {
      out.append(" *   <li>")
          .append(memberSuffix(descriptor))
          .append(": ")
          .append(descriptor.inputTypes())
          .append(" -> ")
          .append(descriptor.outputType())
          .append("; ")
          .append(loops(descriptor, writer(descriptor), dense(descriptor)))
          .append("\n");
    }
    out.append(" * </ol>\n */\n");
    out.append("final class ").append(family).append(" implements Kernel {\n\n");
    out.append("  /** The index of this kernel's descriptor in the list above. */\n");
    out.append("  private final int signature;\n");
    for (int i = 0; i < constants; i++) {
      out.append("  private final long constant").append(i).append(";\n");
    }
    out.append("\n  ").append(family).append("(int signature, long[] constants) {\n");
    out.append("    this.signature = signature;\n");
    for (int i = 0; i < constants; i++) {
      out.append("    this.constant")
          .append(i)
          .append(" = constants.length > ")
          .append(i)
          .append(" ? constants[")
          .append(i)
          .append("] : 0L;\n");
    }
    out.append("  }\n\n");
    if (!filters.isEmpty()) {
      out.append("  @Override\n");
      out.append("  public boolean filters() {\n");
      if (filters.size() == descriptors.size()) {
        out.append("    return true;\n");
      } else {
        out.append("    return switch (signature) {\n");
        out.append("      ")
            .append(String.join(", ", filters).replace(", case", ","))
            .append(" -> true;\n");
        out.append("      default -> false;\n");
        out.append("    };\n");
      }
      out.append("  }\n\n");
    }
    out.append("  @Override\n");
    out.append("  public int run(\n");
    out.append(RUN_PARAMETERS);
    out.append(" {\n");
    if (descriptors.size() == 1) {
      out.append("    return run")
          .append(memberSuffix(descriptors.getFirst()))
          .append(RUN_ARGUMENTS)
          .append(";\n");
    } else {
      // One dispatch per batch; the signature is a closed index fixed by the lookup table.
      out.append("    return switch (signature) {\n");
      for (int i = 0; i < descriptors.size(); i++) {
        out.append("      case ")
            .append(i)
            .append(" -> run")
            .append(memberSuffix(descriptors.get(i)))
            .append(RUN_ARGUMENTS)
            .append(";\n");
      }
      out.append(
          "      default -> throw new IllegalStateException(\"kernel signature \" + signature);\n");
      out.append("    };\n");
    }
    out.append("  }\n");
    for (KernelDescriptor descriptor : descriptors) {
      out.append('\n').append(kernelMembers(descriptor, memberSuffix(descriptor)));
    }
    out.append("}\n");
    return out.toString();
  }

  private static final String RUN_PARAMETERS =
      """
            Operand[] operands,
            SelectionVector selection,
            VectorView out,
            MemorySegment survivors,
            int mode,
            RowOutput rows,
            StructuralContext context,
            SourceRef source,
            ErrorSink errors$)\
      """;

  private static final String RUN_ARGUMENTS =
      "(operands, selection, out, survivors, mode, rows, context, source, errors$)";

  /** The suffix of one descriptor's members in its family class: {@code $} and its name. */
  private static String memberSuffix(KernelDescriptor descriptor) {
    String name = className(descriptor);
    return "$" + name.substring(0, name.length() - "Kernel".length());
  }

  /** The family class of {@code descriptor}: its implementation name followed by Kernels. */
  private static String familyName(KernelDescriptor descriptor) {
    StringBuilder name = new StringBuilder();
    for (String part : descriptor.implementation().name().split("_")) {
      name.append(Character.toUpperCase(part.charAt(0)))
          .append(part.substring(1).toLowerCase(java.util.Locale.ROOT));
    }
    return name.append("Kernels").toString();
  }

  /** The members of one descriptor's kernel, named with {@code suffix}, inside its family class. */
  private static String kernelMembers(KernelDescriptor descriptor, String suffix) {
    StringBuilder out = new StringBuilder();
    String writer = writer(descriptor);
    boolean dense = dense(descriptor);
    boolean booleanResult = writer == null && descriptor.outputType() == PhysicalTypeId.BOOL;
    int arity = descriptor.inputTypes().size();
    out.append("  // ")
        .append(descriptor.implementation())
        .append(descriptor.inputTypes())
        .append(" -> ")
        .append(descriptor.outputType())
        .append("\n\n");
    if (dense) {
      out.append(
          "  /** Whether dense loops may read every lane: the definition is total, or its failures"
              + " are checked once per word. */\n");
      out.append("  private static final boolean EVERY_LANE")
          .append(suffix)
          .append(" = ")
          .append(descriptor.total() || deferredCheck(descriptor))
          .append(";\n\n");
    }
    int constants = descriptor.constants().size();
    StringBuilder constantArguments = new StringBuilder();
    StringBuilder constantParameters = new StringBuilder();
    for (int i = 0; i < constants; i++) {
      constantArguments.append(", constant").append(i);
      constantParameters.append(",\n      long constant").append(i);
    }
    out.append("  private int run").append(suffix).append("(\n");
    out.append(RUN_PARAMETERS);
    out.append(" {\n");
    List<OperandLocal> locals = operandLocals(descriptor, false);
    if (writer != null) {
      writerLoops(out, constants, locals, writerBody(descriptor, writer));
      out.append("    return 0;\n");
      out.append("  }\n");
      return out.toString();
    }
    for (int i = 0; i < constants; i++) {
      out.append("    final long constant")
          .append(i)
          .append(" = this.constant")
          .append(i)
          .append(";\n");
    }
    if (dense) {
      denseDispatch(out, descriptor, constantArguments, suffix);
    }
    if (descriptor.hasReciprocalDivisorOverload()) {
      reciprocalDivisor(out, descriptor.inputTypes().get(1));
    }
    out.append("    rows.begin(mode, out, survivors, ").append(booleanResult).append(");\n");
    if (!booleanResult) {
      locals = operandLocals(descriptor, true);
    }
    hoist(out, locals);
    perRowLoops(out, valueBody(descriptor, booleanResult));
    out.append("    return rows.finish();\n");
    out.append("  }\n");
    if (dense) {
      for (boolean[] flatness : flatnesses(arity)) {
        out.append('\n');
        denseLoop(out, descriptor, flatness, constantParameters, suffix);
      }
    }
    return out.toString();
  }

  /**
   * The flat divisor's reciprocal for this batch, read once: zero, which makes the {@code ByMagic}
   * overload run the plain definition, for an unflat divisor or a batch of fewer than {@code
   * KernelLoops.RECIPROCAL_MIN_ROWS} selected rows.
   */
  private static void reciprocalDivisor(StringBuilder out, PhysicalTypeId divisorType) {
    out.append("    final Operand divisor$ = operands[1];\n");
    if (divisorType == PhysicalTypeId.INT128) {
      // Two little-endian words, low first; read only when the reciprocal is used.
      String row = "(((long) divisor$.base + divisor$.fixedRow) << 4)";
      String low = "divisor$.data.get(NativeLayouts.LE_LONG, " + row + ")";
      String high = "divisor$.data.get(NativeLayouts.LE_LONG, " + row + " + 8)";
      out.append("    final boolean reciprocal$ =\n");
      out.append(
          "        divisor$.flat && selection.selectedCount() >="
              + " KernelLoops.RECIPROCAL_MIN_ROWS;\n");
      out.append("    final long magic$ =\n");
      out.append("        reciprocal$ ? DivisorMagic.int128Reciprocal(")
          .append(low)
          .append(", ")
          .append(high)
          .append(") : 0L;\n");
      out.append("    final int shift$ =\n");
      out.append("        magic$ == 0L ? 0 : DivisorMagic.int128Shift(")
          .append(low)
          .append(", ")
          .append(high)
          .append(");\n");
      return;
    }
    String divisor = flatValue(divisorType, "divisor$");
    out.append("    final long magic$ =\n");
    out.append(
        "        divisor$.flat && selection.selectedCount() >= KernelLoops.RECIPROCAL_MIN_ROWS\n");
    out.append("            ? DivisorMagic.magic(").append(divisor).append(")\n");
    out.append("            : 0L;\n");
    out.append("    final int shift$ = magic$ == 0L ? 0 : DivisorMagic.shift(")
        .append(divisor)
        .append(");\n");
  }

  /**
   * Whether the kernel has dense loops: one or two operands and a result of the fixed-width and
   * Boolean physical types, without structural access, a null rule the dense loops apply word-wise,
   * and a definition that is total or costs one unit per row. A costlier fallible definition, such
   * as a decimal rescale or a floating-to-integer cast, spends its time in the definition rather
   * than the loop and runs only dense over unselected-free batches anyway, so it keeps the per-row
   * loops and the generated code stays within its size budget. Every other kernel runs only its
   * per-row loops.
   */
  private static boolean dense(KernelDescriptor descriptor) {
    if (!descriptor.total() && descriptor.costPerRow() > 1) {
      return false;
    }
    if (descriptor.capability() == VectorCapability.STRUCTURAL
        || descriptor.implementation().isVarLength()
        || descriptor.inputTypes().isEmpty()
        || descriptor.inputTypes().size() > 2
        || !denseType(descriptor.outputType())) {
      return false;
    }
    for (PhysicalTypeId type : descriptor.inputTypes()) {
      if (!denseType(type)) {
        return false;
      }
    }
    return switch (descriptor.nullRule()) {
      case PROPAGATE, THREE_VALUED_AND, THREE_VALUED_OR, NEVER_NULL_INPUT_SENSITIVE -> true;
      case NEVER_NULL, IGNORE_NULLS -> false;
    };
  }

  private static boolean denseType(PhysicalTypeId type) {
    return switch (type) {
      case BOOL, INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, DOUBLE, FLOAT -> true;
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
          false;
    };
  }

  /**
   * The operand flatness combinations with a dense loop: unflat operands, and an unflat left
   * operand against a flat right one, the shape of a column compared with or combined with a
   * constant. A flat left operand against an unflat right one is rare and runs the per-row loops,
   * which keeps the generated code within its size budget; all-flat operands make a flat result.
   */
  private static List<boolean[]> flatnesses(int arity) {
    if (arity == 1) {
      return List.of(new boolean[] {false});
    }
    return List.of(new boolean[] {false, false}, new boolean[] {false, true});
  }

  private static String flatnessName(boolean[] flatness) {
    StringBuilder name = new StringBuilder();
    for (boolean flat : flatness) {
      name.append(flat ? 'F' : 'U');
    }
    return name.toString();
  }

  /** The loops a kernel specializes, recorded in its Javadoc. */
  private static String loops(KernelDescriptor descriptor, String writer, boolean dense) {
    if (writer != null) {
      return "per-row loops for ALL, INDEXED and BITMASK selections, writing through "
          + writer.substring("context.".length());
    }
    StringBuilder loops = new StringBuilder();
    if (dense) {
      loops.append("dense word loops for operand flatness ");
      List<boolean[]> flatnesses = flatnesses(descriptor.inputTypes().size());
      for (int i = 0; i < flatnesses.size(); i++) {
        loops.append(i == 0 ? "" : ", ").append(flatnessName(flatnesses.get(i)));
      }
      loops
          .append(" over ")
          .append(
              descriptor.total()
                  ? "ALL and BITMASK selections (total definition)"
                  : deferredCheck(descriptor)
                      ? "ALL and BITMASK selections (fallible definition checked per word)"
                      : "ALL selections without nulls (fallible definition)")
          .append("; ");
    }
    return loops
        .append("per-row loops with word-at-a-time output for every other batch")
        .toString();
  }

  private static void denseDispatch(
      StringBuilder out,
      KernelDescriptor descriptor,
      StringBuilder constantArguments,
      String suffix) {
    int arity = descriptor.inputTypes().size();
    StringBuilder nulls = new StringBuilder();
    StringBuilder operands = new StringBuilder();
    for (int i = 0; i < arity; i++) {
      out.append("    final Operand o").append(i).append(" = operands[").append(i).append("];\n");
      nulls.append(i == 0 ? "" : " || ").append("o").append(i).append(".mayHaveNulls");
      operands.append("o").append(i).append(", ");
    }
    int booleanOperands = 0;
    for (int i = 0; i < arity; i++) {
      if (descriptor.inputTypes().get(i) == PhysicalTypeId.BOOL) {
        booleanOperands |= 1 << i;
      }
    }
    // Every dense loop reads the first operand unflat.
    out.append("    if (!o0.flat\n        && KernelLoops.dense(selection, EVERY_LANE")
        .append(suffix)
        .append(", ")
        .append(nulls)
        .append(", out)\n        && KernelLoops.wordsReadable(operands, ")
        .append(booleanOperands)
        .append(", selection, out, ")
        .append(descriptor.outputType() == PhysicalTypeId.BOOL)
        .append(")) {\n");
    String arguments =
        "("
            + operands
            + "selection, mode, out, survivors, source, errors$"
            + constantArguments
            + ");\n";
    List<boolean[]> flatnesses = flatnesses(arity);
    for (int f = flatnesses.size() - 1; f >= 0; f--) {
      boolean[] flatness = flatnesses.get(f);
      String condition = null;
      for (int i = 0; i < arity; i++) {
        if (flatness[i]) {
          condition = "o" + i + ".flat";
        }
      }
      if (condition == null) {
        out.append("      return dense")
            .append(flatnessName(flatness))
            .append(suffix)
            .append(arguments);
      } else {
        out.append("      if (").append(condition).append(") {\n");
        out.append("        return dense")
            .append(flatnessName(flatness))
            .append(suffix)
            .append(arguments);
        out.append("      }\n");
      }
    }
    out.append("    }\n");
  }

  /** The value of a flat operand at its single row. */
  private static String flatValue(PhysicalTypeId type, String operand) {
    String row = "((long) " + operand + ".base + " + operand + ".fixedRow)";
    if (type == PhysicalTypeId.BOOL) {
      return "Validity.isValid(" + operand + ".data, " + row + ")";
    }
    return operand
        + ".data.get("
        + layout(type)
        + ", "
        + row
        + (shift(type) == 0 ? "" : " << " + shift(type))
        + ")";
  }

  /**
   * One dense loop: words of 64 result positions in an outer loop, the word's lanes in a counted
   * inner loop that reads unflat fixed-width operands at {@code base + (position << k)}, Boolean
   * operands and validity from one word per operand, and flat operands from final parameters.
   * Boolean results and validity are built in a register and stored once per word.
   */
  private static void denseLoop(
      StringBuilder out,
      KernelDescriptor descriptor,
      boolean[] flatness,
      StringBuilder constantParameters,
      String suffix) {
    int arity = descriptor.inputTypes().size();
    PhysicalTypeId output = descriptor.outputType();
    boolean booleanResult = output == PhysicalTypeId.BOOL;
    boolean propagate = descriptor.nullRule() == NullRule.PROPAGATE;
    out.append("  private static int dense")
        .append(flatnessName(flatness))
        .append(suffix)
        .append("(\n");
    for (int i = 0; i < arity; i++) {
      out.append("      Operand o").append(i).append(",\n");
    }
    out.append("      SelectionVector selection,\n");
    out.append("      int mode,\n");
    out.append("      VectorView out,\n");
    out.append("      MemorySegment survivors,\n");
    out.append("      SourceRef source,\n");
    out.append("      ErrorSink errors$").append(constantParameters).append(") {\n");
    out.append("    final int from = KernelLoops.denseFrom(selection);\n");
    out.append("    final int to = KernelLoops.denseTo(selection);\n");
    out.append("    final MemorySegment words = KernelLoops.selectedWords(selection);\n");
    for (int i = 0; i < arity; i++) {
      PhysicalTypeId type = descriptor.inputTypes().get(i);
      String o = "o" + i;
      if (flatness[i]) {
        out.append("    final ")
            .append(javaType(type))
            .append(" x")
            .append(i)
            .append(" = ")
            .append(flatValue(type, o))
            .append(";\n");
        out.append("    final boolean v")
            .append(i)
            .append(" = !")
            .append(o)
            .append(".isNull(")
            .append(o)
            .append(".fixedRow);\n");
      } else {
        out.append("    final MemorySegment d")
            .append(i)
            .append(" = ")
            .append(o)
            .append(".data;\n");
        out.append("    final long b").append(i).append(" = ").append(o).append(".base;\n");
        out.append("    final MemorySegment n")
            .append(i)
            .append(" = ")
            .append(o)
            .append(".validity;\n");
        out.append("    final boolean m")
            .append(i)
            .append(" = ")
            .append(o)
            .append(".mayHaveNulls;\n");
      }
    }
    out.append("    if (to <= from) {\n");
    out.append("      return 0;\n");
    out.append("    }\n");
    boolean reciprocal = descriptor.hasReciprocalDivisorOverload() && flatness[1];
    if (reciprocal) {
      // The flat divisor's reciprocal for this batch; zero runs the plain definition.
      out.append("    final long magic$ =\n");
      out.append("        selection.selectedCount() >= KernelLoops.RECIPROCAL_MIN_ROWS\n");
      out.append("            ? DivisorMagic.magic(x1)\n");
      out.append("            : 0L;\n");
      out.append("    final int shift$ = magic$ == 0L ? 0 : DivisorMagic.shift(x1);\n");
    }
    out.append("    final boolean result$ = mode == KernelLoops.RESULT;\n");
    out.append("    final MemorySegment values$ = result$ ? out.data() : null;\n");
    out.append("    final MemorySegment validity$ = result$ ? out.validity() : null;\n");
    for (int i = 0; i < arity; i++) {
      PhysicalTypeId type = descriptor.inputTypes().get(i);
      if (!flatness[i] && type != PhysicalTypeId.BOOL) {
        out.append("    final long at")
            .append(i)
            .append(" = b")
            .append(i)
            .append(shift(type) == 0 ? "" : " << " + shift(type))
            .append(";\n");
      }
      if (flatness[i] && propagate) {
        out.append("    final long f").append(i).append(" = v").append(i).append(" ? -1L : 0L;\n");
      }
    }
    out.append("    int kept$ = 0;\n");
    out.append("    long nulls$ = 0L;\n");
    out.append("    final int last$ = (to - 1) >>> 6;\n");
    out.append("    for (int w = from >>> 6; w <= last$; w++) {\n");
    out.append("      final int lo = Math.max(from, w << 6);\n");
    out.append("      final int hi = Math.min(to, (w << 6) + 64);\n");
    out.append(
        "      final long selected$ = KernelLoops.selected(words, w, KernelLoops.lanes(lo,"
            + " hi));\n");
    out.append("      if (selected$ == 0L) {\n");
    out.append("        continue;\n");
    out.append("      }\n");
    StringBuilder validWord = new StringBuilder();
    for (int i = 0; i < arity; i++) {
      PhysicalTypeId type = descriptor.inputTypes().get(i);
      if (flatness[i]) {
        validWord.append(validWord.isEmpty() ? "" : " & ").append("f").append(i);
        continue;
      }
      out.append("      final long w")
          .append(i)
          .append(" = KernelLoops.validityWord(n")
          .append(i)
          .append(", b")
          .append(i)
          .append(", m")
          .append(i)
          .append(", w);\n");
      if (type == PhysicalTypeId.BOOL) {
        out.append("      final long e")
            .append(i)
            .append(" = KernelLoops.word(d")
            .append(i)
            .append(", b")
            .append(i)
            .append(", w);\n");
      }
      validWord.append(validWord.isEmpty() ? "" : " & ").append("w").append(i);
    }
    if (propagate) {
      out.append("      final long valid$ = ").append(validWord).append(";\n");
    } else {
      out.append("      long valid$ = 0L;\n");
    }
    out.append("      long bits$ = 0L;\n");
    boolean deferred = deferredCheck(descriptor);
    int vectorOp = vectorArithmetic(descriptor);
    boolean vector = vectorOp >= 0 && !flatness[0] && !flatness[1] && !reciprocal;
    if (vector) {
      vectorWord(out, vectorOp);
    }
    out.append("      for (int position = lo; position < hi; position++) {\n");
    out.append(
        lane(
            descriptor,
            flatness,
            reciprocal,
            "        ",
            deferred ? KernelEmitter.DEFERRED_CHECK : failureHandler()));
    if (booleanResult) {
      out.append("        bits$ |= (result ? 1L : 0L) << position;\n");
    } else {
      out.append("        values$.set(")
          .append(layout(output))
          .append(", (long) position")
          .append(shift(output) == 0 ? "" : " << " + shift(output))
          .append(", result);\n");
    }
    if (!propagate) {
      out.append("        valid$ |= (valid ? 1L : 0L) << position;\n");
    }
    out.append("      }\n");
    if (vector) {
      out.append("      }\n");
    }
    if (deferred) {
      // A failure recorded in this word may come from an unselected or null lane: re-run the
      // selected valid lanes in position order, which raises the error the per-row loop raises.
      out.append("      if (errors$.takeFailure()) {\n");
      out.append("        long failing$ = selected$ & valid$;\n");
      out.append("        while (failing$ != 0L) {\n");
      out.append(
          "          final int position = (w << 6) + Long.numberOfTrailingZeros(failing$);\n");
      out.append("          failing$ &= failing$ - 1;\n");
      out.append(lane(descriptor, flatness, reciprocal, "          ", failureHandler()));
      out.append("        }\n");
      out.append("      }\n");
    }
    out.append("      nulls$ |= selected$ & ~valid$;\n");
    out.append("      kept$ =\n");
    out.append("          KernelLoops.finishWord(\n");
    out.append("              mode,\n");
    out.append("              kept$,\n");
    out.append("              w,\n");
    out.append("              lo,\n");
    out.append("              hi,\n");
    out.append("              selected$,\n");
    out.append("              bits$,\n");
    out.append("              valid$,\n");
    out.append("              ").append(booleanResult ? "values$" : "null").append(",\n");
    out.append("              validity$,\n");
    out.append("              survivors);\n");
    out.append("    }\n");
    out.append("    if (result$ && nulls$ != 0L) {\n");
    out.append("      out.declareMayHaveNulls();\n");
    out.append("    }\n");
    out.append("    return kept$;\n");
    out.append("  }\n\n");
  }

  /**
   * Opens the vector flavor of a whole word for {@link #vectorArithmetic} kernels: when the flavor
   * is enabled ({@code ArithmeticFlavor.VECTOR}, false without the Vector API module, so the kernel
   * never loads {@code VectorArithmetic} there) and the word's 64 rows lie inside the batch, {@code
   * VectorArithmetic} computes every lane and an overflow lane records one failure, which the
   * word's deferred re-run turns into the per-row error; otherwise the scalar lane loop that
   * follows (closed by the caller) runs.
   */
  private static void vectorWord(StringBuilder out, int vectorOp) {
    String op =
        switch (vectorOp % DOUBLE_OPS) {
          case 0 -> "VectorArithmetic.ADD";
          case 1 -> "VectorArithmetic.SUBTRACT";
          default -> "VectorArithmetic.MULTIPLY";
        };
    String segments =
        "d0, at0 + ((long) lo << 3), d1, at1 + ((long) lo << 3), values$, (long) lo << 3";
    String operands = segments + ", " + op;
    out.append("      if (ArithmeticFlavor.VECTOR && hi - lo == 64) {\n");
    if (vectorOp >= DOUBLE_OPS) {
      String method =
          switch (vectorOp - DOUBLE_OPS) {
            case 0 -> "addDoubleWord";
            case 1 -> "subtractDoubleWord";
            default -> "multiplyDoubleWord";
          };
      out.append("        VectorArithmetic.")
          .append(method)
          .append("(")
          .append(segments)
          .append(");\n");
    } else {
      out.append("        if (VectorArithmetic.int64Word(").append(operands).append(") != 0L) {\n");
      out.append("          errors$.fail();\n");
      out.append("        }\n");
    }
    out.append("      } else {\n");
  }

  /** Added to a {@code VectorArithmetic} operation code for {@code DOUBLE} kernels. */
  private static final int DOUBLE_OPS = 3;

  /**
   * The {@code VectorArithmetic} operation code of a kernel with a vector flavor, or {@code -1}:
   * {@code +}, {@code -} and {@code *} of two {@code INT64} columns (throw-free fallible
   * definitions checked once per word) or of two {@code DOUBLE} columns (total definitions; codes
   * offset by {@link #DOUBLE_OPS}), with the propagating null rule.
   */
  private static int vectorArithmetic(KernelDescriptor descriptor) {
    if (!descriptor.definition().owner().equals("ArithmeticDefinitions")
        || descriptor.inputTypes().size() != 2
        || !descriptor.constants().isEmpty()
        || descriptor.nullRule() != NullRule.PROPAGATE) {
      return -1;
    }
    PhysicalTypeId type = descriptor.outputType();
    if (descriptor.inputTypes().get(0) != type || descriptor.inputTypes().get(1) != type) {
      return -1;
    }
    String method = descriptor.definition().method();
    if (type == PhysicalTypeId.INT64 && deferredCheck(descriptor)) {
      return switch (method) {
        case "add" -> 0;
        case "subtract" -> 1;
        case "multiply" -> 2;
        default -> -1;
      };
    }
    if (type == PhysicalTypeId.DOUBLE && descriptor.total()) {
      return switch (method) {
        case "addDouble" -> DOUBLE_OPS;
        case "subtractDouble" -> DOUBLE_OPS + 1;
        case "multiplyDouble" -> DOUBLE_OPS + 2;
        default -> -1;
      };
    }
    return -1;
  }

  /**
   * Whether a dense loop over a fallible kernel checks its error sink once per word rather than
   * after every lane: the propagating null rule and throw-free bodies, so the loop may evaluate the
   * definition on unselected and null lanes and discard their failures.
   */
  private static boolean deferredCheck(KernelDescriptor descriptor) {
    return !descriptor.total()
        && descriptor.throwFree()
        && descriptor.nullRule() == NullRule.PROPAGATE;
  }

  /**
   * One lane of a dense loop at {@code position}: reads the unflat operands, declares {@code
   * result} and {@code valid}, and evaluates the definition, handling a failure with {@code
   * onFailure}.
   */
  private static String lane(
      KernelDescriptor descriptor,
      boolean[] flatness,
      boolean reciprocal,
      String indent,
      KernelEmitter.FailureHandler onFailure) {
    StringBuilder out = new StringBuilder();
    int arity = descriptor.inputTypes().size();
    boolean propagate = descriptor.nullRule() == NullRule.PROPAGATE;
    List<String> arguments = new ArrayList<>();
    List<String> validities = new ArrayList<>();
    for (int i = 0; i < arity; i++) {
      PhysicalTypeId type = descriptor.inputTypes().get(i);
      if (flatness[i]) {
        arguments.add("x" + i);
        validities.add(propagate ? "true" : "v" + i);
        continue;
      }
      if (type == PhysicalTypeId.BOOL) {
        out.append(indent)
            .append("final boolean p")
            .append(i)
            .append(" = ((e")
            .append(i)
            .append(" >>> position) & 1L) != 0;\n");
      } else {
        out.append(indent)
            .append("final ")
            .append(javaType(type))
            .append(" p")
            .append(i)
            .append(" = d")
            .append(i)
            .append(".get(")
            .append(layout(type))
            .append(", at")
            .append(i)
            .append(" + ((long) position")
            .append(shift(type) == 0 ? "" : " << " + shift(type))
            .append("));\n");
      }
      arguments.add("p" + i);
      validities.add(propagate ? "true" : "((w" + i + " >>> position) & 1L) != 0");
    }
    for (int i = 0; i < descriptor.constants().size(); i++) {
      arguments.add("constant" + i);
    }
    if (descriptor.nullRule() == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
      arguments.clear();
      arguments.addAll(validities);
    }
    KernelDescriptor rendered = descriptor;
    if (reciprocal) {
      arguments.add("magic$");
      arguments.add("shift$");
      rendered = descriptor.reciprocalDivisorOverload();
    }
    String resultType = resultType(descriptor.outputType());
    out.append(indent)
        .append(resultType)
        .append(" result = ")
        .append(defaultValue(resultType))
        .append(";\n");
    out.append(indent).append("boolean valid = false;\n");
    out.append(
        KernelEmitter.render(
            rendered, arguments, validities, "result", "valid", "errors$", indent, onFailure));
    return out.toString();
  }

  /**
   * The per-row loops over each selection form; {@code statement}, a block, handles one position.
   * The block is emitted into each loop rather than called, so the loop's operand locals reach it
   * without a call: a per-row method taking them as parameters is too large to inline once C2 has
   * compiled it on its own (measured 1.3x slower on an INDEXED Kleene AND).
   */
  private static void perRowLoops(StringBuilder out, String statement) {
    out.append("    switch (selection.form()) {\n");
    out.append("      case ALL -> {\n");
    out.append("        final int end = selection.start() + selection.count();\n");
    out.append("        for (int position = selection.start(); position < end; position++) {\n");
    out.append("          ").append(indented(statement, "        ")).append('\n');
    out.append("        }\n");
    out.append("      }\n");
    out.append("      case INDEXED -> {\n");
    out.append("        final MemorySegment positions = selection.positionsSegment();\n");
    out.append("        final int count = (int) selection.selectedCount();\n");
    out.append("        for (int i = 0; i < count; i++) {\n");
    out.append(
        "          final int position = positions.get(NativeLayouts.LE_INT, (long) i << 2);\n");
    out.append("          ").append(indented(statement, "        ")).append('\n');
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
    out.append("            ").append(indented(statement, "          ")).append('\n');
    out.append("          }\n");
    out.append("        }\n");
    out.append("      }\n");
    out.append("    }\n");
  }

  /**
   * {@code block}, whose inner lines are indented by four and whose closing brace by two, with
   * {@code extra} prepended to every line after the first.
   */
  private static String indented(String block, String extra) {
    return block.replace("\n", "\n" + extra);
  }

  private static void writerLoops(
      StringBuilder out, int constants, List<OperandLocal> locals, String statement) {
    for (int i = 0; i < constants; i++) {
      out.append("    final long constant")
          .append(i)
          .append(" = this.constant")
          .append(i)
          .append(";\n");
    }
    hoist(out, locals);
    perRowLoops(out, statement);
  }

  /**
   * One final local of the per-row loops, read from the operands or the output once per batch
   * before the loops: the per-row blocks never reload an operand's or the view's mutable fields per
   * value.
   */
  private record OperandLocal(String type, String name, String value) {}

  /**
   * The per-batch locals the per-row blocks read: per operand its flatness and flat row, its
   * validity segment, base, and may-have-nulls flag, and the components its type reads (values,
   * UTF-8 offsets, internal-ID components); the output's values segment and base when the block
   * writes a fixed-width result. The run method's own parameters (the operands for a structural
   * kernel's accesses, the context, source, and error sink) are listed but need no local.
   */
  private static List<OperandLocal> operandLocals(KernelDescriptor descriptor, boolean writes) {
    List<OperandLocal> locals = new ArrayList<>();
    boolean structural = descriptor.capability() == VectorCapability.STRUCTURAL;
    if (!descriptor.implementation().isVarLength()) {
      for (int i = 0; i < descriptor.inputTypes().size(); i++) {
        String operand = "operands[" + i + "]";
        PhysicalTypeId type = descriptor.inputTypes().get(i);
        locals.add(new OperandLocal("boolean", "flat" + i, operand + ".flat"));
        locals.add(new OperandLocal("int", "fixed" + i, operand + ".fixedRow"));
        locals.add(new OperandLocal("MemorySegment", "nulls" + i, operand + ".validity"));
        locals.add(new OperandLocal("long", "base" + i, operand + ".base"));
        locals.add(new OperandLocal("boolean", "mayNull" + i, operand + ".mayHaveNulls"));
        if (structural && structuralOperand(type)) {
          continue;
        }
        switch (type) {
          case INTERNAL_ID -> {
            locals.add(new OperandLocal("MemorySegment", "tableIds" + i, operand + ".tableIds"));
            locals.add(new OperandLocal("MemorySegment", "idOffsets" + i, operand + ".idOffsets"));
          }
          case STRING -> {
            locals.add(new OperandLocal("MemorySegment", "data" + i, operand + ".data"));
            locals.add(new OperandLocal("MemorySegment", "offsets" + i, operand + ".offsets"));
          }
          case ANY -> {}
          default -> locals.add(new OperandLocal("MemorySegment", "data" + i, operand + ".data"));
        }
      }
    }
    if (structural) {
      locals.add(new OperandLocal("Operand[]", "operands", "operands"));
    }
    if (writes) {
      locals.add(new OperandLocal("MemorySegment", "values$", "out.data()"));
      locals.add(new OperandLocal("long", "outBase$", "out.base()"));
    }
    locals.add(new OperandLocal("StructuralContext", "context", "context"));
    locals.add(new OperandLocal("SourceRef", "source", "source"));
    locals.add(new OperandLocal("ErrorSink", "errors$", "errors$"));
    return locals;
  }

  /** Declares the per-batch locals that are not already the run method's parameters. */
  private static void hoist(StringBuilder out, List<OperandLocal> locals) {
    for (OperandLocal local : locals) {
      if (!local.name().equals(local.value())) {
        out.append("    final ")
            .append(local.type())
            .append(' ')
            .append(local.name())
            .append(" = ")
            .append(local.value())
            .append(";\n");
      }
    }
  }

  /**
   * The definition parameter that receives the structural output writer, or {@code null} for a
   * kernel whose result the evaluator's output vector receives.
   */
  private static String writer(KernelDescriptor descriptor) {
    if (descriptor.capability() != VectorCapability.STRUCTURAL) {
      return null;
    }
    KernelBody body = structuralBody(descriptor);
    for (String type : body.parameterTypes()) {
      if (type.endsWith("Writer")) {
        return contextArgument(type, descriptor);
      }
    }
    return null;
  }

  /** The per-row reads of every operand and the definition's arguments and validities. */
  private static void rowArguments(
      StringBuilder out,
      KernelDescriptor descriptor,
      List<String> arguments,
      List<String> validities) {
    boolean structural = descriptor.capability() == VectorCapability.STRUCTURAL;
    boolean varLength = descriptor.implementation().isVarLength();
    int operands = descriptor.inputTypes().size();
    // The input-sensitive rule passes only validities, so it reads no value.
    boolean readsValues = descriptor.nullRule() != NullRule.NEVER_NULL_INPUT_SENSITIVE;
    for (int i = 0; i < operands && !varLength; i++) {
      out.append("    final int row")
          .append(i)
          .append(" = flat")
          .append(i)
          .append(" ? fixed")
          .append(i)
          .append(" : position;\n");
      String validity =
          "(!mayNull" + i + " || Validity.isValid(nulls" + i + ", base" + i + " + row" + i + "))";
      PhysicalTypeId type = descriptor.inputTypes().get(i);
      if (structural && structuralOperand(type)) {
        arguments.add("operands[" + i + "].access");
        arguments.add("row" + i);
      } else if (type == PhysicalTypeId.STRING && readsValues) {
        // One read of both offsets per value; under the propagating rule only a valid row's.
        if (descriptor.nullRule() == NullRule.PROPAGATE) {
          out.append("    final boolean valid").append(i).append(" = ").append(validity);
          out.append(";\n");
          validity = "valid" + i;
        }
        out.append("    final long range")
            .append(i)
            .append(" = ")
            .append(descriptor.nullRule() == NullRule.PROPAGATE ? validity + "\n        ? " : "")
            .append("Operand.utf8Range(data")
            .append(i)
            .append(", offsets")
            .append(i)
            .append(", base")
            .append(i)
            .append(", row")
            .append(i)
            .append(")")
            .append(descriptor.nullRule() == NullRule.PROPAGATE ? "\n        : 0L" : "")
            .append(";\n");
        valueArguments(type, i, arguments);
      } else {
        valueArguments(type, i, arguments);
      }
      validities.add(validity);
    }
    if (varLength) {
      // A variable-arity kernel reads every argument, nulls included, through its arguments.
      validities.add("true");
    }
    for (int i = 0; i < descriptor.constants().size(); i++) {
      arguments.add("constant" + i);
    }
    if (descriptor.nullRule() == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
      // The null-sensitive rule passes the inputs' validity to the definition.
      arguments.clear();
      arguments.addAll(validities);
    }
    if (structural) {
      KernelBody body = structuralBody(descriptor);
      int parameters = body.parameterTypes().size() - (body.fallible() ? 1 : 0);
      for (int p = arguments.size(); p < parameters; p++) {
        arguments.add(contextArgument(body.parameterTypes().get(p), descriptor));
      }
    }
  }

  /** The per-row block of a structural kernel that writes through an output writer. */
  private static String writerBody(KernelDescriptor descriptor, String writer) {
    StringBuilder out = new StringBuilder();
    out.append("{\n");
    List<String> arguments = new ArrayList<>();
    List<String> validities = new ArrayList<>();
    rowArguments(out, descriptor, arguments, validities);
    out.append("    boolean result = false;\n");
    out.append("    boolean valid = false;\n");
    out.append(
        KernelEmitter.render(
            descriptor,
            arguments,
            validities,
            "result",
            "valid",
            "errors$",
            "    ",
            failureHandler()));
    // The definition wrote a valid value itself; only a null remains to be written.
    out.append("    if (!(valid && result)) {\n");
    out.append("      ").append(writer).append(".setNull(position);\n");
    out.append("    }\n");
    out.append("  }");
    return out.toString();
  }

  /**
   * The per-row block of a value kernel: writes a valid fixed-width value itself, and reports the
   * row to {@link RowOutput}: a Boolean result's valid and value bits, or a fixed-width result's
   * null, since the output starts all valid.
   */
  private static String valueBody(KernelDescriptor descriptor, boolean booleanResult) {
    StringBuilder out = new StringBuilder();
    out.append("{\n");
    List<String> arguments = new ArrayList<>();
    List<String> validities = new ArrayList<>();
    rowArguments(out, descriptor, arguments, validities);
    KernelDescriptor rendered = descriptor;
    if (descriptor.hasReciprocalDivisorOverload()) {
      arguments.add("magic$");
      arguments.add("shift$");
      rendered = descriptor.reciprocalDivisorOverload();
    }
    if (descriptor.wideOutput()) {
      out.append("    long resultLow = 0L;\n");
      out.append("    long resultHigh = 0L;\n");
    } else {
      String resultType = resultType(descriptor.outputType());
      out.append("    ")
          .append(resultType)
          .append(" result = ")
          .append(defaultValue(resultType))
          .append(";\n");
    }
    out.append("    boolean valid = false;\n");
    out.append(
        KernelEmitter.render(
            rendered,
            arguments,
            validities,
            "result",
            "valid",
            "errors$",
            "    ",
            failureHandler()));
    if (booleanResult) {
      out.append("    rows.add(position, (valid ? 1 : 0) | (result ? 2 : 0));\n");
    } else {
      out.append("    if (valid) {\n");
      out.append("      ").append(write(descriptor.outputType())).append('\n');
      out.append("    } else {\n");
      out.append("      rows.addNull(position);\n");
      out.append("    }\n");
    }
    out.append("  }");
    return out.toString();
  }

  /** A structural definition's body; a two-word result reads the parameters of its low word. */
  private static KernelBody structuralBody(KernelDescriptor descriptor) {
    String suffix = descriptor.wideOutput() ? "Low" : "";
    return KernelBodies.body(
        descriptor.definition().owner(), descriptor.definition().method() + suffix);
  }

  /** The borrowed structural types a structural definition takes, imported by its kernel. */
  private static final List<String> STRUCTURAL_TYPES =
      List.of(
          "ArgumentAccess",
          "DistanceScratch",
          "ListWriter",
          "NestedComparator",
          "PathWriter",
          "PatternCache",
          "RegexCache",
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
      case "PatternCache" -> "context.patterns";
      case "RegexCache" -> "context.regexes";
      case "DistanceScratch" -> "context.distances";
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

  /**
   * The definition arguments of value operand {@code operand} at {@code row<operand>}, read from
   * the per-batch locals; a string's range local holds its start and length.
   */
  private static void valueArguments(PhysicalTypeId type, int operand, List<String> arguments) {
    String at = "data" + operand;
    String row = "(base" + operand + " + row" + operand + ")";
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
        arguments.add("range" + operand + " & 0xFFFFFFFFL");
        arguments.add("(int) (range" + operand + " >>> 32)");
      }
      case INTERNAL_ID -> {
        arguments.add("tableIds" + operand + ".get(NativeLayouts.LE_LONG, " + row + " << 3)");
        arguments.add("idOffsets" + operand + ".get(NativeLayouts.LE_LONG, " + row + " << 3)");
      }
      case INT128, UINT128, INTERVAL -> {
        // Two little-endian words, low first.
        arguments.add(at + ".get(NativeLayouts.LE_LONG, " + row + " << 4)");
        arguments.add(at + ".get(NativeLayouts.LE_LONG, (" + row + " << 4) + 8)");
      }
      case ANY -> {}
      case ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, JSON, LIST, ARRAY, STRUCT, POINTER ->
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
    if (descriptor.definition().owner().equals("DecimalDefinitions")
        || descriptor.definition().owner().equals("TextCastDefinitions")) {
      // Decimal kernels, and the casts of STRING to decimals, share inputs and differ in their
      // result width.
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
      case INTERVAL -> "Interval";
      case ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, JSON, POINTER ->
          throw new IllegalArgumentException("no interpreter kernel type name for " + type);
    };
  }

  private static Set<String> owners(KernelDescriptor descriptor) {
    Set<String> owners = new LinkedHashSet<>();
    KernelMethod definition = descriptor.definition();
    owners.add(definition.owner());
    return owners;
  }

  /** The Java primitive a definition takes for a dense operand type. */
  private static String javaType(PhysicalTypeId type) {
    return type == PhysicalTypeId.BOOL ? "boolean" : resultType(type);
  }

  /** The little-endian layout of a fixed-width dense type. */
  private static String layout(PhysicalTypeId type) {
    return switch (type) {
      case INT64, UINT64 -> "NativeLayouts.LE_LONG";
      case INT32, UINT32 -> "NativeLayouts.LE_INT";
      case INT16, UINT16 -> "NativeLayouts.LE_SHORT";
      case INT8, UINT8 -> "java.lang.foreign.ValueLayout.JAVA_BYTE";
      case DOUBLE -> "NativeLayouts.LE_DOUBLE";
      case FLOAT -> "NativeLayouts.LE_FLOAT";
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
          throw new IllegalArgumentException("no fixed-width layout for " + type);
    };
  }

  /** The base-two logarithm of a fixed-width dense type's byte width. */
  private static int shift(PhysicalTypeId type) {
    return switch (type) {
      case INT64, UINT64, DOUBLE -> 3;
      case INT32, UINT32, FLOAT -> 2;
      case INT16, UINT16 -> 1;
      case INT8, UINT8 -> 0;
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
          throw new IllegalArgumentException("no fixed width for " + type);
    };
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

  /** The store of a valid fixed-width result through the per-batch output locals. */
  private static String write(PhysicalTypeId type) {
    String row = "(outBase$ + position)";
    return switch (type) {
      case INT32, UINT32, INT64, UINT64, INT16, UINT16, INT8, UINT8, DOUBLE, FLOAT ->
          "values$.set("
              + layout(type)
              + ", "
              + row
              + (shift(type) == 0 ? "" : " << " + shift(type))
              + ", result);";
      case INT128, UINT128, INTERVAL ->
          "values$.set(NativeLayouts.LE_LONG, "
              + row
              + " << 4, resultLow);\n      values$.set(NativeLayouts.LE_LONG, ("
              + row
              + " << 4) + 8, resultHigh);";
      case BOOL,
          ANY,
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
