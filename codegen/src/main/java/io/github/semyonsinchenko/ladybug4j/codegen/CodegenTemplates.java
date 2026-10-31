package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The trusted templates and renderer of generated stages (design D6). Source is produced only from
 * a validated {@link StageIR}, its {@link Partition}, and the species policy; it is parameterized
 * by node kinds, physical types, slot and frame indices, and local-variable numbers only. No
 * literal value, identifier, query text, or path ever enters the source: values are read from the
 * stage's {@code StageConstants} slots at run time.
 *
 * <p>Shape: one private method per run. A block or island loops over its row domain 64 rows per
 * word, skipping words whose working mask is empty. Boolean values and validity flow as {@code
 * long} words: {@code AND} and {@code IS_NOT_NULL} are word formulas, and lane comparisons pack
 * their Vector API masks into words with {@code toLong}. On the dense path a lane comparison loads
 * full vectors and one in-range tail per domain; on the scalar selected path, and in islands, nodes
 * run per selected row in ascending order. A filter ANDs its valid-and-true word into the working
 * mask and counts the survivors; a run's filters are checked for an empty selection when the run
 * ends.
 */
final class CodegenTemplates {

  /** The template ABI version; part of every cache key. */
  static final int ABI_VERSION = 3;

  static final String PACKAGE = "io.github.semyonsinchenko.ladybug4j.codegen.generated";

  private final StageIR ir;
  private final Partition partition;
  private final SpeciesPolicy policy;
  private final List<Capabilities.Classification> classes;
  private final List<Integer> stringNodes;
  private boolean usesLongs;
  private boolean usesInts;

  private CodegenTemplates(
      StageIR ir,
      Partition partition,
      List<Capabilities.Classification> classes,
      SpeciesPolicy policy) {
    this.ir = ir;
    this.partition = partition;
    this.classes = classes;
    this.policy = policy;
    this.stringNodes = stringTemplateNodes(ir);
  }

  /** Renders the source of class {@code simpleName} in {@link #PACKAGE}. */
  static String render(
      StageIR ir,
      Partition partition,
      List<Capabilities.Classification> classes,
      SpeciesPolicy policy,
      String simpleName) {
    return new CodegenTemplates(ir, partition, classes, policy).source(simpleName);
  }

  /**
   * The nodes that take a per-batch string path decision: equality, inequality, or containment of
   * an unflat column against a string literal. Frame string index {@code k} is element {@code k}.
   */
  static List<Integer> stringTemplateNodes(StageIR ir) {
    List<Integer> nodes = new ArrayList<>();
    for (StageIR.Node node : ir.nodes()) {
      if (node.op() != StageIR.Op.CALL || node.domain() == StageIR.FLAT) {
        continue;
      }
      ScalarImplementation implementation = node.kernel().implementation();
      boolean template =
          implementation == ScalarImplementation.CONTAINS
              || (node.kernel().inputTypes().getFirst() == PhysicalTypeId.STRING
                  && (implementation == ScalarImplementation.EQUALS
                      || implementation == ScalarImplementation.NOT_EQUALS));
      if (!template) {
        continue;
      }
      StageIR.Node left = ir.nodes().get(node.inputs().get(0));
      StageIR.Node right = ir.nodes().get(node.inputs().get(1));
      boolean literalRight = left.domain() != StageIR.FLAT && right.op() == StageIR.Op.LITERAL;
      boolean literalLeft =
          implementation != ScalarImplementation.CONTAINS
              && right.domain() != StageIR.FLAT
              && left.op() == StageIR.Op.LITERAL;
      if (literalRight || literalLeft) {
        nodes.add(node.id());
      }
    }
    return List.copyOf(nodes);
  }

  private String source(String simpleName) {
    List<String> methods = new ArrayList<>();
    for (Partition.Run run : partition.runs()) {
      methods.add(new RunWriter(run).write());
    }
    StringBuilder out = new StringBuilder();
    out.append("package ").append(PACKAGE).append(";\n\n");
    out.append("import java.lang.foreign.MemorySegment;\n");
    out.append("import jdk.incubator.vector.IntVector;\n");
    out.append("import jdk.incubator.vector.LongVector;\n");
    out.append("import jdk.incubator.vector.VectorMask;\n");
    out.append("import jdk.incubator.vector.VectorOperators;\n");
    out.append("import jdk.incubator.vector.VectorSpecies;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.CompiledStage;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.runtime.DateOps;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StringOps;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorOps;\n\n");
    out.append("public final class ").append(simpleName).append(" implements CompiledStage {\n");
    if (usesLongs) {
      out.append("  private static final VectorSpecies LONGS = ")
          .append(policy.speciesExpression(PhysicalTypeId.INT64))
          .append(";\n");
    }
    if (usesInts) {
      out.append("  private static final VectorSpecies INTS = ")
          .append(policy.speciesExpression(PhysicalTypeId.INT32))
          .append(";\n");
    }
    out.append("  private final StageConstants c;\n\n");
    out.append("  public ").append(simpleName).append("(StageConstants c) {\n");
    out.append("    this.c = c;\n  }\n\n");
    out.append("  public boolean run(StageFrame f) {\n");
    for (int r = 0; r < methods.size(); r++) {
      out.append("    if (!run").append(r).append("(f)) {\n      return false;\n    }\n");
    }
    out.append("    return true;\n  }\n");
    for (String method : methods) {
      out.append('\n').append(method);
    }
    out.append("}\n");
    return out.toString();
  }

  /** Writes the method of one run; declarations are collected as operands are first used. */
  private final class RunWriter {
    private final Partition.Run run;
    private final Map<String, String> declarations = new LinkedHashMap<>();
    private final StringBuilder prelude = new StringBuilder();
    private final StringBuilder body = new StringBuilder();
    private final StringBuilder epilogue = new StringBuilder();
    private final List<Integer> refinedSteps = new ArrayList<>();
    private final java.util.Set<Integer> localBatch = new java.util.HashSet<>();

