package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Variant 1, the tuned vectorized interpreter: one kernel call per operator per batch, intermediate
 * vectors allocated once per plan and reused, selections refined in place, no allocation per batch.
 *
 * <p>Each operator's kernel is the {@link JavaEmitter} stage of that operator alone, over column
 * leaves (and literal leaves in constant slots). Kernels are compiled once per distinct source and
 * shared by every interpreter in the JVM, which models change 105's build-time generated
 * interpreter: one kernel definition, no per-query compilation. A conjunction refines one selection
 * term by term; a {@code CASE} evaluates each branch only on the rows that take it.
 *
 * <p>The memory-bound drivers materialize, as a vectorized engine does: {@code CSR} copies each
 * selected source's edge range into dense chunk vectors of at most one batch capacity, then runs
 * the kernels over the chunk; {@code PROBE} probes once per batch into a match selection and a
 * build-row vector, gathers the build-side columns to the probe rows, then runs the kernels over
 * the matches.
 */
final class Interpreter implements Evaluator {
  private static final Map<String, FusedStage> KERNELS = new ConcurrentHashMap<>();
  private static int nextKernelId;

  private final Stage stage;
  private final StagePlan plan;
  private final int capacity;
  private final Node root;
  private final Selection scratch;
  private final Column[] gathered;
  private final int[] errorRow;
  private final int[] chunkEdges;
  private final long[] buildRow;
  private Batch batch;
  private boolean noNulls;
  private int rowCount;
  private boolean failed;
  private boolean chunked;
  private final Kernel rootCopy;
  private Output lastOutput;
  private Selection outputSelection;

  Interpreter(Stage stage, KernelForm form, Arena arena, int capacity) {
    this.plan = new StagePlan(stage);
    this.stage = plan.stage;
    this.capacity = capacity;
    this.scratch = new Selection(capacity);
    this.errorRow = new int[plan.nodeCount()];
    this.gathered = new Column[plan.columnCount];
    if (this.stage.driver() != Stage.Driver.ROWS) {
      for (Expr node : plan.nodes) {
        if (node instanceof Expr.Col col && col.inner() && gathered[col.column()] == null) {
          gathered[col.column()] = Column.allocate(arena, col.type(), col.scale(), 0, capacity);
        }
      }
    }
    this.chunkEdges = this.stage.driver() == Stage.Driver.CSR ? new int[capacity] : null;
    this.buildRow = this.stage.driver() == Stage.Driver.PROBE ? new long[capacity] : null;
    this.root = build(this.stage.expr(), form, arena);
    if (this.stage.driver() == Stage.Driver.CSR) {
      for (Expr node : plan.nodes) {
        if (node instanceof Expr.Col col && !col.inner()) {
          throw new IllegalArgumentException("a CSR predicate reads edge columns only");
        }
      }
    }
    boolean identity = root.kernel == null && !(root.expr instanceof Expr.Case);
    this.rootCopy =
        this.stage.kind() == Stage.Kind.PROJECT && identity
            ? copyKernel(root.expr, root, form)
            : null;
  }

  /** The plan of one node: its kernel, its reused result vector, and its scratch selections. */
  private static final class Node {
    final Expr expr;
    final int number;
    final Node[] children;
    Column vector;
    Kernel kernel;
    Kernel[] copies;
    Selection[] taken;
    Selection remaining;

    Node(Expr expr, int number, Node[] children) {
      this.expr = expr;
      this.number = number;
      this.children = children;
    }
  }

  /**
   * One compiled kernel and its reused arguments; {@code inputs[i]} feeds kernel column {@code i}.
   */
  private static final class Kernel {
    final FusedStage stage;
    final StageArgs args;
    final Node[] inputs;
    final int errorSlot;

    Kernel(FusedStage stage, StagePlan plan, Node[] inputs, int errorSlot) {
      this.stage = stage;
      this.args = new StageArgs(plan.columnCount, plan.constants.clone(), plan.nodeCount());
      this.inputs = inputs;
      this.errorSlot = errorSlot;
    }
  }

