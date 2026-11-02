package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * The expression grid of change 104: named cells, each a stage plus deterministic batches.
 *
 * <p>A cell name is {@code shape:TYPE:dK:sP:nP:sel:ws:eE}:
 *
 * <ul>
 *   <li>{@code shape}: {@code arith} (projection of an operator chain of depth K), {@code filter}
 *       (the chain compared with its P % quantile), {@code lin} and {@code linf} (the same with a
 *       chain of only ADD and SUB of columns, which variant 3 vectorizes at every depth), {@code
 *       conj} (K comparisons ANDed, P % together), {@code case} (K branches), {@code classA} and
 *       {@code classB} (the change 103 class A and B predicate shapes; P is class A's time window),
 *       {@code csr} (the class A predicate per edge of random sources), {@code probe} (the class B
 *       predicate per hash match);
 *   <li>{@code TYPE}: the value type of {@code arith}, {@code filter}, {@code conj}, {@code case};
 *   <li>{@code nP}: P % nulls in every column;
 *   <li>{@code sel}: {@code all}; {@code idxP} (INDEXED) or {@code bitsP} (BITMASK) selecting P %
 *       of the rows, half when P is omitted; or {@code mix}, batches cycling through all rows and
 *       BITMASK selections of 1, 10, and 50 % (four batches at least), the per-batch switching
 *       case;
 *   <li>{@code ws}: {@code cache} (one batch, or one small graph or table, reused: L1/L2) or {@code
 *       mem} (batches or graph spanning the memory budget: main memory);
 *   <li>{@code eE}: overflowing rows, {@code e0} none, {@code e1} one per batch (rare), {@code e10}
 *       10 % of rows (frequent); {@code INT64} chains only.
 * </ul>
 *
 * <p>Chains alternate ADD and SUB of a new column with a third step: {@code INT64}/{@code DOUBLE}
 * multiply by 3, {@code DEC64} multiplies by 1.08 and rescales back to scale 2 (checked arithmetic
 * plus decimal scaling), {@code DEC128} adds; {@code TIMESTAMP} chains add and subtract {@code
 * INTERVAL} columns.
 */
public final class Grid {
  public static final int BATCH_ROWS = 2048;

  /** The memory budget of a {@code mem} working set in the session; tests pass a small one. */
  public static final long SESSION_MEMORY_BYTES = 256L << 20;

  static final long YEAR_START = 1_704_067_200_000_000L;
  static final long YEAR_MICROS = 366L * 86_400_000_000L;
  static final long HOUR_MICROS = 3_600_000_000L;

  /**
   * Every cell the session measures. Variant applicability comes from {@link Variant#supports}; the
   * kernel-form, {@code -XX:-UseSuperWord}, and cold-path subsets are listed by {@link GridPlan}.
   */
  public static final List<String> CELLS =
      List.of(
          // depth 1-16 per type, projection, in cache
          "arith:INT64:d1:s100:n0:all:cache:e0",
          "arith:INT64:d4:s100:n0:all:cache:e0",
          "arith:INT64:d16:s100:n0:all:cache:e0",
          "arith:DOUBLE:d1:s100:n0:all:cache:e0",
          "arith:DOUBLE:d4:s100:n0:all:cache:e0",
          "arith:DOUBLE:d16:s100:n0:all:cache:e0",
          "arith:DEC64:d1:s100:n0:all:cache:e0",
          "arith:DEC64:d4:s100:n0:all:cache:e0",
          "arith:DEC64:d16:s100:n0:all:cache:e0",
          "arith:DEC128:d1:s100:n0:all:cache:e0",
          "arith:DEC128:d4:s100:n0:all:cache:e0",
          "arith:DEC128:d16:s100:n0:all:cache:e0",
          "arith:TIMESTAMP:d1:s100:n0:all:cache:e0",
          "arith:TIMESTAMP:d4:s100:n0:all:cache:e0",
          "arith:TIMESTAMP:d16:s100:n0:all:cache:e0",
          // selectivity of a depth-4 filter
          "filter:INT64:d4:s0.1:n0:all:cache:e0",
          "filter:INT64:d4:s1:n0:all:cache:e0",
          "filter:INT64:d4:s10:n0:all:cache:e0",
          "filter:INT64:d4:s50:n0:all:cache:e0",
          "filter:INT64:d4:s100:n0:all:cache:e0",
          "filter:DOUBLE:d4:s10:n0:all:cache:e0",
          "filter:DEC64:d4:s10:n0:all:cache:e0",
          "filter:TIMESTAMP:d4:s10:n0:all:cache:e0",
          // nulls (the null sweep of SWEEP_CELLS covers DOUBLE)
          "arith:INT64:d4:s100:n50:all:cache:e0",
          "filter:INT64:d4:s10:n50:all:cache:e0",
          // main-memory working set (the working-set sweep covers ADD/SUB chains)
          "arith:INT64:d4:s100:n0:all:mem:e0",
          "arith:DOUBLE:d4:s100:n0:all:mem:e0",
          "filter:INT64:d4:s10:n0:all:mem:e0",
          // conjunctions 1-6 at 10 % together
          "conj:INT64:d1:s10:n0:all:cache:e0",
          "conj:INT64:d2:s10:n0:all:cache:e0",
          "conj:INT64:d3:s10:n0:all:cache:e0",
          "conj:INT64:d4:s10:n0:all:cache:e0",
          "conj:INT64:d5:s10:n0:all:cache:e0",
          "conj:INT64:d6:s10:n0:all:cache:e0",
          "conj:DOUBLE:d4:s10:n0:all:cache:e0",
          // CASE 2-5 branches
          "case:INT64:d2:s100:n0:all:cache:e0",
          "case:INT64:d3:s100:n0:all:cache:e0",
          "case:INT64:d4:s100:n0:all:cache:e0",
          "case:INT64:d5:s100:n0:all:cache:e0",
          "case:DEC64:d3:s100:n0:all:cache:e0",
          // change 103 class A and B shapes
          "classA:DEC64:d0:s1:n0:all:cache:e0",
          "classA:DEC64:d0:s10:n0:all:cache:e0",
          "classA:DEC64:d0:s10:n0:all:mem:e0",
          "classB:DEC64:d0:s100:n0:all:cache:e0",
          "classB:DEC64:d0:s100:n0:all:mem:e0",
          // memory-bound shapes
          "csr:DEC64:d0:s10:n0:all:cache:e0",
          "csr:DEC64:d0:s10:n0:all:mem:e0",
          "csr:DEC64:d0:s10:n0:idx:mem:e0",
          "probe:DEC64:d0:s100:n0:all:cache:e0",
          "probe:DEC64:d0:s100:n0:all:mem:e0",
          // error-order protocol, rare and frequent errors (e0 control: arith INT64 d4 above)
          "arith:INT64:d4:s100:n0:all:cache:e1",
          "arith:INT64:d4:s100:n0:all:cache:e10",
          "filter:INT64:d4:s10:n0:all:cache:e1",
          "filter:INT64:d4:s10:n0:all:cache:e10");

  /**
   * The adaptivity sweeps: two-axis grids across the boundaries where the best variant is expected
   * to change, so a decision rule can be fitted on facts known when it is taken (design D8, kill
   * criterion K7). Measured in variants 1-3, and {@link Variant#ADAPTIVE} on the {@code mix} cells.
   *
   * <ul>
   *   <li>depth × selection form and density, on vectorizable ADD/SUB chains;
   *   <li>nulls × depth, on {@code DOUBLE} chains;
   *   <li>working set × depth;
   *   <li>per-batch switching: selection density changing from batch to batch.
   * </ul>
   */
  public static final List<String> SWEEP_CELLS = sweepCells();

  private static List<String> sweepCells() {
    List<String> cells = new ArrayList<>();
    for (int depth : new int[] {1, 4, 8}) {
      for (String selection :
          List.of("all", "bits50", "bits10", "bits1", "idx50", "idx10", "idx1")) {
        cells.add("lin:INT64:d" + depth + ":s100:n0:" + selection + ":cache:e0");
      }
    }
    for (String selection : List.of("all", "bits50", "bits10", "bits1", "idx10")) {
      cells.add("linf:INT64:d4:s10:n0:" + selection + ":cache:e0");
    }
    for (int depth : new int[] {1, 4}) {
      for (String nulls : List.of("n0", "n10", "n50")) {
        cells.add("arith:DOUBLE:d" + depth + ":s100:" + nulls + ":all:cache:e0");
      }
    }
    for (int depth : new int[] {1, 4, 16}) {
      cells.add("lin:INT64:d" + depth + ":s100:n0:all:mem:e0");
    }
    cells.add("lin:INT64:d16:s100:n0:all:cache:e0");
    cells.add("lin:INT64:d2:s100:n0:mix:cache:e0");
    cells.add("lin:INT64:d8:s100:n0:mix:cache:e0");
    cells.add("arith:DOUBLE:d4:s100:n0:mix:cache:e0");
    cells.add("linf:INT64:d4:s10:n0:mix:cache:e0");
    return List.copyOf(cells);
  }

  /** The densities (percent of rows) a {@code mix} cell cycles through; 100 is ALL. */
  static final int[] MIX_PERCENTS = {100, 1, 10, 50};

  /** A parsed cell name. */
  public record Cell(
      String name,
      String shape,
      Type type,
      int k,
      double selectivity,
      int nullPercent,
      int selection,
      int selectPercent,
      boolean mixed,
      boolean memory,
      int errorPercent) {
    public static Cell parse(String name) {
      String[] f = name.split(":");
      if (f.length != 8
          || !f[2].startsWith("d")
          || !f[3].startsWith("s")
          || !f[4].startsWith("n")
          || !f[7].startsWith("e")) {
        throw new IllegalArgumentException("cell name shape:TYPE:dK:sP:nP:sel:ws:eE, got " + name);
      }
      String form = f[5].replaceAll("[0-9]+$", "");
      String digits = f[5].substring(form.length());
      int selection =
          switch (form) {
            case "all" -> Selection.ALL;
            case "idx" -> Selection.INDEXED;
            case "bits", "mix" -> Selection.BITMASK;
            default -> throw new IllegalArgumentException("selection " + f[5]);
          };
      int percent =
          digits.isEmpty() ? (selection == Selection.ALL ? 100 : 50) : Integer.parseInt(digits);
      if (percent < 1
          || percent > 100
          || (!digits.isEmpty() && !(form.equals("idx") || form.equals("bits")))) {
        throw new IllegalArgumentException("selection " + f[5]);
      }
      boolean memory =
          switch (f[6]) {
            case "cache" -> false;
            case "mem" -> true;
            default -> throw new IllegalArgumentException("working set " + f[6]);
          };
      return new Cell(
          name,
          f[0],
          Type.valueOf(f[1]),
          Integer.parseInt(f[2].substring(1)),
          Double.parseDouble(f[3].substring(1)),
          Integer.parseInt(f[4].substring(1)),
          selection,
          percent,
          form.equals("mix"),
          memory,
          Integer.parseInt(f[7].substring(1)));
    }
  }

  /** A cell's stage and batches; the arena that allocated them owns every buffer. */
  public record Dataset(Cell cell, Stage stage, Batch[] batches) {}

  private Grid() {}

  /**
   * Builds a cell's data in {@code arena}: {@code memoryBytes} bounds a {@code mem} working set,
   * {@code sliceOffset} starts every batch column at that element (tests use it for sliced,
   * misaligned buffers), and {@code rows} is the row count of each batch (tests use tails).
   */
  public static Dataset build(
      String name, Arena arena, long memoryBytes, int sliceOffset, int rows) {
    Cell cell = Cell.parse(name);
    Random random = new Random(name.hashCode());
    return switch (cell.shape()) {
      case "arith", "filter", "lin", "linf" ->
          chain(cell, arena, random, memoryBytes, sliceOffset, rows);
      case "conj" -> conjunction(cell, arena, random, memoryBytes, sliceOffset, rows);
      case "case" -> caseShape(cell, arena, random, memoryBytes, sliceOffset, rows);
      case "classA" -> classA(cell, arena, random, memoryBytes, sliceOffset, rows);
      case "classB" -> classB(cell, arena, random, memoryBytes, sliceOffset, rows);
      case "csr" -> csr(cell, arena, random, memoryBytes, sliceOffset, rows);
      case "probe" -> probe(cell, arena, random, memoryBytes, sliceOffset, rows);
      default -> throw new IllegalArgumentException("shape " + cell.shape());
    };
  }

  public static Dataset build(String name, Arena arena) {
    return build(name, arena, SESSION_MEMORY_BYTES, 0, BATCH_ROWS);
  }

  // ---- shapes ----

  private static Dataset chain(
      Cell cell, Arena arena, Random random, long memoryBytes, int offset, int rows) {
    Type type = cell.type();
    int depth = cell.k();
    Type[] types = new Type[depth + 1];
    int[] scales = new int[depth + 1];
    Expr chain = valueColumn(type, 0);
    types[0] = type;
    scales[0] = chain.scale();
    boolean linear = cell.shape().startsWith("lin");
    for (int i = 1; i <= depth; i++) {
      boolean third = i % 3 == 0 && !linear;
      Expr.ArithOp op = i % 3 == 1 ? Expr.ArithOp.ADD : Expr.ArithOp.SUB;
      switch (type) {
        case INT64 ->
            chain =
                third
                    ? Expr.arith(Expr.ArithOp.MUL, chain, Expr.int64(3))
                    : Expr.arith(op, chain, column(i, type, 0, types, scales));
        case DOUBLE ->
            chain =
                third
                    ? Expr.arith(Expr.ArithOp.MUL, chain, Expr.float64(3.0))
                    : Expr.arith(op, chain, column(i, type, 0, types, scales));
        case DEC64 ->
            chain =
                third
                    ? Expr.rescale(Expr.arith(Expr.ArithOp.MUL, chain, Expr.dec64(108, 2)), 2)
                    : Expr.arith(op, chain, column(i, type, 2, types, scales));
        case DEC128 ->
            chain =
                Expr.arith(
                    third ? Expr.ArithOp.ADD : op, chain, column(i, type, 10, types, scales));
        case TIMESTAMP -> chain = Expr.arith(op, chain, column(i, Type.INTERVAL, 0, types, scales));
        case INTERVAL, BOOL -> throw new IllegalArgumentException("chain of " + type);
      }
    }
    Batch[] batches = batches(cell, arena, random, types, scales, memoryBytes, offset, rows);
    Stage stage;
    if (cell.shape().equals("arith") || cell.shape().equals("lin")) {
      stage = Stage.project(chain);
    } else {
      Expr.Lit threshold = quantile(Stage.project(chain), batches[0], cell.selectivity() / 100);
      stage = Stage.filter(Expr.cmp(Expr.CmpOp.LE, chain, threshold));
    }
    if (cell.errorPercent() > 0) {
      if (type != Type.INT64 || depth < 1) {
        throw new IllegalArgumentException("error cells are INT64 chains: " + cell.name());
      }
      for (Batch batch : batches) {
        injectOverflows(batch, cell.errorPercent(), random);
      }
    }
    return new Dataset(cell, stage, batches);
  }

  private static Expr column(int index, Type type, int scale, Type[] types, int[] scales) {
    types[index] = type;
    scales[index] = scale;
    return Expr.col(index, type, scale);
  }

  private static Expr valueColumn(Type type, int index) {
    return Expr.col(index, type, defaultScale(type));
  }

  private static int defaultScale(Type type) {
    return switch (type) {
      case DEC64 -> 2;
      case DEC128 -> 10;
      default -> 0;
    };
  }

  /** Makes the first ADD (column 0 plus column 1) overflow on chosen selected rows. */
  private static void injectOverflows(Batch batch, int percent, Random random) {
    Column first = batch.columns[0];
    Column second = batch.columns[1];
    List<Integer> selected = new ArrayList<>();
    for (int row = 0; row < batch.rowCount; row++) {
      if (batch.selection.contains(row, batch.rowCount)) {
        selected.add(row);
      }
    }
    int errors = percent == 1 ? 1 : Math.max(1, selected.size() * percent / 100);
    for (int i = 0; i < errors && !selected.isEmpty(); i++) {
      int row = selected.remove(random.nextInt(selected.size()));
      first.setLong(row, Long.MAX_VALUE - 10);
      first.setValid(row, true);
      second.setLong(row, 1_000);
      second.setValid(row, true);
    }
  }

  private static Dataset conjunction(
      Cell cell, Arena arena, Random random, long memoryBytes, int offset, int rows) {
    int terms = cell.k();
    Type[] types = new Type[terms];
    int[] scales = new int[terms];
    Arrays.fill(types, cell.type());
    Arrays.fill(scales, defaultScale(cell.type()));
    Batch[] batches = batches(cell, arena, random, types, scales, memoryBytes, offset, rows);
    double each = Math.pow(cell.selectivity() / 100, 1.0 / terms);
    List<Expr> predicates = new ArrayList<>();
    for (int i = 0; i < terms; i++) {
      Expr column = Expr.col(i, types[i], scales[i]);
      Expr.Lit threshold = quantile(Stage.project(column), batches[0], each);
      predicates.add(Expr.cmp(Expr.CmpOp.LE, column, threshold));
    }
    return new Dataset(cell, Stage.filter(Expr.and(predicates)), batches);
  }

  private static Dataset caseShape(
      Cell cell, Arena arena, Random random, long memoryBytes, int offset, int rows) {
    Type type = cell.type();
    int branches = cell.k();
    int scale = defaultScale(type);
    Type second = type == Type.TIMESTAMP ? Type.INTERVAL : type;
    Type[] types = {type, type, second};
    int[] scales = {scale, scale, scale};
    Batch[] batches = batches(cell, arena, random, types, scales, memoryBytes, offset, rows);
    Expr selector = Expr.col(0, type, scale);
    Expr left = Expr.col(1, type, scale);
    Expr right = Expr.col(2, second, scale);
    List<Expr> whens = new ArrayList<>();
    List<Expr> thens = new ArrayList<>();
    for (int i = 1; i <= branches; i++) {
      Expr.Lit threshold =
          quantile(Stage.project(selector), batches[0], (double) i / (branches + 1));
      whens.add(Expr.cmp(Expr.CmpOp.LE, selector, threshold));
      thens.add(Expr.arith(i % 2 == 1 ? Expr.ArithOp.ADD : Expr.ArithOp.SUB, left, right));
    }
    return new Dataset(cell, Stage.project(Expr.caseOf(whens, thens, left)), batches);
  }

  /** {@code ts >= L1 AND ts < L2 AND amount * 1.08 > 10000} over columns {@code ts, amount}. */
  static Expr classAPredicate(Expr ts, Expr amount, double windowFraction) {
    long from = YEAR_START + YEAR_MICROS / 3;
    long to = from + (long) (YEAR_MICROS * windowFraction);
    return Expr.and(
        List.of(
            Expr.cmp(Expr.CmpOp.GE, ts, Expr.timestamp(from)),
            Expr.cmp(Expr.CmpOp.LT, ts, Expr.timestamp(to)),
            Expr.cmp(
                Expr.CmpOp.GT,
                Expr.arith(Expr.ArithOp.MUL, amount, Expr.dec64(108, 2)),
                Expr.dec64(100_000_000L, 4))));
  }

  /**
   * {@code t2.ts > t1.ts AND t2.ts - t1.ts < 6 h AND t2.amount < t1.amount AND t2.amount * 1.10 >=
   * t1.amount} (the right side rescaled to the product's scale 4).
   */
  static Expr classBPredicate(Expr ts1, Expr ts2, Expr amount1, Expr amount2) {
    return Expr.and(
        List.of(
            Expr.cmp(Expr.CmpOp.GT, ts2, ts1),
            Expr.cmp(
                Expr.CmpOp.LT,
                Expr.arith(Expr.ArithOp.SUB, ts2, ts1),
                Expr.interval(6 * HOUR_MICROS)),
            Expr.cmp(Expr.CmpOp.LT, amount2, amount1),
            Expr.cmp(
                Expr.CmpOp.GE,
                Expr.arith(Expr.ArithOp.MUL, amount2, Expr.dec64(110, 2)),
                Expr.rescale(amount1, 4))));
  }

  private static Dataset classA(
      Cell cell, Arena arena, Random random, long memoryBytes, int offset, int rows) {
    Type[] types = {Type.TIMESTAMP, Type.DEC64};
    int[] scales = {0, 2};
    Batch[] batches = batches(cell, arena, random, types, scales, memoryBytes, offset, rows);
    Expr predicate =
        classAPredicate(
            Expr.col(0, Type.TIMESTAMP), Expr.col(1, Type.DEC64, 2), cell.selectivity() / 100);
    return new Dataset(cell, Stage.filter(predicate), batches);
  }

  private static Dataset classB(
      Cell cell, Arena arena, Random random, long memoryBytes, int offset, int rows) {
    Type[] types = {Type.TIMESTAMP, Type.TIMESTAMP, Type.DEC64, Type.DEC64};
    int[] scales = {0, 0, 2, 2};
    Batch[] batches = batches(cell, arena, random, types, scales, memoryBytes, offset, rows);
    for (Batch batch : batches) {
      Column ts1 = batch.columns[0];
      Column ts2 = batch.columns[1];
      for (int row = 0; row < batch.rowCount; row++) {
        ts2.setLong(
            row, ts1.getLong(row) + randomBetween(random, -24 * HOUR_MICROS, 24 * HOUR_MICROS));
      }
    }
    Expr predicate =
        classBPredicate(
            Expr.col(0, Type.TIMESTAMP),
            Expr.col(1, Type.TIMESTAMP),
            Expr.col(2, Type.DEC64, 2),
            Expr.col(3, Type.DEC64, 2));
    return new Dataset(cell, Stage.filter(predicate), batches);
  }

  /** Random sources (column 0) of a CSR graph with 0-16 edges per node; edge columns 1 and 2. */
  private static Dataset csr(
      Cell cell, Arena arena, Random random, long memoryBytes, int offset, int rows) {
    long nodes = cell.memory() ? Math.max(4096, memoryBytes / (8 * 16 + 8)) : 4096;
    MemorySegment offsets = arena.allocate((nodes + 1) * 8, 8);
    long edges = 0;
    for (long node = 0; node < nodes; node++) {
      Mem.setI64(offsets, node, edges);
      edges += random.nextInt(17);
    }
    Mem.setI64(offsets, nodes, edges);
    if (edges > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("edge indices must fit an int");
    }
    Column ts = filled(arena, random, Type.TIMESTAMP, 0, edges, cell.nullPercent());
    Column amount = filled(arena, random, Type.DEC64, 2, edges, cell.nullPercent());
    int batchCount = cell.memory() ? 64 : 1;
    Batch[] batches = new Batch[batchCount];
    for (int b = 0; b < batchCount; b++) {
      Column sources = Column.allocate(arena, Type.INT64, 0, offset, rows);
      for (int row = 0; row < rows; row++) {
        sources.setLong(row, Math.floorMod(random.nextLong(), nodes));
        sources.setValid(row, random.nextInt(100) >= cell.nullPercent());
      }
      batches[b] =
          new Batch(new Column[] {sources, ts, amount}, rows, selection(cell, random, rows, b))
              .withCsr(offsets);
    }
    Expr predicate =
        classAPredicate(
            Expr.inner(1, Type.TIMESTAMP, 0),
            Expr.inner(2, Type.DEC64, 2),
            cell.selectivity() / 100);
    return new Dataset(cell, Stage.csrCount(0, predicate), batches);
  }

  /**
   * Probe keys (column 0, half of them hit), probe {@code ts}/{@code amount} (columns 1, 2), and
   * build-side {@code ts}/{@code amount} (inner columns 3, 4) under the class B predicate.
   */
  private static Dataset probe(
      Cell cell, Arena arena, Random random, long memoryBytes, int offset, int rows) {
    long keys = cell.memory() ? Math.max(4096, memoryBytes / 48) : 4096;
    long capacity = Long.highestOneBit(keys * 2 - 1) << 1;
    MemorySegment hashKeys = arena.allocate(capacity * 8, 8);
    MemorySegment hashRows = arena.allocate(capacity * 8, 8);
    for (long slot = 0; slot < capacity; slot++) {
      Mem.setI64(hashKeys, slot, Batch.EMPTY_KEY);
    }
    long mask = capacity - 1;
    for (long key = 0; key < keys; key++) {
      long slot = Kernels.hash(key) & mask;
      while (Mem.i64(hashKeys, slot) != Batch.EMPTY_KEY) {
        slot = (slot + 1) & mask;
      }
      Mem.setI64(hashKeys, slot, key);
      Mem.setI64(hashRows, slot, key);
    }
    Column buildTs = filled(arena, random, Type.TIMESTAMP, 0, keys, cell.nullPercent());
    Column buildAmount = filled(arena, random, Type.DEC64, 2, keys, cell.nullPercent());
    int batchCount = cell.memory() ? 64 : 1;
    Batch[] batches = new Batch[batchCount];
    for (int b = 0; b < batchCount; b++) {
      Column key = Column.allocate(arena, Type.INT64, 0, offset, rows);
      Column ts = Column.allocate(arena, Type.TIMESTAMP, 0, offset, rows);
      Column amount = Column.allocate(arena, Type.DEC64, 2, offset, rows);
      for (int row = 0; row < rows; row++) {
        long k = Math.floorMod(random.nextLong(), keys * 2);
        key.setLong(row, k);
        long base = k < keys ? buildTs.getLong((int) k) : randomTimestamp(random);
        ts.setLong(row, base + randomBetween(random, -24 * HOUR_MICROS, 24 * HOUR_MICROS));
        amount.setLong(row, randomBetween(random, 100, 2_000_000));
        key.setValid(row, random.nextInt(100) >= cell.nullPercent());
        ts.setValid(row, random.nextInt(100) >= cell.nullPercent());
        amount.setValid(row, random.nextInt(100) >= cell.nullPercent());
      }
      batches[b] =
          new Batch(
                  new Column[] {key, ts, amount, buildTs, buildAmount},
                  rows,
                  selection(cell, random, rows, b))
              .withHashTable(hashKeys, hashRows, mask);
    }
    Expr predicate =
        classBPredicate(
            Expr.inner(3, Type.TIMESTAMP, 0),
            Expr.col(1, Type.TIMESTAMP),
            Expr.inner(4, Type.DEC64, 2),
            Expr.col(2, Type.DEC64, 2));
    return new Dataset(cell, Stage.probeCount(0, predicate), batches);
  }

  // ---- data ----

  /** Batches of the given column types (null: unused), as many as the working set needs. */
  private static Batch[] batches(
      Cell cell,
      Arena arena,
      Random random,
      Type[] types,
      int[] scales,
      long memoryBytes,
      int offset,
      int rows) {
    long bytesPerBatch = 0;
    for (Type type : types) {
      if (type != null) {
        bytesPerBatch += (long) type.width * rows;
      }
    }
    int least = cell.mixed() ? MIX_PERCENTS.length : 1;
    int count =
        cell.memory() ? (int) Math.max(Math.max(2, least), memoryBytes / bytesPerBatch) : least;
    Batch[] batches = new Batch[count];
    for (int b = 0; b < count; b++) {
      Column[] columns = new Column[types.length];
      for (int c = 0; c < types.length; c++) {
        if (types[c] != null) {
          columns[c] = Column.allocate(arena, types[c], scales[c], offset, rows);
          fill(columns[c], random, cell.nullPercent());
        }
      }
      batches[b] = new Batch(columns, rows, selection(cell, random, rows, b));
    }
    return batches;
  }

  private static Column filled(
      Arena arena, Random random, Type type, int scale, long rows, int nullPercent) {
    Column column = Column.allocate(arena, type, scale, 0, Math.toIntExact(rows));
    fill(column, random, nullPercent);
    return column;
  }

  private static void fill(Column column, Random random, int nullPercent) {
    boolean noNulls = true;
    for (int row = 0; row < column.length; row++) {
      switch (column.type) {
        case INT64 -> column.setLong(row, randomBetween(random, -1_000_000, 1_000_000));
        case DOUBLE -> column.setDouble(row, (random.nextDouble() * 2 - 1) * 1e6);
        case DEC64 -> column.setLong(row, randomBetween(random, 100, 2_000_000));
        case DEC128 -> column.set128(row, random.nextInt(), random.nextLong());
        case TIMESTAMP -> column.setLong(row, randomTimestamp(random));
        case INTERVAL -> column.setLong(row, randomBetween(random, 0, 48 * HOUR_MICROS));
        case BOOL -> throw new IllegalArgumentException("BOOL column");
      }
      boolean valid = random.nextInt(100) >= nullPercent;
      Mem.setBit(column.validity, column.offset + row, valid);
      noNulls &= valid;
    }
    column.noNulls = noNulls;
  }

  private static long randomTimestamp(Random random) {
    return YEAR_START + Math.floorMod(random.nextLong(), YEAR_MICROS);
  }

  private static long randomBetween(Random random, long from, long to) {
    return from + Math.floorMod(random.nextLong(), to - from);
  }

  /** The selection of batch {@code batch}: the cell's form and density, or the mix cycle. */
  private static Selection selection(Cell cell, Random random, int rows, int batch) {
    Selection selection = new Selection(rows);
    int percent = cell.mixed() ? MIX_PERCENTS[batch % MIX_PERCENTS.length] : cell.selectPercent();
    if (cell.selection() == Selection.ALL || (cell.mixed() && percent == 100)) {
      selection.setAll(rows);
      return selection;
    }
    int[] positions = new int[rows];
    int count = 0;
    for (int row = 0; row < rows; row++) {
      if (random.nextInt(100) < percent) {
        positions[count++] = row;
      }
    }
    if (cell.selection() == Selection.INDEXED) {
      selection.setIndexed(positions, count);
    } else {
      selection.setBitmask(positions, count, rows);
    }
    return selection;
  }

  /**
   * The literal at the given quantile of a value expression over a batch's valid values, over all
   * its rows: the values do not depend on the selection, and a sparse selection may hold none.
   */
  private static Expr.Lit quantile(Stage values, Batch batch, double fraction) {
    Batch all =
        new Batch(batch.columns, batch.rowCount, Selection.all(batch.rowCount, batch.rowCount));
    Object[] evaluated = new RowReference(values).evaluate(all).values();
    List<Object> present = new ArrayList<>();
    for (Object value : evaluated) {
      if (value != null) {
        present.add(value);
      }
    }
    if (present.isEmpty()) {
      throw new IllegalArgumentException("no valid values for a quantile");
    }
    @SuppressWarnings("unchecked")
    List<Comparable<Object>> sorted = (List<Comparable<Object>>) (List<?>) present;
    sorted.sort(null);
    int index =
        (int) Math.min(present.size() - 1, Math.max(0, Math.ceil(fraction * present.size()) - 1));
    Object value = sorted.get(index);
    Expr expr = values.expr();
    return switch (expr.type()) {
      case DOUBLE -> Expr.float64((Double) value);
      case DEC128 -> {
        BigInteger big = (BigInteger) value;
        yield Expr.dec128(big.shiftRight(64).longValueExact(), big.longValue(), expr.scale());
      }
      case DEC64 -> Expr.dec64(((BigInteger) value).longValueExact(), expr.scale());
      case TIMESTAMP -> Expr.timestamp(((BigInteger) value).longValueExact());
      case INTERVAL -> Expr.interval(((BigInteger) value).longValueExact());
      case INT64 -> Expr.int64(((BigInteger) value).longValueExact());
      case BOOL -> throw new IllegalArgumentException("BOOL quantile");
    };
  }
}