    RunWriter(Partition.Run run) {
      this.run = run;
    }

    String write() {
      for (int node : run.prelude()) {
        batchNode(ir.nodes().get(node), prelude);
      }
      if (run.kind() == Partition.Kind.BATCH) {
        for (StageIR.Event event : run.events()) {
          if (event.action() instanceof StageIR.RefineSelection refine) {
            flatRefine(refine, body);
          } else {
            batchNode(ir.nodes().get(event.node()), body);
          }
        }
      } else {
        loop();
      }
      StringBuilder method = new StringBuilder();
      method.append("  private boolean run").append(run.index()).append("(StageFrame f) {\n");
      for (String declaration : declarations.values()) {
        method.append("    ").append(declaration).append('\n');
      }
      method.append(prelude).append(body).append(epilogue);
      method.append("    return true;\n  }\n");
      return method.toString();
    }

    private void declare(String name, String declaration) {
      declarations.putIfAbsent(name, declaration);
    }

    // -------------------------------------------------------------------------------------------
    // Loops of blocks and islands.

    private void loop() {
      int domain = ir.domainIndex(run.domain());
      boolean island = run.kind() == Partition.Kind.ISLAND;
      declare("mask", "final long[] mask = f.mask[" + domain + "];");
      declare("end", "final int end = f.end[" + domain + "];");
      declare("dense", "final boolean dense = f.dense[" + domain + "];");
      declare("words", "final int words = (end + 63) >>> 6;");
      for (StageIR.Event event : run.events()) {
        if (event.action() instanceof StageIR.RefineSelection refine) {
          declare("s" + refine.step(), "long s" + refine.step() + " = 0L;");
          refinedSteps.add(refine.step());
        }
      }
      if (run.fallible()) {
        body.append("    f.failingStep = ")
            .append(ir.nodes().get(run.events().getFirst().node()).step())
            .append(";\n");
      }
      body.append("    for (int w = 0; w < words; w++) {\n");
      body.append("      long sel = mask[w];\n");
      body.append("      if (sel == 0L) {\n        continue;\n      }\n");
      body.append("      final int row = w << 6;\n");
      if (island) {
        declare("island", "long islandRows = 0L;");
        body.append("      islandRows += Long.bitCount(sel);\n");
        epilogue.append("    f.islandRows += islandRows;\n");
      }
      for (StageIR.Event event : run.events()) {
        if (event.action() instanceof StageIR.RefineSelection refine) {
          String[] word = boolWord(ir.nodes().get(refine.node()));
          body.append("      sel &= (")
              .append(word[0])
              .append(") & (")
              .append(word[1])
              .append(");\n");
          body.append("      mask[w] = sel;\n");
          body.append("      s").append(refine.step()).append(" += Long.bitCount(sel);\n");
        } else {
          StageIR.Node node = ir.nodes().get(event.node());
          if (island) {
            islandNode(node);
          } else {
            vectorNode(node);
          }
        }
      }
      body.append("    }\n");
      for (int step : refinedSteps) {
        epilogue
            .append("    f.stepSelected[")
            .append(step)
            .append("] = s")
            .append(step)
            .append(";\n");
      }
      for (int step : refinedSteps) {
        epilogue
            .append("    if (s")
            .append(step)
            .append(" == 0L) {\n      f.droppedStep = ")
            .append(step)
            .append(";\n      return false;\n    }\n");
      }
    }

    /** One node of a vector block: a Boolean word pair {@code v<n>}, {@code m<n>}. */
    private void vectorNode(StageIR.Node node) {
      int n = node.id();
      List<StageIR.Node> inputs = inputs(node);
      switch (node.kernel().implementation()) {
        case AND -> {
          String[] left = boolWord(inputs.get(0));
          String[] right = boolWord(inputs.get(1));
          String lv = "xl" + n;
          String lm = "xlm" + n;
          String rv = "xr" + n;
          String rm = "xrm" + n;
          body.append("      final long ").append(lv).append(" = ").append(left[0]).append(";\n");
          body.append("      final long ").append(lm).append(" = ").append(left[1]).append(";\n");
          body.append("      final long ").append(rv).append(" = ").append(right[0]).append(";\n");
          body.append("      final long ").append(rm).append(" = ").append(right[1]).append(";\n");
          body.append("      final long v").append(n).append(" = ").append(lv).append(" & ");
          body.append(rv).append(";\n");
          // Three-valued AND: valid when both are valid or either side is a valid false.
          body.append("      final long m")
              .append(n)
              .append(" = (")
              .append(lm)
              .append(" & ")
              .append(rm)
              .append(") | (")
              .append(lm)
              .append(" & ~")
              .append(lv)
              .append(") | (")
              .append(rm)
              .append(" & ~")
              .append(rv)
              .append(");\n");
        }
        case IS_NOT_NULL -> {
          body.append("      final long v")
              .append(n)
              .append(" = ")
              .append(validWord(inputs.get(0)))
              .append(";\n");
          body.append("      final long m").append(n).append(" = -1L;\n");
        }
        case UNIMPLEMENTED,
            EQUALS,
            NOT_EQUALS,
            LESS_THAN,
            LESS_THAN_EQUALS,
            GREATER_THAN,
            GREATER_THAN_EQUALS,
            CONTAINS,
            TO_DATE,
            COUNT,
            SUM,
            AVG,
            MIN,
            MAX ->
            comparisonWord(node, inputs);
      }
      storeWord(node);
    }