  private Node build(Expr expr, KernelForm form, Arena arena) {
    int number = plan.number(expr);
    return switch (expr) {
      case Expr.Col col -> new Node(expr, number, new Node[0]);
      case Expr.Lit lit -> new Node(expr, number, new Node[0]);
      case Expr.Arith arith -> {
        Node[] children = {build(arith.left(), form, arena), build(arith.right(), form, arena)};
        Node node = new Node(expr, number, children);
        Expr kernelRoot =
            new Expr.Arith(
                arith.op(),
                leaf(arith.left(), 0),
                leaf(arith.right(), countColumns(arith.left())),
                arith.type(),
                arith.scale());
        node.kernel = kernel(Stage.project(kernelRoot), form, children);
        node.vector = Column.allocate(arena, arith.type(), arith.scale(), 0, capacity);
        yield node;
      }
      case Expr.Rescale rescale -> {
        Node[] children = {build(rescale.input(), form, arena)};
        Node node = new Node(expr, number, children);
        Expr kernelRoot = new Expr.Rescale(leaf(rescale.input(), 0), rescale.scale());
        node.kernel = kernel(Stage.project(kernelRoot), form, children);
        node.vector = Column.allocate(arena, Type.DEC64, rescale.scale(), 0, capacity);
        yield node;
      }
      case Expr.Cmp cmp -> {
        Node[] children = {build(cmp.left(), form, arena), build(cmp.right(), form, arena)};
        Node node = new Node(expr, number, children);
        Expr kernelRoot =
            new Expr.Cmp(
                cmp.op(), leaf(cmp.left(), 0), leaf(cmp.right(), countColumns(cmp.left())));
        node.kernel = kernel(Stage.filter(kernelRoot), form, children);
        yield node;
      }
      case Expr.And and -> {
        Node[] children = new Node[and.terms().size()];
        for (int i = 0; i < children.length; i++) {
          children[i] = build(and.terms().get(i), form, arena);
        }
        yield new Node(expr, number, children);
      }
      case Expr.Case c -> {
        int branches = c.whens().size();
        Node[] children = new Node[2 * branches + 1];
        for (int i = 0; i < branches; i++) {
          children[2 * i] = build(c.whens().get(i), form, arena);
          children[2 * i + 1] = build(c.thens().get(i), form, arena);
        }
        children[2 * branches] = build(c.otherwise(), form, arena);
        Node node = new Node(expr, number, children);
        node.copies = new Kernel[branches + 1];
        for (int i = 0; i <= branches; i++) {
          Expr value = i < branches ? c.thens().get(i) : c.otherwise();
          Node source = children[i < branches ? 2 * i + 1 : 2 * branches];
          node.copies[i] = copyKernel(value, source, form);
        }
        node.taken = new Selection[branches];
        for (int i = 0; i < branches; i++) {
          node.taken[i] = new Selection(capacity);
        }
        node.remaining = new Selection(capacity);
        node.vector = Column.allocate(arena, c.type(), c.scale(), 0, capacity);
        yield node;
      }
    };
  }

  /** A kernel leaf for an operand: literals stay literals, everything else becomes a column. */
  private static Expr leaf(Expr operand, int column) {
    if (operand instanceof Expr.Lit) {
      return operand;
    }
    return new Expr.Col(column, operand.type(), operand.scale(), false);
  }

  private static int countColumns(Expr operand) {
    return operand instanceof Expr.Lit ? 0 : 1;
  }

  private Kernel copyKernel(Expr value, Node source, KernelForm form) {
    if (value instanceof Expr.Lit) {
      return kernel(Stage.project(value), form, new Node[0]);
    }
    return kernel(Stage.project(leaf(value, 0)), form, new Node[] {source});
  }

  private Kernel kernel(Stage kernelStage, KernelForm form, Node[] children) {
    StagePlan kernelPlan = new StagePlan(kernelStage);
    String key = JavaEmitter.emit(kernelPlan, "K", form, false);
    FusedStage compiled =
        KERNELS.computeIfAbsent(
            key,
            ignored -> {
              String name = "Kernel" + kernelId();
              return SourceCompiler.compile(name, JavaEmitter.emit(kernelPlan, name, form, false));
            });
    int inputCount = 0;
    for (Node child : children) {
      if (!(child.expr instanceof Expr.Lit)) {
        inputCount++;
      }
    }
    Node[] inputs = new Node[inputCount];
    int next = 0;
    for (Node child : children) {
      if (!(child.expr instanceof Expr.Lit)) {
        inputs[next++] = child;
      }
    }
    return new Kernel(compiled, kernelPlan, inputs, kernelPlan.number(kernelPlan.stage.expr()));
  }

