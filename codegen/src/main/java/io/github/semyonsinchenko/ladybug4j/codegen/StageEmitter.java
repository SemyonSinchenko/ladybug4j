package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter.Form;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The trusted renderer of generated stages. It renders one fused plain-Java class from a validated
 * {@link StageIR} and its {@link Partition}: one method per run, a fused row loop for a rows run
 * and one batch pass for a flat run. Every operation call is rendered by {@link KernelEmitter} in
 * {@link Form#INLINE} form, so the operation text comes from the extracted definition bodies and
 * never from this class.
 *
 * <p>No literal value, identifier, query text, or path enters the source: values are read from the
 * stage's {@code StageConstants} slots. Every name this renderer declares contains {@code $}, which
 * definitions may not use, so an inlined body cannot collide with the loop's state.
 *
 * <p>The deferred first-error protocol writes, per fallible node, the lowest failing row and its
 * native failure into the {@link io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame};
 * the run returns {@code false} after its loop and the region state raises the recorded error.
 *
 * <p>Lifetime: stateless.
 */
final class StageEmitter {

  static final String PACKAGE = "io.github.semyonsinchenko.ladybug4j.codegen.generated";

  private final StageIR ir;
  private final Partition partition;
  private final int[] failSlot;
  private final int[] outputOf;

  /**
   * Imports only the bodies of {@code IntervalDefinitions} read, so a stage without an interval
   * kernel keeps its source text and cache key.
   */
  private static final Set<String> INTERVAL_BODY_IMPORTS =
      Set.of(
          "io.github.semyonsinchenko.ladybug4j.common.types.IntervalMath",
          "io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText");

  /** Imported only for bodies of {@code TemporalDefinitions}, for the same reason. */
  private static final Set<String> TEMPORAL_BODY_IMPORTS =
      Set.of(
          "io.github.semyonsinchenko.ladybug4j.common.types.TemporalMath",
          "io.github.semyonsinchenko.ladybug4j.function.scalar.DatetimePattern");

  /** The guarded CASE that emits a node inside its branch, or -1. */
  private final int[] guardOwner;

  /** Whether rows runs also get the counted loop for {@code ALL} selections. */
  private final boolean denseLoops;

  private StageEmitter(StageIR ir, Partition partition, boolean denseLoops) {
    this.ir = ir;
    this.partition = partition;
    this.denseLoops = denseLoops;
    this.failSlot = new int[ir.nodes().size()];
    int next = 0;
    for (StageIR.Node node : ir.nodes()) {
      failSlot[node.id()] = node.fallible() ? next++ : -1;
    }
    // Each unflat node of a guarded CASE's branches belongs to its innermost guarded CASE, which
    // emits it inside the branch's block; outer CASEs have higher IDs, so inner ones win.
    this.guardOwner = new int[ir.nodes().size()];
    java.util.Arrays.fill(guardOwner, -1);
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
    java.util.Arrays.fill(outputOf, -1);
    for (StageIR.WriteColumn write : ir.writes()) {
      outputOf[write.node()] = write.output();
    }
  }

  /** Renders the source of class {@code simpleName} in {@link #PACKAGE}. */
  static String render(StageIR ir, Partition partition, String simpleName) {
    return render(ir, partition, simpleName, true);
  }

  /**
   * Renders the source of class {@code simpleName}; without {@code denseLoops} every rows run has
   * only its set-bit loop, the form a region over its source budget falls back to.
   */
  static String render(StageIR ir, Partition partition, String simpleName, boolean denseLoops) {
    return new StageEmitter(ir, partition, denseLoops).source(simpleName);
  }

  private String source(String simpleName) {
    List<String> methods = new ArrayList<>();
    for (Partition.Run run : partition.runs()) {
      methods.add(new RunWriter(run).write());
    }
    StringBuilder out = new StringBuilder();
    out.append("package ").append(PACKAGE).append(";\n\n");
    out.append("import java.lang.foreign.MemorySegment;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.CompiledStage;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorOps;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;\n");
    Set<String> owners = new LinkedHashSet<>();
    for (StageIR.Node node : ir.nodes()) {
      if (node.op() == StageIR.Op.CALL && !node.kernel().definition().isNone()) {
        owners.add(node.kernel().definition().owner());
      }
    }
    for (String owner : owners) {
      out.append("import io.github.semyonsinchenko.ladybug4j.function.kernel.")
          .append(owner)
          .append(";\n");
    }
    boolean fusesInterval = owners.contains("IntervalDefinitions");
    boolean fusesTemporal = owners.contains("TemporalDefinitions");
    for (String imported : KernelBodies.IMPORTS) {
      if (!imported.equals("java.lang.foreign.MemorySegment")
          && (fusesInterval || !INTERVAL_BODY_IMPORTS.contains(imported))
          && (fusesTemporal || !TEMPORAL_BODY_IMPORTS.contains(imported))) {
        out.append("import ").append(imported).append(";\n");
      }
    }
    out.append("\n/** Generated fused stage; rendered from validated stage IR. Do not edit. */\n");
    out.append("public final class ").append(simpleName).append(" implements CompiledStage {\n\n");
    out.append("  private final StageConstants c$;\n\n");
    out.append("  public ").append(simpleName).append("(StageConstants c$) {\n");
    out.append("    this.c$ = c$;\n  }\n\n");
    out.append("  public boolean run(StageFrame f$) {\n");
    for (int r = 0; r < methods.size(); r++) {
      out.append("    if (!run").append(r).append("(f$)) {\n      return false;\n    }\n");
    }
    out.append("    return true;\n  }\n");
    for (String method : methods) {
      out.append('\n').append(method);
    }
    out.append("}\n");
    return out.toString();
  }

  /** Writes one run's method. */
  private final class RunWriter {
    private final Partition.Run run;
    private final StringBuilder prelude = new StringBuilder();
    private StringBuilder body = new StringBuilder();
    private final StringBuilder epilogue = new StringBuilder();
    private final List<Integer> refinedSteps = new ArrayList<>();
    private final Set<Integer> outputs = new LinkedHashSet<>();
    private final Set<Integer> scratch = new LinkedHashSet<>();

    /** The input column fields the run reads, hoisted into final locals at its entry. */
    private final Set<String> columns = new LinkedHashSet<>();

    /**
     * While rendering the word-at-a-time body of a dense loop: inputs read as valid, and the
     * refinement collects its result bit instead of branching (see {@link #wordFilter}).
     */
    private boolean wordMode;

    RunWriter(Partition.Run run) {
      this.run = run;
    }

    String write() {
      for (int node : run.prelude()) {
        batchNode(node, prelude, run.kind() == Partition.Kind.BATCH);
      }
      if (run.kind() == Partition.Kind.BATCH) {
        for (StageIR.Event event : run.events()) {
          event(event, "    ");
        }
      } else {
        rowsLoop();
      }
      StringBuilder method = new StringBuilder();
      method.append("  boolean run").append(run.index()).append("(StageFrame f$) {\n");
      for (String column : columns) {
        String field = column.substring(0, column.indexOf('$'));
        String type =
            switch (field) {
              case "base", "flatRow" -> "int";
              case "mayHaveNulls" -> "boolean";
              default -> "MemorySegment";
            };
        method
            .append("    final ")
            .append(type)
            .append(' ')
            .append(column)
            .append(" = f$.")
            .append(field)
            .append('[')
            .append(column.substring(column.indexOf('$') + 1))
            .append("];\n");
      }
      method.append(prelude).append(body).append(epilogue);
      method.append("    return true;\n  }\n");
      return method.toString();
    }

    /**
     * The final local holding frame field {@code field} of input column {@code column} for the run,
     * so loops read final locals rather than frame arrays.
     */
    private String column(String field, int column) {
      String name = field + "$" + column;
      columns.add(name);
      return name;
    }

    /**
     * The rows loop over one domain's mask words (change 124.9, design D6). At run entry it
     * chooses, from the batch's exact selection form, a counted loop over the positions of each
     * word for an {@code ALL} selection, or the set-bit loop over each word for a sparse one; both
     * run the same row body. Boolean and validity outputs of the run are built in word locals and
     * stored once per word, and the output null flag is a local. A region whose source would exceed
     * its budget with both loops keeps only the set-bit loop.
     */
    private void rowsLoop() {
      int domain = ir.domainIndex(run.domain());
      // Only the first rows run of a domain sees the input selection: a later run must honour the
      // rows an earlier run's refinement dropped, so it reads the refined mask with the set-bit
      // loop. The first run derives an ALL selection's words from its range, so a frame need not
      // fill the mask of an ALL domain, and writes every word back for the runs and the caller.
      boolean first = firstRunOfDomain();
      boolean dense = denseLoops && first;
      body.append("    final long[] mask$ = f$.mask[").append(domain).append("];\n");
      body.append("    final int end$ = f$.end[").append(domain).append("];\n");
      body.append("    final int words$ = (end$ + 63) >>> 6;\n");
      if (first) {
        body.append("    final boolean dense$ = f$.allSelected[").append(domain).append("];\n");
        body.append("    final int start$ = f$.start[").append(domain).append("];\n");
      }
      for (StageIR.Event event : run.events()) {
        if (event.action() instanceof StageIR.RefineSelection refine
            && !refinedSteps.contains(refine.step())) {
          refinedSteps.add(refine.step());
          body.append("    long s$").append(refine.step()).append(" = 0L;\n");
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
        int output = partition.storageIndex(nodeId);
        body.append("    boolean null$").append(output).append(" = false;\n");
        body.append("    for (int i$")
            .append(output)
            .append(" = 0; i$")
            .append(output)
            .append(" < words$; i$")
            .append(output)
            .append("++) {\n");
        body.append("      VectorOps.storeWord(f$.outValidity[")
            .append(output)
            .append("], i$")
            .append(output)
            .append(", 0L);\n    }\n");
      }
      StringBuilder loopBody = body;
      body = new StringBuilder();
      for (StageIR.Event event : run.events()) {
        event(event, "          ");
      }
      String rowBody = body.toString();
      WordFilter word = dense ? wordFilter() : null;
      String wordBody = null;
      if (word != null) {
        body = new StringBuilder();
        wordMode = true;
        for (StageIR.Event event : run.events()) {
          event(event, "          ");
        }
        wordMode = false;
        wordBody = body.toString();
      }
      body = loopBody;
      body.append("    for (int w$ = 0; w$ < words$; w$++) {\n");
      if (first) {
        body.append(
            "      long sel$ = dense$ ? VectorOps.rangeWord(start$, end$, w$) : mask$[w$];\n");
        body.append(
            "      if (sel$ == 0L) {\n        mask$[w$] = 0L;\n        continue;\n      }\n");
      } else {
        body.append("      long sel$ = mask$[w$];\n");
        body.append("      if (sel$ == 0L) {\n        continue;\n      }\n");
      }
      for (int nodeId : outputs) {
        wordLocals(nodeId, "o", partition.storageIndex(nodeId));
      }
      for (int nodeId : scratch) {
        wordLocals(nodeId, "s", partition.storageIndex(nodeId));
      }
      if (dense) {
        body.append("      if (dense$) {\n");
        if (word != null) {
          wordValidity(word);
          body.append("        long keep$ = 0L;\n");
        }
        body.append("        final int hi$ = Math.min(end$, (w$ << 6) + 64);\n");
        body.append("        for (int row$ = Math.max(start$, w$ << 6); row$ < hi$; row$++) {\n");
        body.append("          final int lane$ = row$ & 63;\n");
        body.append(word != null ? wordBody : rowBody);
        body.append("        }\n");
        if (word != null) {
          body.append("        sel$ &= keep$ & valid$;\n");
          body.append("        s$").append(word.step()).append(" += Long.bitCount(sel$);\n");
        }
        body.append("      }\n");
        // Two guarded blocks rather than an else branch, so a branch-free CASE stays branch-free.
        body.append("      if (!dense$) {\n");
      }
      body.append("        long bits$ = sel$;\n");
      body.append("        while (bits$ != 0L) {\n");
      body.append("          final int lane$ = Long.numberOfTrailingZeros(bits$);\n");
      body.append("          bits$ &= bits$ - 1L;\n");
      body.append("          final int row$ = (w$ << 6) + lane$;\n");
      body.append(rowBody);
      body.append("        }\n");
      if (dense) {
        body.append("      }\n");
      }
      for (int nodeId : outputs) {
        wordStores(nodeId, "o", "f$.outValues", "f$.outValidity", partition.storageIndex(nodeId));
      }
      for (int nodeId : scratch) {
        wordStores(
            nodeId, "s", "f$.scratchValues", "f$.scratchValidity", partition.storageIndex(nodeId));
      }
      body.append("      mask$[w$] = sel$;\n");
      body.append("    }\n");
      for (int nodeId : outputs) {
        int output = partition.storageIndex(nodeId);
        epilogue
            .append("    if (null$")
            .append(output)
            .append(") {\n      f$.outNulls[")
            .append(output)
            .append("] = true;\n    }\n");
      }
      for (int step : refinedSteps) {
        epilogue
            .append("    f$.stepSelected[")
            .append(step)
            .append("] = s$")
            .append(step)
            .append(";\n");
      }
      epilogue.append("    if (f$.failedNode >= 0) {\n      return false;\n    }\n");
      for (int step : refinedSteps) {
        epilogue
            .append("    if (s$")
            .append(step)
            .append(" == 0L) {\n      f$.droppedStep = ")
            .append(step)
            .append(";\n      return false;\n    }\n");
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
    private record WordFilter(int step, Set<Integer> columns, Set<Integer> constants) {}

    /**
     * The word form of this run (change 135.16 cut 1), or {@code null}. It applies when the run is
     * one filter over error-free fixed-width nodes that all propagate nulls, with no projection,
     * scratch value, flat or CASE node: then a row's predicate is valid exactly where every column
     * and constant it reads is valid, so the dense loop computes every row's comparison without a
     * validity branch (a null row's data bytes are in bounds, and an error-free definition has no
     * effect), collects the result bits in a word, and ANDs that word once with the inputs'
     * validity words and the selection, as the build-time kernels' dense loops do. The set-bit loop
     * keeps the per-row form.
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
      Set<Integer> columns = new LinkedHashSet<>();
      Set<Integer> constants = new LinkedHashSet<>();
      for (StageIR.Event event : events.subList(0, events.size() - 1)) {
        if (event.action() instanceof StageIR.RefineSelection) {
          return null;
        }
        StageIR.Node node = ir.nodes().get(event.node());
        if (node.op() != StageIR.Op.CALL
            || node.domain() == StageIR.FLAT
            || guardOwner[node.id()] >= 0
            || node.fallible()
            || node.kernel().nullRule() != NullRule.PROPAGATE
            || node.kernel().errorBehavior() != ErrorBehavior.NEVER
            || !wordValue(node.physicalType())) {
          return null;
        }
        for (int inputId : node.inputs()) {
          StageIR.Node input = ir.nodes().get(inputId);
          if (input.constant()) {
            if (!wordValue(input.physicalType())) {
              return null;
            }
            constants.add(input.slot());
          } else if (input.op() == StageIR.Op.COLUMN
              && input.domain() != StageIR.FLAT
              && wordValue(input.physicalType())) {
            columns.add(input.column());
          } else if (!local.contains(inputId)) {
            return null;
          }
        }
        local.add(node.id());
      }
      StageIR.Node refined = ir.nodes().get(refine.node());
      if (!local.contains(refined.id()) || refined.physicalType() != PhysicalTypeId.BOOL) {
        return null;
      }
      return new WordFilter(refine.step(), columns, constants);
    }

    /** Whether a value of {@code type} is one fixed-width local of a word-form run. */
    private static boolean wordValue(PhysicalTypeId type) {
      return type == PhysicalTypeId.BOOL
          || GeneratedRegionStage.isFixedWidthValue(type) && !wide(type);
    }

    /** The word's validity: every read column's validity word and every constant's validity. */
    private void wordValidity(WordFilter word) {
      body.append("        long valid$ = -1L;\n");
      for (int column : word.columns()) {
        body.append("        if (")
            .append(column("mayHaveNulls", column))
            .append(") {\n          valid$ &= VectorOps.word(")
            .append(column("validity", column))
            .append(", (long) ")
            .append(column("base", column))
            .append(" + ((long) w$ << 6));\n        }\n");
      }
      for (int slot : word.constants()) {
        body.append("        if (!c$.isValid(")
            .append(slot)
            .append(")) {\n          valid$ = 0L;\n        }\n");
      }
    }

    /** The word locals of a stored node: its validity bits and, for a Boolean, its value bits. */
    private void wordLocals(int nodeId, String kind, int index) {
      body.append("      long ").append(kind).append("v$").append(index).append(" = 0L;\n");
      if (ir.nodes().get(nodeId).physicalType() == PhysicalTypeId.BOOL) {
        body.append("      long ").append(kind).append("b$").append(index).append(" = 0L;\n");
      }
    }

    /**
     * Stores a word's collected bits once: lanes the loop did not reach stay zero, as the per-row
     * stores of an all-zero word left them.
     */
    private void wordStores(int nodeId, String kind, String values, String validity, int index) {
      body.append("      VectorOps.storeWord(")
          .append(validity)
          .append('[')
          .append(index)
          .append("], w$, ")
          .append(kind)
          .append("v$")
          .append(index)
          .append(");\n");
      if (ir.nodes().get(nodeId).physicalType() == PhysicalTypeId.BOOL) {
        body.append("      VectorOps.storeWord(")
            .append(values)
            .append('[')
            .append(index)
            .append("], w$, ")
            .append(kind)
            .append("b$")
            .append(index)
            .append(");\n");
      }
    }

    private void event(StageIR.Event event, String indent) {
      if (event.action() instanceof StageIR.WriteColumn) {
        // Projections are written where their node is computed; the partition does not assign
        // actions to runs.
        return;
      }
      if (event.action() instanceof StageIR.RefineSelection refine) {
        refine(refine, indent);
        return;
      }
      StageIR.Node node = ir.nodes().get(event.node());
      if (guardOwner[node.id()] >= 0) {
        return;
      }
      if (node.domain() == StageIR.FLAT) {
        batchNode(node.id(), body, true);
      } else {
        rowNode(node.id(), indent);
      }
    }

    private void rowNode(int nodeId, String indent) {
      StageIR.Node node = ir.nodes().get(nodeId);
      int id = node.id();
      String result = "r$" + id;
      String valid = "m$" + id;
      body.append(declaration(node, result, indent));
      body.append(indent).append("boolean ").append(valid).append(" = false;\n");
      if (node.op() == StageIR.Op.CASE) {
        if (ir.guardedCase(node)) {
          guardedBranches(node, 0, indent);
        } else {
          body.append(selectCase(node, result, valid, indent));
        }
      } else {
        body.append(indent).append("{\n");
        body.append(renderNode(node, result, valid, indent + "  ", true, true));
        body.append(indent).append("}\n");
      }
      store(node, result, valid, indent, "row$");
    }

    /**
     * A branch-free CASE: every branch value is already computed, so a chain of conditional
     * expressions picks value and validity of the first alternative whose WHEN is a valid true.
     */
    private String selectCase(StageIR.Node node, String result, String valid, String indent) {
      List<Integer> inputs = node.inputs();
      StageIR.Node otherwise = ir.nodes().get(inputs.getLast());
      String value = value(otherwise);
      String validity = validity(otherwise);
      for (int i = inputs.size() - 3; i >= 0; i -= 2) {
        StageIR.Node when = ir.nodes().get(inputs.get(i));
        StageIR.Node then = ir.nodes().get(inputs.get(i + 1));
        String matches = "(" + validity(when) + " && " + value(when) + ")";
        value = matches + " ? " + value(then) + " : (" + value + ")";
        validity = matches + " ? " + validity(then) + " : (" + validity + ")";
      }
      return indent + result + " = " + value + ";\n" + indent + valid + " = " + validity + ";\n";
    }

    /**
     * A guarded CASE from alternative {@code alternative} on: the WHEN's nodes, then an {@code
     * if}/{@code else} whose THEN block computes only that branch's nodes, the ELSE innermost. A
     * failing node records its error and continues with the next row, so nodes are numbered in CASE
     * order and the first error follows the scalar CASE order.
     */
    private void guardedBranches(StageIR.Node node, int alternative, String indent) {
      List<Integer> inputs = node.inputs();
      String result = "r$" + node.id();
      String valid = "m$" + node.id();
      int alternatives = (inputs.size() - 1) / 2;
      if (alternative == alternatives) {
        branchNodes(node, inputs.size() - 1, indent);
        StageIR.Node otherwise = ir.nodes().get(inputs.getLast());
        body.append(indent).append(result).append(" = ").append(value(otherwise)).append(";\n");
        body.append(indent).append(valid).append(" = ").append(validity(otherwise)).append(";\n");
        return;
      }
      branchNodes(node, 2 * alternative, indent);
      StageIR.Node when = ir.nodes().get(inputs.get(2 * alternative));
      StageIR.Node then = ir.nodes().get(inputs.get(2 * alternative + 1));
      body.append(indent)
          .append("if (")
          .append(validity(when))
          .append(" && ")
          .append(value(when))
          .append(") {\n");
      branchNodes(node, 2 * alternative + 1, indent + "  ");
      body.append(indent).append("  ").append(result).append(" = ").append(value(then));
      body.append(";\n");
      body.append(indent).append("  ").append(valid).append(" = ").append(validity(then));
      body.append(";\n");
      body.append(indent).append("} else {\n");
      guardedBranches(node, alternative + 1, indent + "  ");
      body.append(indent).append("}\n");
    }

    /** The nodes of a guarded CASE's branch that the CASE itself emits, in node order. */
    private void branchNodes(StageIR.Node node, int branch, String indent) {
      for (int member : ir.caseBranch(node, branch)) {
        if (guardOwner[member] == node.id()) {
          rowNode(member, indent);
        }
      }
    }

    private void batchNode(int nodeId, StringBuilder out, boolean stopOnFailure) {
      StageIR.Node node = ir.nodes().get(nodeId);
      int id = node.id();
      int slot = partition.storageIndex(id);
      String result = "r$" + id;
      String valid = "m$" + id;
      out.append(declaration(node, result, "    "));
      out.append("    boolean ").append(valid).append(" = false;\n");
      if (node.op() == StageIR.Op.CASE) {
        // A flat CASE is classified only when no branch node can fail.
        out.append(selectCase(node, result, valid, "    "));
      } else {
        out.append("    {\n");
        out.append(renderNode(node, result, valid, "      ", false, stopOnFailure));
        out.append("    }\n");
      }
      if (wide(node.physicalType())) {
        out.append("    f$.batchValue[").append(slot).append("] = ").append(result);
        out.append("Low;\n");
        out.append("    f$.batchHigh[").append(slot).append("] = ").append(result);
        out.append("High;\n");
      } else if (node.physicalType() == PhysicalTypeId.BOOL) {
        out.append("    f$.batchValue[")
            .append(slot)
            .append("] = ")
            .append(result)
            .append(" ? 1L : 0L;\n");
      } else if (node.physicalType() == PhysicalTypeId.DOUBLE) {
        out.append("    f$.batchValue[")
            .append(slot)
            .append("] = Double.doubleToRawLongBits(")
            .append(result)
            .append(");\n");
      } else if (node.physicalType() == PhysicalTypeId.FLOAT) {
        out.append("    f$.batchValue[")
            .append(slot)
            .append("] = Float.floatToRawIntBits(")
            .append(result)
            .append(");\n");
      } else {
        out.append("    f$.batchValue[")
            .append(slot)
            .append("] = (long) ")
            .append(result)
            .append(";\n");
      }
      out.append("    f$.batchValid[").append(slot).append("] = ").append(valid).append(";\n");
      int output = outputOf[id];
      if (output >= 0) {
        if (wide(node.physicalType())) {
          out.append("    VectorOps.setInt128(f$.outValues[")
              .append(output)
              .append("], 0L, ")
              .append(result)
              .append("Low, ")
              .append(result)
              .append("High);\n");
        } else if (node.physicalType() == PhysicalTypeId.BOOL) {
          out.append("    VectorOps.setBit(f$.outValues[")
              .append(output)
              .append("], 0L, ")
              .append(result)
              .append(");\n");
        } else {
          out.append("    VectorOps.")
              .append(setter(node))
              .append("(f$.outValues[")
              .append(output)
              .append("], 0L, ")
              .append(result)
              .append(");\n");
        }
        out.append("    VectorOps.setBit(f$.outValidity[")
            .append(output)
            .append("], 0L, ")
            .append(valid)
            .append(");\n");
        out.append("    if (!(")
            .append(valid)
            .append(")) {\n      f$.outNulls[")
            .append(output)
            .append("] = true;\n    }\n");
      }
      if (stopOnFailure) {
        out.append("    if (f$.failedNode >= 0) {\n      return false;\n    }\n");
      }
    }

    private String renderNode(
        StageIR.Node node,
        String result,
        String valid,
        String indent,
        boolean rows,
        boolean stopOnFailure) {
      List<String> arguments = new ArrayList<>();
      List<String> validities = new ArrayList<>();
      NullRule nullRule = node.kernel().nullRule();
      // A string column's offsets are read once per value into a range local, which under the
      // propagating rule is read only for a valid row (change 135.18).
      StringBuilder reads = new StringBuilder();
      for (int k = 0; k < node.inputs().size(); k++) {
        StageIR.Node input = ir.nodes().get(node.inputs().get(k));
        String validity = validity(input);
        String range = "range$" + k;
        if (input.physicalType() == PhysicalTypeId.STRING
            && !input.constant()
            && nullRule != NullRule.NEVER_NULL_INPUT_SENSITIVE) {
          boolean propagate = nullRule == NullRule.PROPAGATE;
          if (propagate) {
            reads.append(indent).append("final boolean valid$").append(k).append(" = ");
            reads.append(validity).append(";\n");
            validity = "valid$" + k;
          }
          reads
              .append(indent)
              .append("final long ")
              .append(range)
              .append(" = ")
              .append(propagate ? validity + " ? " : "")
              .append("VectorOps.utf8Range(")
              .append(column("data", input.column()))
              .append(", ")
              .append(column("offsets", input.column()))
              .append(", ")
              .append(column("base", input.column()))
              .append(", ")
              .append(row(input))
              .append(')')
              .append(propagate ? " : 0L" : "")
              .append(";\n");
        }
        valueArguments(input, arguments, range);
        validities.add(validity);
      }
      if (nullRule == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
        // The null-sensitive rule's definition arguments are the inputs' validity.
        arguments.clear();
        arguments.addAll(validities);
      }
      // A decimal kernel's precision bound and rescaling factor are constants of the stage.
      for (long constant : ir.constants(node)) {
        arguments.add(constant + "L");
      }
      return reads
          + KernelEmitter.render(
              Form.INLINE,
              node.kernel(),
              arguments,
              validities,
              result,
              valid,
              "f$.errors",
              indent,
              failureHandler(node, rows, stopOnFailure));
    }

    private KernelEmitter.FailureHandler failureHandler(
        StageIR.Node node, boolean rows, boolean stopOnFailure) {
      int slot = failSlot[node.id()];
      return failureCall -> {
        StringBuilder out = new StringBuilder();
        out.append("if (f$.errorRow[").append(slot).append("] < 0) {\n");
        out.append("  f$.errorRow[")
            .append(slot)
            .append("] = ")
            .append(rows ? "row$" : "0")
            .append(";\n");
        out.append("  f$.errorFailure[")
            .append(slot)
            .append("] = ")
            .append(failureCall)
            .append(";\n");
        out.append("  if (f$.failedNode < 0 || ")
            .append(slot)
            .append(" < f$.failedNode) {\n    f$.failedNode = ")
            .append(slot)
            .append(";\n  }\n");
        out.append("}\n");
        if (rows) {
          out.append("continue;");
        } else if (stopOnFailure) {
          out.append("return false;");
        }
        return out.toString();
      };
    }

    private void refine(StageIR.RefineSelection refine, String indent) {
      StageIR.Node node = ir.nodes().get(refine.node());
      String valid = validity(node);
      String value = value(node);
      if (run.kind() == Partition.Kind.BATCH) {
        body.append(indent)
            .append("if (!(")
            .append(valid)
            .append(") || !(")
            .append(value)
            .append(")) {\n")
            .append(indent)
            .append("  f$.droppedStep = ")
            .append(refine.step())
            .append(";\n")
            .append(indent)
            .append("  return false;\n")
            .append(indent)
            .append("}\n");
        body.append(indent).append("f$.stepSelected[").append(refine.step()).append("] = 1L;\n");
        return;
      }
      if (wordMode) {
        body.append(indent).append("keep$ |= (").append(value).append(" ? 1L : 0L) << lane$;\n");
        return;
      }
      body.append(indent)
          .append("if (!(")
          .append(valid)
          .append(") || !(")
          .append(value)
          .append(")) {\n")
          .append(indent)
          .append("  sel$ &= ~(1L << lane$);\n")
          .append(indent)
          .append("  continue;\n")
          .append(indent)
          .append("}\n");
      body.append(indent).append("s$").append(refine.step()).append("++;\n");
    }

    /**
     * Writes a projected or scratch node's fixed-width value where it is computed, and collects its
     * validity, and a Boolean's value, into the run's word locals.
     */
    private void store(
        StageIR.Node node, String result, String valid, String indent, String position) {
      Partition.Storage storage = partition.storage(node.id());
      String kind;
      String values;
      if (storage == Partition.Storage.SCRATCH) {
        kind = "s";
        values = "f$.scratchValues";
      } else if (storage == Partition.Storage.OUTPUT) {
        kind = "o";
        values = "f$.outValues";
      } else {
        return;
      }
      int index = partition.storageIndex(node.id());
      if (wide(node.physicalType())) {
        body.append(indent)
            .append("VectorOps.setInt128(")
            .append(values)
            .append('[')
            .append(index)
            .append("], ")
            .append(position)
            .append(", ")
            .append(result)
            .append("Low, ")
            .append(result)
            .append("High);\n");
      } else if (node.physicalType() == PhysicalTypeId.BOOL) {
        body.append(indent)
            .append(kind)
            .append("b$")
            .append(index)
            .append(" |= (")
            .append(result)
            .append(" ? 1L : 0L) << lane$;\n");
      } else {
        body.append(indent)
            .append("VectorOps.")
            .append(setter(node))
            .append('(')
            .append(values)
            .append('[')
            .append(index)
            .append("], ")
            .append(position)
            .append(", ")
            .append(result)
            .append(");\n");
      }
      body.append(indent)
          .append(kind)
          .append("v$")
          .append(index)
          .append(" |= (")
          .append(valid)
          .append(" ? 1L : 0L) << lane$;\n");
      if (storage == Partition.Storage.OUTPUT) {
        body.append(indent)
            .append("null$")
            .append(index)
            .append(" |= !(")
            .append(valid)
            .append(");\n");
      }
    }

    // ---------------------------------------------------------------------------------------
    // Operand expressions.

    /**
     * The definition arguments of input {@code node}; a string column reads its start and length
     * from the {@code range} local {@link #renderNode} declared.
     */
    private void valueArguments(StageIR.Node node, List<String> arguments, String range) {
      switch (node.physicalType()) {
        case BOOL, INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, DOUBLE, FLOAT ->
            arguments.add(value(node));
        case STRING -> {
          if (node.constant()) {
            arguments.add("f$.utf8[" + node.slot() + "]");
            arguments.add("0L");
            arguments.add("c$.utf8Length(" + node.slot() + ")");
          } else {
            arguments.add(column("data", node.column()));
            arguments.add("VectorOps.utf8Start(" + range + ")");
            arguments.add("VectorOps.utf8Length(" + range + ")");
          }
        }
        case INTERNAL_ID -> {
          String at = "(long) " + column("base", node.column()) + " + " + row(node);
          arguments.add("VectorOps.longAt(" + column("tableIds", node.column()) + ", " + at + ")");
          arguments.add("VectorOps.longAt(" + column("idOffsets", node.column()) + ", " + at + ")");
        }
        case INT128, UINT128, INTERVAL -> {
          String[] words = words(node);
          arguments.add(words[0]);
          arguments.add(words[1]);
        }
        case ANY -> {}
        case ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, JSON, LIST, ARRAY, STRUCT, POINTER ->
            throw new IllegalStateException("no generated argument for " + node.physicalType());
      }
    }

    /** The low and high word expressions of a two-word node. */
    private String[] words(StageIR.Node node) {
      if (node.constant()) {
        return new String[] {"c$.longAt(" + node.slot() + ")", "c$.highAt(" + node.slot() + ")"};
      }
      if (node.op() == StageIR.Op.COLUMN) {
        String data = column("data", node.column());
        String at = "(long) " + column("base", node.column()) + " + " + row(node);
        return new String[] {
          "VectorOps.int128LowAt(" + data + ", " + at + ")",
          "VectorOps.int128HighAt(" + data + ", " + at + ")"
        };
      }
      if (node.kernel() != null && node.kernel().definition().isNone()) {
        throw new IllegalStateException("unsupported node rendered: " + StageIR.name(node));
      }
      if (partition.runOf(node.id()) == run.index()) {
        return new String[] {"r$" + node.id() + "Low", "r$" + node.id() + "High"};
      }
      if (partition.storage(node.id()) == Partition.Storage.BATCH) {
        int slot = partition.storageIndex(node.id());
        return new String[] {"f$.batchValue[" + slot + "]", "f$.batchHigh[" + slot + "]"};
      }
      String stored = stored(node)[0];
      return new String[] {
        "VectorOps.int128LowAt(" + stored + ", " + row(node) + ")",
        "VectorOps.int128HighAt(" + stored + ", " + row(node) + ")"
      };
    }

    private String value(StageIR.Node node) {
      if (node.constant()) {
        int slot = node.slot();
        return switch (node.physicalType()) {
          case BOOL -> "c$.booleanAt(" + slot + ")";
          case INT32 -> "c$.intAt(" + slot + ")";
          case INT64 -> "c$.longAt(" + slot + ")";
          case UINT64 -> "c$.longAt(" + slot + ")";
          case UINT32 -> "c$.intAt(" + slot + ")";
          case INT16, UINT16 -> "c$.shortAt(" + slot + ")";
          case INT8, UINT8 -> "c$.byteAt(" + slot + ")";
          case DOUBLE -> "c$.doubleAt(" + slot + ")";
          case FLOAT -> "c$.floatAt(" + slot + ")";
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
              throw new IllegalStateException("no literal value for " + node.physicalType());
        };
      }
      if (node.op() == StageIR.Op.COLUMN) {
        int column = node.column();
        String at = "(long) " + column("base", column) + " + " + row(node);
        String data = column("data", column);
        return switch (node.physicalType()) {
          case BOOL -> "VectorOps.bit(" + data + ", " + at + ")";
          case INT32 -> "VectorOps.intAt(" + data + ", " + at + ")";
          case INT64 -> "VectorOps.longAt(" + data + ", " + at + ")";
          case UINT64 -> "VectorOps.longAt(" + data + ", " + at + ")";
          case UINT32 -> "VectorOps.intAt(" + data + ", " + at + ")";
          case INT16, UINT16 -> "VectorOps.shortAt(" + data + ", " + at + ")";
          case INT8, UINT8 -> "VectorOps.byteAt(" + data + ", " + at + ")";
          case DOUBLE -> "VectorOps.doubleAt(" + data + ", " + at + ")";
          case FLOAT -> "VectorOps.floatAt(" + data + ", " + at + ")";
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
              throw new IllegalStateException("no column value for " + node.physicalType());
        };
      }
      if (node.kernel() != null && node.kernel().definition().isNone()) {
        throw new IllegalStateException("unsupported node rendered: " + StageIR.name(node));
      }
      boolean local = partition.runOf(node.id()) == run.index();
      if (local) {
        return "r$" + node.id();
      }
      if (partition.storage(node.id()) == Partition.Storage.BATCH) {
        int slot = partition.storageIndex(node.id());
        return switch (node.physicalType()) {
          case BOOL -> "(f$.batchValue[" + slot + "] != 0L)";
          case INT32 -> "((int) f$.batchValue[" + slot + "])";
          case INT64 -> "f$.batchValue[" + slot + "]";
          case UINT64 -> "f$.batchValue[" + slot + "]";
          case UINT32 -> "((int) f$.batchValue[" + slot + "])";
          case INT16, UINT16 -> "((short) f$.batchValue[" + slot + "])";
          case INT8, UINT8 -> "((byte) f$.batchValue[" + slot + "])";
          // Floating batch values are held as raw bits.
          case DOUBLE -> "Double.longBitsToDouble(f$.batchValue[" + slot + "])";
          case FLOAT -> "Float.intBitsToFloat((int) f$.batchValue[" + slot + "])";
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
              throw new IllegalStateException("no batch value for " + node.physicalType());
        };
      }
      String[] stored = stored(node);
      return switch (node.physicalType()) {
        case BOOL -> "VectorOps.bit(" + stored[0] + ", " + row(node) + ")";
        case INT32 -> "VectorOps.intAt(" + stored[0] + ", " + row(node) + ")";
        case INT64 -> "VectorOps.longAt(" + stored[0] + ", " + row(node) + ")";
        case UINT64 -> "VectorOps.longAt(" + stored[0] + ", " + row(node) + ")";
        case UINT32 -> "VectorOps.intAt(" + stored[0] + ", " + row(node) + ")";
        case INT16, UINT16 -> "VectorOps.shortAt(" + stored[0] + ", " + row(node) + ")";
        case INT8, UINT8 -> "VectorOps.byteAt(" + stored[0] + ", " + row(node) + ")";
        case DOUBLE -> "VectorOps.doubleAt(" + stored[0] + ", " + row(node) + ")";
        case FLOAT -> "VectorOps.floatAt(" + stored[0] + ", " + row(node) + ")";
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
            throw new IllegalStateException("no stored value for " + node.physicalType());
      };
    }

    private String validity(StageIR.Node node) {
      if (wordMode) {
        // A word-form run applies its leaves' validity once per word (wordValidity).
        return "true";
      }
      if (node.constant()) {
        return "c$.isValid(" + node.slot() + ")";
      }
      if (node.op() == StageIR.Op.COLUMN) {
        int column = node.column();
        return "(!"
            + column("mayHaveNulls", column)
            + " || VectorOps.bit("
            + column("validity", column)
            + ", (long) "
            + column("base", column)
            + " + "
            + row(node)
            + "))";
      }
      boolean local = partition.runOf(node.id()) == run.index();
      if (local) {
        return "m$" + node.id();
      }
      if (partition.storage(node.id()) == Partition.Storage.BATCH) {
        return "f$.batchValid[" + partition.storageIndex(node.id()) + "]";
      }
      return "VectorOps.bit(" + stored(node)[1] + ", " + row(node) + ")";
    }

    /** The read row expression: the loop's row, or the flat row of a flat input. */
    private String row(StageIR.Node node) {
      if (node.domain() == StageIR.FLAT) {
        if (node.op() == StageIR.Op.COLUMN) {
          return column("flatRow", node.column());
        }
        throw new IllegalStateException("flat node is not a column: " + StageIR.name(node));
      }
      return "row$";
    }

    private String[] stored(StageIR.Node node) {
      int index = partition.storageIndex(node.id());
      return switch (partition.storage(node.id())) {
        case SCRATCH ->
            new String[] {"f$.scratchValues[" + index + "]", "f$.scratchValidity[" + index + "]"};
        case OUTPUT ->
            new String[] {"f$.outValues[" + index + "]", "f$.outValidity[" + index + "]"};
        case LEAF, REGISTER, BATCH ->
            throw new IllegalStateException("n" + node.id() + " is not stored");
      };
    }
  }

  /**
   * The declaration of a node's result local: one local of its Java type, or the {@code Low} and
   * {@code High} words of a two-word value, which the kernel emitter assigns.
   */
  private static String declaration(StageIR.Node node, String result, String indent) {
    if (wide(node.physicalType())) {
      return indent + "long " + result + "Low = 0L;\n" + indent + "long " + result + "High = 0L;\n";
    }
    return indent
        + resultType(node.physicalType())
        + " "
        + result
        + " = "
        + defaultValue(node.physicalType())
        + ";\n";
  }

  /** Whether values of {@code type} are two {@code long} words. */
  private static boolean wide(PhysicalTypeId type) {
    return type == PhysicalTypeId.INT128
        || type == PhysicalTypeId.UINT128
        || type == PhysicalTypeId.INTERVAL;
  }

  /** The {@code VectorOps} store of a fixed-width, non-Boolean node at its physical width. */
  private static String setter(StageIR.Node node) {
    return switch (node.physicalType()) {
      case INT32 -> "setInt";
      case INT64 -> "setLong";
      case UINT64 -> "setLong";
      case UINT32 -> "setInt";
      case INT16, UINT16 -> "setShort";
      case INT8, UINT8 -> "setByte";
      case DOUBLE -> "setDouble";
      case FLOAT -> "setFloat";
      case BOOL,
          ANY,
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
          throw new IllegalStateException("no generated store for " + node.physicalType());
    };
  }

  private static String resultType(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> "boolean";
      case INT32 -> "int";
      case INT64 -> "long";
      case UINT32 -> "int";
      case UINT64 -> "long";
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
          throw new IllegalStateException("no generated result type for " + type);
    };
  }

  private static String defaultValue(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> "false";
      case INT32 -> "0";
      case INT64 -> "0L";
      case UINT32 -> "0";
      case UINT64 -> "0L";
      case INT16, UINT16 -> "(short) 0";
      case INT8, UINT8 -> "(byte) 0";
      case DOUBLE -> "0.0";
      case FLOAT -> "0.0f";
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
          throw new IllegalStateException("no generated default for " + type);
    };
  }
}