    private void comparisonWord(StageIR.Node node, List<StageIR.Node> inputs) {
      int n = node.id();
      StageIR.Node left = inputs.get(0);
      StageIR.Node right = inputs.get(1);
      ScalarImplementation op = node.kernel().implementation();
      body.append("      final long m")
          .append(n)
          .append(" = (")
          .append(validWord(left))
          .append(") & (")
          .append(validWord(right))
          .append(");\n");
      PhysicalTypeId type = left.physicalType();
      if (type == PhysicalTypeId.BOOL) {
        String l = boolWord(left)[0];
        String r = boolWord(right)[0];
        String formula =
            switch (op) {
              case EQUALS -> "~((" + l + ") ^ (" + r + "))";
              case NOT_EQUALS -> "(" + l + ") ^ (" + r + ")";
              case LESS_THAN -> "~(" + l + ") & (" + r + ")";
              case LESS_THAN_EQUALS -> "~(" + l + ") | (" + r + ")";
              case GREATER_THAN -> "(" + l + ") & ~(" + r + ")";
              case GREATER_THAN_EQUALS -> "(" + l + ") | ~(" + r + ")";
              case UNIMPLEMENTED, AND, IS_NOT_NULL, CONTAINS, TO_DATE, COUNT, SUM, AVG, MIN, MAX ->
                  throw new IllegalStateException("not a comparison: " + op);
            };
        body.append("      final long v").append(n).append(" = ").append(formula).append(";\n");
        return;
      }
      String species = type == PhysicalTypeId.INT32 ? "INTS" : "LONGS";
      if (type == PhysicalTypeId.INT32) {
        usesInts = true;
      } else {
        usesLongs = true;
      }
      declare("lanes" + species, "final int lanes" + species + " = " + species + ".length();");
      body.append("      long v").append(n).append(" = 0L;\n");
      body.append("      if (dense) {\n");
      body.append("        for (int j = 0; j < 64; j += lanes").append(species).append(") {\n");
      body.append("          final int r = row + j;\n");
      body.append("          if (r >= end) {\n            break;\n          }\n");
      body.append("          if (r + lanes").append(species).append(" <= end) {\n");
      body.append("            v")
          .append(n)
          .append(" |= ")
          .append(laneMask(op, left, right, null))
          .append(".toLong() << j;\n");
      body.append("          } else {\n");
      body.append("            final VectorMask t = ")
          .append(species)
          .append(".indexInRange(r, end);\n");
      body.append("            v")
          .append(n)
          .append(" |= ")
          .append(laneMask(op, left, right, "t"))
          .append(".toLong() << j;\n");
      body.append("          }\n        }\n");
      body.append("      } else {\n");
      body.append("        long bits = sel;\n");
      body.append("        while (bits != 0L) {\n");
      body.append("          final int lane = Long.numberOfTrailingZeros(bits);\n");
      body.append("          bits &= bits - 1L;\n");
      body.append("          final int r = row + lane;\n");
      body.append("          if (").append(scalarComparison(op, left, right)).append(") {\n");
      body.append("            v").append(n).append(" |= 1L << lane;\n");
      body.append("          }\n        }\n      }\n");
    }

    /** The lane mask of a fixed-width or internal-ID comparison at row {@code r}. */
    private String laneMask(
        ScalarImplementation op, StageIR.Node left, StageIR.Node right, String tail) {
      if (left.physicalType() == PhysicalTypeId.INTERNAL_ID && left.domain() == StageIR.FLAT) {
        return laneMask(mirror(op), right, left, tail);
      }
      if (left.physicalType() == PhysicalTypeId.INTERNAL_ID) {
        String tl = idLanes(left, "t", tail);
        String tr = idLanes(right, "t", tail);
        String ol = idLanes(left, "q", tail);
        String or = idLanes(right, "q", tail);
        String tableEq = tl + ".compare(VectorOperators.EQ, " + tr + ")";
        return switch (op) {
          case EQUALS -> tableEq + ".and(" + ol + ".compare(VectorOperators.EQ, " + or + "))";
          case NOT_EQUALS ->
              tl
                  + ".compare(VectorOperators.NE, "
                  + tr
                  + ").or("
                  + ol
                  + ".compare(VectorOperators.NE, "
                  + or
                  + "))";
          case UNIMPLEMENTED,
              LESS_THAN,
              LESS_THAN_EQUALS,
              GREATER_THAN,
              GREATER_THAN_EQUALS,
              AND,
              IS_NOT_NULL,
              CONTAINS,
              TO_DATE,
              COUNT,
              SUM,
              AVG,
              MIN,
              MAX -> {
            String strict =
                op == ScalarImplementation.LESS_THAN || op == ScalarImplementation.LESS_THAN_EQUALS
                    ? "VectorOps.UNSIGNED_LT"
                    : "VectorOps.UNSIGNED_GT";
            String offsets =
                switch (op) {
                  case LESS_THAN -> "VectorOps.UNSIGNED_LT";
                  case LESS_THAN_EQUALS -> "VectorOps.UNSIGNED_LE";
                  case GREATER_THAN -> "VectorOps.UNSIGNED_GT";
                  case UNIMPLEMENTED,
                      EQUALS,
                      NOT_EQUALS,
                      GREATER_THAN_EQUALS,
                      AND,
                      IS_NOT_NULL,
                      CONTAINS,
                      TO_DATE,
                      COUNT,
                      SUM,
                      AVG,
                      MIN,
                      MAX ->
                      "VectorOps.UNSIGNED_GE";
                };
            yield tl
                + ".compare("
                + strict
                + ", "
                + tr
                + ").or("
                + tableEq
                + ".and("
                + ol
                + ".compare("
                + offsets
                + ", "
                + or
                + ")))";
          }
        };
      }
      String operator =
          switch (op) {
            case EQUALS -> "VectorOperators.EQ";
            case NOT_EQUALS -> "VectorOperators.NE";
            case LESS_THAN -> "VectorOperators.LT";
            case LESS_THAN_EQUALS -> "VectorOperators.LE";
            case GREATER_THAN -> "VectorOperators.GT";
            case UNIMPLEMENTED,
                GREATER_THAN_EQUALS,
                AND,
                IS_NOT_NULL,
                CONTAINS,
                TO_DATE,
                COUNT,
                SUM,
                AVG,
                MIN,
                MAX ->
                "VectorOperators.GE";
          };
      if (left.domain() == StageIR.FLAT) {
        // A broadcast left operand compares the mirrored operator against the right lanes.
        return laneMask(mirror(op), right, left, tail);
      }
      String other = right.domain() == StageIR.FLAT ? flatValue(right) : lanes(right, tail);
      return lanes(left, tail) + ".compare(" + operator + ", " + other + ")";
    }