  private static synchronized int kernelId() {
    return nextKernelId++;
  }

  @Override
  public int run(Batch batch, Output output) {
    this.batch = batch;
    boolean batchNoNulls = true;
    for (int column : plan.columns) {
      batchNoNulls &= batch.columns[column].noNulls;
    }
    noNulls = batchNoNulls;
    java.util.Arrays.fill(errorRow, -1);
    failed = false;
    int result =
        switch (stage.driver()) {
          case ROWS -> runRows(output);
          case CSR -> runCsr();
          case PROBE -> runProbe();
        };
    for (int node = 0; node < errorRow.length; node++) {
      if (errorRow[node] >= 0) {
        throw new EvaluationException(node, errorRow[node]);
      }
    }
    return result;
  }

  private int runRows(Output output) {
    rowCount = batch.rowCount;
    chunked = false;
    switch (stage.kind()) {
      case FILTER -> {
        if (output != lastOutput) {
          lastOutput = output;
          outputSelection = new Selection(output.positions, new long[0]);
        }
        Selection result = outputSelection;
        filter(root, batch.selection, result);
        return failed ? 0 : result.count;
      }
      case COUNT -> {
        filter(root, batch.selection, scratch);
        return failed ? 0 : scratch.count;
      }
      case PROJECT -> {
        Column out = output.column;
        out.noNulls = noNulls;
        if (rootCopy == null) {
          root.vector = out;
          value(root, batch.selection);
        } else {
          runKernel(rootCopy, root.number, batch.selection, out, null);
        }
        return 0;
      }
    }
    throw new IllegalStateException("stage kind " + stage.kind());
  }

  private int runCsr() {
    chunked = true;
    Selection sources = batch.selection;
    int total = 0;
    int fill = 0;
    int n = batch.rowCount;
    int sourceIndex = 0;
    int k = 0;
    long word = sources.kind == Selection.BITMASK ? sources.words[0] : 0L;
    int wordIndex = 0;
    while (true) {
      int source;
      if (sources.kind == Selection.ALL) {
        if (sourceIndex >= n) {
          break;
        }
        source = sourceIndex++;
      } else if (sources.kind == Selection.INDEXED) {
        if (k >= sources.count) {
          break;
        }
        source = sources.positions[k++];
      } else {
        while (word == 0L && ++wordIndex < (n + 63) >>> 6) {
          word = sources.words[wordIndex];
        }
        if (word == 0L) {
          break;
        }
        source = (wordIndex << 6) + Long.numberOfTrailingZeros(word);
        word &= word - 1L;
      }
      Column sourceIds = batch.columns[stage.keyColumn()];
      if (!noNulls && !Mem.bit(sourceIds.validity, sourceIds.offset + source)) {
        continue;
      }
      long node = Mem.i64(sourceIds.data, sourceIds.offset + source);
      long begin = Mem.i64(batch.csrOffsets, node);
      long end = Mem.i64(batch.csrOffsets, node + 1);
      while (begin < end) {
        int take = (int) Math.min(end - begin, capacity - fill);
        gatherRange(begin, fill, take);
        for (int i = 0; i < take; i++) {
          chunkEdges[fill + i] = (int) (begin + i);
        }
        fill += take;
        begin += take;
        if (fill == capacity) {
          total += evaluateChunk(fill);
          fill = 0;
        }
      }
    }
    if (fill > 0) {
      total += evaluateChunk(fill);
    }
    return total;
  }

  private void gatherRange(long begin, int fill, int take) {
    for (int column = 0; column < gathered.length; column++) {
      Column target = gathered[column];
      if (target == null) {
        continue;
      }
      Column source = batch.columns[column];
      int width = source.type.width;
      MemorySegment.copy(
          source.data,
          (source.offset + begin) * width,
          target.data,
          (long) fill * width,
          (long) take * width);
      if (!noNulls) {
        for (int i = 0; i < take; i++) {
          Mem.setBit(
              target.validity, fill + i, Mem.bit(source.validity, source.offset + begin + i));
        }
      }
    }
  }