    /** The lanes of plain {@code INT64} or {@code INT32} node {@code node} from row {@code r}. */
    private String lanes(StageIR.Node node, String tail) {
      boolean ints = node.physicalType() == PhysicalTypeId.INT32;
      String vector = ints ? "IntVector" : "LongVector";
      String species = ints ? "INTS" : "LONGS";
      String shift = ints ? "2" : "3";
      String segment;
      String offset;
      if (node.op() == StageIR.Op.COLUMN) {
        int i = node.column();
        segment = column(i, "d", "f.data");
        offset = "((long) " + column(i, "a", "f.base") + " + r) << " + shift;
      } else {
        segment = stored(node)[0];
        offset = "(long) r << " + shift;
      }
      return vector
          + ".fromMemorySegment("
          + species
          + ", "
          + segment
          + ", "
          + offset
          + ", VectorOps.ORDER"
          + (tail == null ? "" : ", " + tail)
          + ")";
    }

    /** The table-ID ({@code t}) or offset ({@code q}) lanes, or broadcast value, of an ID. */
    private String idLanes(StageIR.Node node, String component, String tail) {
      int i = node.column();
      if (node.domain() == StageIR.FLAT) {
        return flatId(i, component);
      }
      String segment =
          component.equals("t") ? column(i, "t", "f.tableIds") : column(i, "q", "f.idOffsets");
      return "LongVector.fromMemorySegment(LONGS, "
          + segment
          + ", ((long) "
          + column(i, "a", "f.base")
          + " + r) << 3, VectorOps.ORDER"
          + (tail == null ? "" : ", " + tail)
          + ")";
    }

    // -------------------------------------------------------------------------------------------
    // Islands: one row at a time, in ascending order.

    private void islandNode(StageIR.Node node) {
      int n = node.id();
      List<StageIR.Node> inputs = inputs(node);
      boolean date = node.kernel().implementation() == ScalarImplementation.TO_DATE;
      if (!date) {
        body.append("      long v").append(n).append(" = 0L;\n");
        body.append("      long m").append(n).append(" = 0L;\n");
      }
      int stringIndex = stringNodes.indexOf(n);
      if (stringIndex >= 0) {
        declare("sx" + n, "final boolean sx" + n + " = f.stringVector[" + stringIndex + "];");
        declare("sr" + n, "long sr" + n + " = 0L;");
        epilogue
            .append("    f.stringRows[")
            .append(stringIndex)
            .append("] += sr")
            .append(n)
            .append(";\n");
      }
      body.append("      long bits").append(n).append(" = sel;\n");
      body.append("      while (bits").append(n).append(" != 0L) {\n");
      body.append("        final int lane = Long.numberOfTrailingZeros(bits")
          .append(n)
          .append(");\n");
      body.append("        bits").append(n).append(" &= bits").append(n).append(" - 1L;\n");
      body.append("        final int r = row + lane;\n");
      StringBuilder valid = new StringBuilder();
      for (StageIR.Node input : inputs) {
        if (!valid.isEmpty()) {
          valid.append(" && ");
        }
        valid.append(scalarValid(input));
      }
      if (date) {
        StageIR.Node input = inputs.getFirst();
        String[] stored = stored(node);
        body.append("        if (").append(valid).append(") {\n");
        String[] bytes = bytes(input, "        ", "sti" + n);
        body.append("          final int day = DateOps.parse(")
            .append(bytes[0])
            .append(", ")
            .append(bytes[1])
            .append(", ")
            .append(bytes[2])
            .append(", r, c, ")
            .append(node.slot())
            .append(");\n");
        body.append("          VectorOps.setInt(").append(stored[0]).append(", r, day);\n");
        body.append("          VectorOps.setBit(").append(stored[1]).append(", r, true);\n");
        body.append("        } else {\n");
        body.append("          VectorOps.setBit(").append(stored[1]).append(", r, false);\n");
        if (partition.storage(n) == Partition.Storage.OUTPUT) {
          declare("on" + n, "boolean on" + n + " = false;");
          body.append("          on").append(n).append(" = true;\n");
          epilogue
              .append("    if (on")
              .append(n)
              .append(") {\n      f.outNulls[")
              .append(partition.storageIndex(n))
              .append("] = true;\n    }\n");
        }
        body.append("        }\n");
        body.append("      }\n");
        return;
      }
      body.append("        if (").append(valid).append(") {\n");
      body.append("          m").append(n).append(" |= 1L << lane;\n");
      if (stringIndex >= 0) {
        body.append("          sr").append(n).append("++;\n");
      }
      String predicate = islandPredicate(node, inputs);
      body.append("          if (").append(predicate).append(") {\n");
      body.append("            v").append(n).append(" |= 1L << lane;\n");
      body.append("          }\n        }\n      }\n");
      storeWord(node);
    }

    /** The truth of a scalar-lane Boolean node at row {@code r}; its inputs are valid. */
    private String islandPredicate(StageIR.Node node, List<StageIR.Node> inputs) {
      ScalarImplementation op = node.kernel().implementation();
      StageIR.Node left = inputs.get(0);
      StageIR.Node right = inputs.get(1);
      PhysicalTypeId type = left.physicalType();
      if (type != PhysicalTypeId.STRING) {
        return scalarComparison(op, left, right);
      }
      int n = node.id();
      String[] l = bytes(left, "          ", "stl" + n);
      String[] r = bytes(right, "          ", "str" + n);
      String vector = stringNodes.contains(n) ? "sx" + n : "false";
      String arguments =
          l[0] + ", " + l[1] + ", " + l[2] + ", " + r[0] + ", " + r[1] + ", " + r[2] + ")";
      return switch (op) {
        case CONTAINS -> "StringOps.containsBytes(" + vector + ", " + arguments;
        case EQUALS -> "StringOps.equalsBytes(" + vector + ", " + arguments;
        case NOT_EQUALS -> "!StringOps.equalsBytes(" + vector + ", " + arguments;
        case UNIMPLEMENTED,
            LESS_THAN,
            LESS_THAN_EQUALS,
            GREATER_THAN,
            GREATER_THAN_EQUALS,
            AND,
            IS_NOT_NULL,
            TO_DATE,
            COUNT,
            SUM,
            AVG,
            MIN,
            MAX ->
            "StringOps.compareBytes(" + arguments + " " + orderTest(op) + " 0";
      };
    }

    // -------------------------------------------------------------------------------------------
    // Flat nodes: once per batch, into the frame's batch slots.

    private void batchNode(StageIR.Node node, StringBuilder out) {
      int n = node.id();
      int slot = partition.storageIndex(n);
      List<StageIR.Node> inputs = inputs(node);
      ScalarImplementation op = node.kernel().implementation();
      StringBuilder valid = new StringBuilder();
      for (StageIR.Node input : inputs) {
        if (!valid.isEmpty()) {
          valid.append(" && ");
        }
        valid.append(flatValid(input));
      }
      // Every arm but TO_DATE, which returns, assigns both.
      String truth = null;
      String validity = null;
      switch (op) {
        case AND -> {
          String l = flatValue(inputs.get(0));
          String r = flatValue(inputs.get(1));
          String lv = flatValid(inputs.get(0));
          String rv = flatValid(inputs.get(1));
          truth = "((" + l + ") & (" + r + ")) != 0L";
          validity =
              "(("
                  + lv
                  + ") && ("
                  + rv
                  + ")) || (("
                  + lv
                  + ") && ("
                  + l
                  + ") == 0L) || (("
                  + rv
                  + ") && ("
                  + r
                  + ") == 0L)";
        }
        case IS_NOT_NULL -> {
          truth = flatValid(inputs.getFirst());
          validity = "true";
        }
        case TO_DATE -> {
          String[] bytes = flatBytes(inputs.getFirst());
          out.append("    f.failingStep = ").append(node.step()).append(";\n");
          out.append("    final boolean bv").append(n).append(" = ").append(valid).append(";\n");
          out.append("    long b").append(n).append(" = 0L;\n");
          out.append("    if (bv").append(n).append(") {\n");
          out.append("      b")
              .append(n)
              .append(" = DateOps.parse(")
              .append(bytes[0])
              .append(", ")
              .append(bytes[1])
              .append(", ")
              .append(bytes[2])
              .append(", 0, c, ")
              .append(node.slot())
              .append(");\n    }\n");
          finishBatch(node, slot, out);
          return;
        }
        case UNIMPLEMENTED,
            EQUALS,
            NOT_EQUALS,
            LESS_THAN,
            LESS_THAN_EQUALS,
            GREATER_THAN,
            GREATER_THAN_EQUALS,
            CONTAINS,
            COUNT,
            SUM,
            AVG,
            MIN,
            MAX -> {
          truth = flatComparison(op, inputs.get(0), inputs.get(1));
          validity = valid.toString();
        }
      }
      out.append("    final boolean bv").append(n).append(" = ").append(validity).append(";\n");
      out.append("    final long b")
          .append(n)
          .append(" = bv")
          .append(n)
          .append(" && (")
          .append(truth)
          .append(") ? 1L : 0L;\n");
      finishBatch(node, slot, out);
    }

    private void finishBatch(StageIR.Node node, int slot, StringBuilder out) {
      int n = node.id();
      out.append("    f.batchValue[").append(slot).append("] = b").append(n).append(";\n");
      out.append("    f.batchValid[").append(slot).append("] = bv").append(n).append(";\n");
      localBatch.add(n);
      for (StageIR.WriteColumn write : ir.writes()) {
        if (write.node() != n) {
          continue;
        }
        int o = write.output();
        if (node.physicalType() == PhysicalTypeId.INT32) {
          out.append("    VectorOps.setInt(f.outValues[")
              .append(o)
              .append("], 0L, (int) b")
              .append(n)
              .append(");\n");
        } else {
          out.append("    VectorOps.setBit(f.outValues[")
              .append(o)
              .append("], 0L, b")
              .append(n)
              .append(" != 0L);\n");
        }
        out.append("    VectorOps.setBit(f.outValidity[")
            .append(o)
            .append("], 0L, bv")
            .append(n)
            .append(");\n");
        out.append("    f.outNulls[").append(o).append("] = !bv").append(n).append(";\n");
      }
    }

    private void flatRefine(StageIR.RefineSelection refine, StringBuilder out) {
      StageIR.Node node = ir.nodes().get(refine.node());
      out.append("    if (!(")
          .append(flatValid(node))
          .append(") || (")
          .append(flatValue(node))
          .append(") == 0L) {\n      f.droppedStep = ")
          .append(refine.step())
          .append(";\n      return false;\n    }\n");
      out.append("    f.stepSelected[").append(refine.step()).append("] = 1L;\n");
    }