  private int evaluateChunk(int rows) {
    rowCount = rows;
    failed = false;
    scratch.setAll(rows);
    Selection all = chunkAll;
    all.setAll(rows);
    filter(root, all, scratch);
    return failed ? 0 : scratch.count;
  }

  private final Selection chunkAll = new Selection(0);

  private int runProbe() {
    chunked = false;
    rowCount = batch.rowCount;
    Selection probe = batch.selection;
    Column keys = batch.columns[stage.keyColumn()];
    Selection matched = scratch;
    int m = 0;
    int n = batch.rowCount;
    MemorySegment hashKeys = batch.hashKeys;
    MemorySegment hashRows = batch.hashRows;
    long mask = batch.hashMask;
    int selected = probe.kind == Selection.ALL ? n : probe.count;
    int wordIndex = -1;
    long word = 0L;
    for (int k = 0; k < selected; k++) {
      int row;
      if (probe.kind == Selection.ALL) {
        row = k;
      } else if (probe.kind == Selection.INDEXED) {
        row = probe.positions[k];
      } else {
        while (word == 0L) {
          word = probe.words[++wordIndex];
        }
        row = (wordIndex << 6) + Long.numberOfTrailingZeros(word);
        word &= word - 1L;
      }
      if (!noNulls && !Mem.bit(keys.validity, keys.offset + row)) {
        continue;
      }
      long key = Mem.i64(keys.data, keys.offset + row);
      if (key == Batch.EMPTY_KEY) {
        continue;
      }
      long slot = Kernels.hash(key) & mask;
      while (true) {
        long slotKey = Mem.i64(hashKeys, slot);
        if (slotKey == key) {
          matched.positions[m++] = row;
          buildRow[row] = Mem.i64(hashRows, slot);
          break;
        }
        if (slotKey == Batch.EMPTY_KEY) {
          break;
        }
        slot = (slot + 1L) & mask;
      }
    }
    matched.kind = Selection.INDEXED;
    matched.count = m;
    for (int column = 0; column < gathered.length; column++) {
      Column target = gathered[column];
      if (target == null) {
        continue;
      }
      Column source = batch.columns[column];
      for (int i = 0; i < m; i++) {
        int row = matched.positions[i];
        long from = source.offset + buildRow[row];
        switch (source.type) {
          case DOUBLE -> Mem.setF64(target.data, row, Mem.f64(source.data, from));
          case DEC128 ->
              Mem.set128(
                  target.data, row, Mem.hi128(source.data, from), Mem.lo128(source.data, from));
          default -> Mem.setI64(target.data, row, Mem.i64(source.data, from));
        }
        if (!noNulls) {
          Mem.setBit(target.validity, row, Mem.bit(source.validity, from));
        }
      }
    }
    filter(root, matched, matched);
    return failed ? 0 : matched.count;
  }

  /** The current vector of a value node. */
  private Column vectorOf(Node node) {
    if (node.expr instanceof Expr.Col col) {
      return col.inner() ? gathered[col.column()] : batch.columns[col.column()];
    }
    return node.vector;
  }

  private void value(Node node, Selection selection) {
    switch (node.expr) {
      case Expr.Col col -> {}
      case Expr.Lit lit -> {}
      case Expr.Arith arith -> {
        evaluateInputs(node, selection);
        if (!failed) {
          runKernel(node.kernel, node.number, selection, node.vector, null);
        }
      }
      case Expr.Rescale rescale -> {
        evaluateInputs(node, selection);
        if (!failed) {
          runKernel(node.kernel, node.number, selection, node.vector, null);
        }
      }
      case Expr.Case c -> caseValue(node, c, selection);
      case Expr.Cmp cmp -> throw new IllegalStateException("predicate as value");
      case Expr.And and -> throw new IllegalStateException("predicate as value");
    }
  }