    private String flatComparison(ScalarImplementation op, StageIR.Node left, StageIR.Node right) {
      PhysicalTypeId type = left.physicalType();
      if (type == PhysicalTypeId.STRING || op == ScalarImplementation.CONTAINS) {
        String[] l = flatBytes(left);
        String[] r = flatBytes(right);
        String arguments =
            l[0] + ", " + l[1] + ", " + l[2] + ", " + r[0] + ", " + r[1] + ", " + r[2] + ")";
        return switch (op) {
          case CONTAINS -> "StringOps.containsBytes(false, " + arguments;
          case EQUALS -> "StringOps.equalsBytes(false, " + arguments;
          case NOT_EQUALS -> "!StringOps.equalsBytes(false, " + arguments;
          case UNIMPLEMENTED,
              LESS_THAN,
              LESS_THAN_EQUALS,
              GREATER_THAN,
              GREATER_THAN_EQUALS,
              AND,
              IS_NOT_NULL,
              TO_DATE,
              COUNT,
              SUM,
              AVG,
              MIN,
              MAX ->
              "StringOps.compareBytes(" + arguments + " " + orderTest(op) + " 0";
        };
      }
      if (type == PhysicalTypeId.INTERNAL_ID) {
        return idOrder(
                flatId(left.column(), "t"),
                flatId(right.column(), "t"),
                flatId(left.column(), "q"),
                flatId(right.column(), "q"))
            + " "
            + orderTest(op)
            + " 0";
      }
      return "Long.compare("
          + flatValue(left)
          + ", "
          + flatValue(right)
          + ") "
          + orderTest(op)
          + " 0";
    }

    // -------------------------------------------------------------------------------------------
    // Operands.

    /** The scalar comparison of fixed-width or ID nodes at row {@code r}. */
    private String scalarComparison(
        ScalarImplementation op, StageIR.Node left, StageIR.Node right) {
      if (left.physicalType() == PhysicalTypeId.INTERNAL_ID) {
        return idOrder(rowId(left, "t"), rowId(right, "t"), rowId(left, "q"), rowId(right, "q"))
            + " "
            + orderTest(op)
            + " 0";
      }
      if (left.physicalType() == PhysicalTypeId.BOOL) {
        return "Long.compare("
            + rowBool(left)
            + ", "
            + rowBool(right)
            + ") "
            + orderTest(op)
            + " 0";
      }
      return "(" + rowValue(left) + ") " + javaOperator(op) + " (" + rowValue(right) + ")";
    }

    private String idOrder(
        String tableLeft, String tableRight, String offsetLeft, String offsetRight) {
      return "(Long.compareUnsigned("
          + tableLeft
          + ", "
          + tableRight
          + ") != 0 ? Long.compareUnsigned("
          + tableLeft
          + ", "
          + tableRight
          + ") : Long.compareUnsigned("
          + offsetLeft
          + ", "
          + offsetRight
          + "))";
    }

    /** The {@code INT64} or {@code INT32} value of a node at row {@code r}. */
    private String rowValue(StageIR.Node node) {
      if (node.domain() == StageIR.FLAT) {
        return flatValue(node);
      }
      boolean ints = node.physicalType() == PhysicalTypeId.INT32;
      String read = ints ? "VectorOps.intAt(" : "VectorOps.longAt(";
      if (node.op() == StageIR.Op.COLUMN) {
        int i = node.column();
        return read + column(i, "d", "f.data") + ", (long) " + column(i, "a", "f.base") + " + r)";
      }
      return read + stored(node)[0] + ", r)";
    }

    private String rowBool(StageIR.Node node) {
      if (node.domain() == StageIR.FLAT) {
        return flatValue(node);
      }
      String[] word = boolWord(node);
      return "(" + word[0] + ") >>> lane & 1L";
    }

    private String rowId(StageIR.Node node, String component) {
      int i = node.column();
      if (node.domain() == StageIR.FLAT) {
        return flatId(i, component);
      }
      String segment =
          component.equals("t") ? column(i, "t", "f.tableIds") : column(i, "q", "f.idOffsets");
      return "VectorOps.longAt(" + segment + ", (long) " + column(i, "a", "f.base") + " + r)";
    }

    /** Whether a node is valid at row {@code r}. */
    private String scalarValid(StageIR.Node node) {
      if (node.domain() == StageIR.FLAT) {
        return flatValid(node);
      }
      if (node.op() == StageIR.Op.COLUMN) {
        int i = node.column();
        return "(!"
            + column(i, "z", "f.mayHaveNulls")
            + " || VectorOps.bit("
            + column(i, "n", "f.validity")
            + ", (long) "
            + column(i, "a", "f.base")
            + " + r))";
      }
      if (node.physicalType() == PhysicalTypeId.BOOL) {
        return "((" + boolWord(node)[1] + ") >>> lane & 1L) != 0L";
      }
      return "VectorOps.bit(" + stored(node)[1] + ", r)";
    }

    /**
     * The segment, start, and length of a string node at row {@code r}, declaring the start as a
     * local named after {@code local} for a plain column.
     */
    private String[] bytes(StageIR.Node node, String indent, String local) {
      if (node.domain() == StageIR.FLAT) {
        return flatBytes(node);
      }
      int i = node.column();
      String data = column(i, "d", "f.data");
      String offsets = column(i, "o", "f.offsets");
      String base = column(i, "a", "f.base");
      body.append(indent)
          .append("final long ")
          .append(local)
          .append(" = StringOps.startAt(")
          .append(data)
          .append(", ")
          .append(offsets)
          .append(", ")
          .append(base)
          .append(", r);\n");
      return new String[] {
        data, local, "StringOps.lengthAt(" + offsets + ", " + base + ", r, " + local + ")"
      };
    }

    /** The segment, start, and length of a flat string node, hoisted. */
    private String[] flatBytes(StageIR.Node node) {
      if (node.op() == StageIR.Op.LITERAL) {
        int s = node.slot();
        declare("ls" + s, "final MemorySegment ls" + s + " = f.utf8[" + s + "];");
        declare("ln" + s, "final int ln" + s + " = c.utf8Length(" + s + ");");
        return new String[] {"ls" + s, "0L", "ln" + s};
      }
      int i = node.column();
      String data = column(i, "d", "f.data");
      String offsets = column(i, "o", "f.offsets");
      String base = column(i, "a", "f.base");
      String row = column(i, "r", "f.flatRow");
      String valid = flatValid(node);
      declare(
          "ks" + i,
          "final long ks"
              + i
              + " = "
              + valid
              + " ? StringOps.startAt("
              + data
              + ", "
              + offsets
              + ", "
              + base
              + ", "
              + row
              + ") : 0L;");
      declare(
          "kn" + i,
          "final int kn"
              + i
              + " = "
              + valid
              + " ? StringOps.lengthAt("
              + offsets
              + ", "
              + base
              + ", "
              + row
              + ", ks"
              + i
              + ") : 0;");
      return new String[] {data, "ks" + i, "kn" + i};
    }

    /** The value and validity words of a Boolean node at word {@code w}. */
    private String[] boolWord(StageIR.Node node) {
      if (node.domain() == StageIR.FLAT) {
        return new String[] {"-(" + flatValue(node) + ")", "(" + flatValid(node) + ") ? -1L : 0L"};
      }
      if (node.op() == StageIR.Op.COLUMN) {
        int i = node.column();
        return new String[] {
          "VectorOps.word("
              + column(i, "d", "f.data")
              + ", (long) "
              + column(i, "a", "f.base")
              + " + row)",
          validWord(node)
        };
      }
      if (partition.storage(node.id()) == Partition.Storage.REGISTER
          || partition.runOf(node.id()) == run.index()) {
        return new String[] {"v" + node.id(), "m" + node.id()};
      }
      String[] stored = stored(node);
      return new String[] {
        "VectorOps.wordAt(" + stored[0] + ", w)", "VectorOps.wordAt(" + stored[1] + ", w)"
      };
    }

    /** The validity word of any node at word {@code w}. */
    private String validWord(StageIR.Node node) {
      if (node.domain() == StageIR.FLAT) {
        return "(" + flatValid(node) + ") ? -1L : 0L";
      }
      if (node.op() == StageIR.Op.COLUMN) {
        int i = node.column();
        return column(i, "z", "f.mayHaveNulls")
            + " ? VectorOps.word("
            + column(i, "n", "f.validity")
            + ", (long) "
            + column(i, "a", "f.base")
            + " + row) : -1L";
      }
      if (node.physicalType() == PhysicalTypeId.BOOL) {
        return boolWord(node)[1];
      }
      return "VectorOps.wordAt(" + stored(node)[1] + ", w)";
    }

    /** Stores a Boolean word pair into its scratch or output storage, if it has one. */
    private void storeWord(StageIR.Node node) {
      int n = node.id();
      Partition.Storage storage = partition.storage(n);
      if (storage != Partition.Storage.SCRATCH && storage != Partition.Storage.OUTPUT) {
        return;
      }
      String[] stored = stored(node);
      if (storage == Partition.Storage.SCRATCH) {
        body.append("      VectorOps.storeWord(")
            .append(stored[0])
            .append(", w, v")
            .append(n)
            .append(");\n");
        body.append("      VectorOps.storeWord(")
            .append(stored[1])
            .append(", w, m")
            .append(n)
            .append(");\n");
        return;
      }
      declare("on" + n, "boolean on" + n + " = false;");
      body.append("      final long inRange")
          .append(n)
          .append(" = VectorOps.lowBits(end - row);\n");
      body.append("      VectorOps.storeWord(")
          .append(stored[0])
          .append(", w, v")
          .append(n)
          .append(");\n");
      body.append("      VectorOps.storeWord(")
          .append(stored[1])
          .append(", w, m")
          .append(n)
          .append(" & inRange")
          .append(n)
          .append(");\n");
      body.append("      on")
          .append(n)
          .append(" |= (m")
          .append(n)
          .append(" & inRange")
          .append(n)
          .append(") != inRange")
          .append(n)
          .append(";\n");
      epilogue
          .append("    if (on")
          .append(n)
          .append(") {\n      f.outNulls[")
          .append(partition.storageIndex(n))
          .append("] = true;\n    }\n");
    }

    /** The value and validity segments of a scratch or output node. */
    private String[] stored(StageIR.Node node) {
      int n = node.id();
      int index = partition.storageIndex(n);
      String values;
      String validity;
      if (partition.storage(n) == Partition.Storage.OUTPUT) {
        values = "f.outValues[" + index + "]";
        validity = "f.outValidity[" + index + "]";
      } else if (partition.storage(n) == Partition.Storage.SCRATCH) {
        values = "f.scratchValues[" + index + "]";
        validity = "f.scratchValidity[" + index + "]";
      } else {
        throw new IllegalStateException("n" + n + " has no stored form: " + partition.storage(n));
      }
      declare("sv" + n, "final MemorySegment sv" + n + " = " + values + ";");
      declare("sm" + n, "final MemorySegment sm" + n + " = " + validity + ";");
      return new String[] {"sv" + n, "sm" + n};
    }