  private void evaluateInputs(Node node, Selection selection) {
    for (Node child : node.children) {
      value(child, selection);
      if (failed) {
        return;
      }
    }
  }

  /** Refines {@code input} by the predicate into {@code output} (which may be {@code input}). */
  private void filter(Node node, Selection input, Selection output) {
    switch (node.expr) {
      case Expr.Cmp cmp -> {
        evaluateInputs(node, input);
        if (failed) {
          return;
        }
        int count = runKernel(node.kernel, node.number, input, null, output.positions);
        output.kind = Selection.INDEXED;
        output.count = count;
      }
      case Expr.And and -> {
        filter(node.children[0], input, output);
        for (int i = 1; i < node.children.length && !failed && output.count > 0; i++) {
          filter(node.children[i], output, output);
        }
      }
      default -> throw new IllegalStateException("value as predicate: " + node.expr);
    }
  }

  private void caseValue(Node node, Expr.Case c, Selection selection) {
    int branches = c.whens().size();
    Selection current = selection;
    for (int i = 0; i < branches; i++) {
      Selection taken = node.taken[i];
      filter(node.children[2 * i], current, taken);
      if (failed) {
        return;
      }
      if (taken.count > 0) {
        Node then = node.children[2 * i + 1];
        value(then, taken);
        if (failed) {
          return;
        }
        runKernel(node.copies[i], node.number, taken, node.vector, null);
      }
      minus(current, taken, node.remaining);
      current = node.remaining;
      if (current.count == 0) {
        return;
      }
    }
    Node otherwise = node.children[2 * branches];
    value(otherwise, current);
    if (!failed) {
      runKernel(node.copies[branches], node.number, current, node.vector, null);
    }
  }

  /**
   * {@code into = from − taken}, ordered; {@code taken ⊆ from} is INDEXED; {@code into} may be
   * {@code from}.
   */
  private void minus(Selection from, Selection taken, Selection into) {
    int t = 0;
    int out = 0;
    int[] removed = taken.positions;
    int removedCount = taken.count;
    int[] target = into.positions;
    switch (from.kind) {
      case Selection.ALL -> {
        for (int row = 0; row < from.count; row++) {
          if (t < removedCount && removed[t] == row) {
            t++;
          } else {
            target[out++] = row;
          }
        }
      }
      case Selection.INDEXED -> {
        int[] source = from.positions;
        for (int k = 0; k < from.count; k++) {
          int row = source[k];
          if (t < removedCount && removed[t] == row) {
            t++;
          } else {
            target[out++] = row;
          }
        }
      }
      default -> {
        int words = (rowCount + 63) >>> 6;
        for (int w = 0; w < words; w++) {
          long bits = from.words[w];
          while (bits != 0L) {
            int row = (w << 6) + Long.numberOfTrailingZeros(bits);
            bits &= bits - 1L;
            if (t < removedCount && removed[t] == row) {
              t++;
            } else {
              target[out++] = row;
            }
          }
        }
      }
    }
    into.kind = Selection.INDEXED;
    into.count = out;
  }

  private int runKernel(
      Kernel kernel, int node, Selection selection, Column out, int[] outPositions) {
    StageArgs args = kernel.args;
    Node[] inputs = kernel.inputs;
    for (int i = 0; i < inputs.length; i++) {
      Column input = vectorOf(inputs[i]);
      args.data[i] = input.data;
      args.validity[i] = input.validity;
      args.rowOffset[i] = input.offset;
    }
    args.noNulls = noNulls;
    args.rowCount = rowCount;
    args.selKind = selection.kind;
    args.selCount = selection.count;
    args.selPositions = selection.positions;
    args.selWords = selection.words;
    args.outPositions = outPositions;
    if (out != null) {
      args.outData = out.data;
      args.outValidity = out.validity;
      args.outOffset = out.offset;
    }
    int slot = kernel.errorSlot;
    args.errorRow[slot] = -1;
    int count = kernel.stage.run(args);
    int row = args.errorRow[slot];
    if (row >= 0) {
      int reported = chunked ? chunkEdges[row] : row;
      if (errorRow[node] < 0) {
        errorRow[node] = reported;
      }
      failed = true;
    }
    return count;
  }
}