    /**
     * The hoisted value of a flat node: a {@code long} (0 or 1 for Booleans), or an {@code int}.
     */
    private String flatValue(StageIR.Node node) {
      int n = node.id();
      boolean ints = node.physicalType() == PhysicalTypeId.INT32;
      return switch (node.op()) {
        case LITERAL -> {
          int s = node.slot();
          String read =
              switch (node.physicalType()) {
                case INT32 -> "c.intAt(" + s + ")";
                case BOOL -> "c.booleanAt(" + s + ") ? 1L : 0L";
                case ANY,
                    INT64,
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
                    ALP_EXCEPTION_FLOAT,
                    ALP_EXCEPTION_DOUBLE,
                    UINT128,
                    STRING,
                    JSON,
                    LIST,
                    ARRAY,
                    STRUCT,
                    POINTER ->
                    "c.longAt(" + s + ")";
              };
          declare("l" + s, "final " + (ints ? "int" : "long") + " l" + s + " = " + read + ";");
          yield "l" + s;
        }
        case COLUMN -> {
          int i = node.column();
          String data = column(i, "d", "f.data");
          String at = "(long) " + column(i, "a", "f.base") + " + " + column(i, "r", "f.flatRow");
          String read =
              switch (node.physicalType()) {
                case INT32 -> "VectorOps.intAt(" + data + ", " + at + ")";
                case BOOL -> "VectorOps.bit(" + data + ", " + at + ") ? 1L : 0L";
                case ANY,
                    INT64,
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
                    ALP_EXCEPTION_FLOAT,
                    ALP_EXCEPTION_DOUBLE,
                    UINT128,
                    STRING,
                    JSON,
                    LIST,
                    ARRAY,
                    STRUCT,
                    POINTER ->
                    "VectorOps.longAt(" + data + ", " + at + ")";
              };
          declare("k" + i, "final " + (ints ? "int" : "long") + " k" + i + " = " + read + ";");
          yield "k" + i;
        }
        case CALL, UNSUPPORTED -> {
          if (!localBatch.contains(n)) {
            declare(
                "b" + n,
                "final long b" + n + " = f.batchValue[" + partition.storageIndex(n) + "];");
          }
          yield ints ? "(int) b" + n : "b" + n;
        }
      };
    }

    /** The hoisted validity of a flat node. */
    private String flatValid(StageIR.Node node) {
      int n = node.id();
      return switch (node.op()) {
        case LITERAL -> {
          int s = node.slot();
          declare("lv" + s, "final boolean lv" + s + " = c.isValid(" + s + ");");
          yield "lv" + s;
        }
        case COLUMN -> {
          int i = node.column();
          declare(
              "kv" + i,
              "final boolean kv"
                  + i
                  + " = !"
                  + column(i, "z", "f.mayHaveNulls")
                  + " || VectorOps.bit("
                  + column(i, "n", "f.validity")
                  + ", (long) "
                  + column(i, "a", "f.base")
                  + " + "
                  + column(i, "r", "f.flatRow")
                  + ");");
          yield "kv" + i;
        }
        case CALL, UNSUPPORTED -> {
          if (!localBatch.contains(n)) {
            declare(
                "bv" + n,
                "final boolean bv" + n + " = f.batchValid[" + partition.storageIndex(n) + "];");
          }
          yield "bv" + n;
        }
      };
    }

    /** The hoisted table-ID ({@code t}) or offset ({@code q}) of a flat ID column. */
    private String flatId(int i, String component) {
      String segment =
          component.equals("t") ? column(i, "t", "f.tableIds") : column(i, "q", "f.idOffsets");
      String name = "k" + component + i;
      declare(
          name,
          "final long "
              + name
              + " = VectorOps.longAt("
              + segment
              + ", (long) "
              + column(i, "a", "f.base")
              + " + "
              + column(i, "r", "f.flatRow")
              + ");");
      return name;
    }

    /** Declares and names one frame component of input column {@code i}. */
    private String column(int i, String prefix, String array) {
      String name = prefix + i;
      String type =
          switch (prefix) {
            case "a", "r" -> "int";
            case "z" -> "boolean";
            case "d", "t", "q", "n", "o" -> "MemorySegment";
            default -> throw new IllegalArgumentException("unknown column prefix " + prefix);
          };
      declare(name, "final " + type + " " + name + " = " + array + "[" + i + "];");
      return name;
    }

    private List<StageIR.Node> inputs(StageIR.Node node) {
      List<StageIR.Node> inputs = new ArrayList<>();
      for (int input : node.inputs()) {
        inputs.add(ir.nodes().get(input));
      }
      return inputs;
    }
  }

  private static String orderTest(ScalarImplementation op) {
    return switch (op) {
      case EQUALS -> "==";
      case NOT_EQUALS -> "!=";
      case LESS_THAN -> "<";
      case LESS_THAN_EQUALS -> "<=";
      case GREATER_THAN -> ">";
      case GREATER_THAN_EQUALS -> ">=";
      case UNIMPLEMENTED, AND, IS_NOT_NULL, CONTAINS, TO_DATE, COUNT, SUM, AVG, MIN, MAX ->
          throw new IllegalStateException("not a comparison: " + op);
    };
  }

  private static String javaOperator(ScalarImplementation op) {
    return orderTest(op);
  }

  /** The operator with its operands swapped: {@code a < b} is {@code b > a}. */
  private static ScalarImplementation mirror(ScalarImplementation op) {
    return switch (op) {
      case LESS_THAN -> ScalarImplementation.GREATER_THAN;
      case LESS_THAN_EQUALS -> ScalarImplementation.GREATER_THAN_EQUALS;
      case GREATER_THAN -> ScalarImplementation.LESS_THAN;
      case GREATER_THAN_EQUALS -> ScalarImplementation.LESS_THAN_EQUALS;
      case UNIMPLEMENTED,
          EQUALS,
          NOT_EQUALS,
          AND,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX ->
          op;
    };
  }
}
