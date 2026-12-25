package io.github.semyonsinchenko.ladybug4j.processor.accumulate;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBufferSource;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The accumulated-table scan source: native {@code FTableScan} ({@code
 * src/processor/operator/table_scan/ftable_scan_function.cpp}) over the finalized table of an
 * accumulate. When every column goes to one output chunk, workers draw row ranges of up to the
 * execution's vector capacity and write each densely into that chunk (native {@code
 * DEFAULT_VECTOR_CAPACITY} morsels). When the columns go to several chunks, the accumulate stored
 * factorized tuples: workers draw morsels of consecutive tuples holding about a vector's rows on
 * average, and emit each tuple as one batch, as native's one-tuple morsels do, its flat payloads
 * into the single-state chunk, which keeps the flat single value its task set up, and each list
 * whole into its group's chunk. A list longer than its chunk, whose pipeline may have smaller
 * chunks than the accumulate's, goes out in pieces of the chunk's capacity, every combination of
 * the pieces of the tuple's lists once. Its child is the accumulate's collector or the recursive
 * extend, the sink of the dependency pipeline, which is finalized before this scan's pipeline
 * starts.
 *
 * <p>Two forms serve optional matches. An expressions scan reads only some columns of a correlated
 * leg's outer accumulate ({@code scanColumns}, columns of the table's row or tuple buffer); several
 * scans may read one finalized table, which its collector's shared state owns until the execution
 * closes. An optional accumulate's scan yields one row of nulls when no worker accumulated a row,
 * as native {@code ResultCollector::finalizeInternal} appends one for {@code OPTIONAL_}; that is
 * decided once, after every worker finished, so the result does not depend on the worker count.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the range dispenser is per execution.
 */
public final class FactorizedTableScan implements PhysicalOperator {

  private static final long COPY_FLUSH_BYTES = 1L << 20;

  private final int id;
  private final RowBufferSource child;

  /**
   * Every table source the scan reads in order: {@code child} alone, or the arms of a union (change
   * 154), whose tables have the columns of {@code child}'s.
   */
  private final List<RowBufferSource> sources;

  /** The output chunk of each column, in column order. */
  private final int[] columnChunks;

  /** The distinct output chunks in first-column order, and whether each is single-state. */
  private final int[] chunks;

  private final boolean[] singleState;
  private final int[] outputScope;

  /** The table column read into each output column, in output order. */
  private final int[] scanColumns;

  /** The stored tuples' shape when the columns go to several chunks, else {@code null}. */
  private final FactorizedTable.Shape shape;

  private final boolean nullRowWhenEmpty;

  /**
   * The table column holding each row's walk count, or -1: a weighted walk extend's rows, emitted
   * in runs of one count, each run one batch whose multiplicity is the count.
   */
  private final int weightColumn;

  /**
   * Whether the table holds the rows of a fan-out from a one-row seed (opt-in rule {@code
   * SpreadFanOut}): a pipeline of fewer ranges than workers slices them down to single rows, and
   * the scan reports no exact work, so the expanding-work rule, which counts source rows, does not
   * cap the workers of rows that each fan out far.
   */
  private final boolean spreadRows;

  private final int hash;

  /** A scan writing every column densely into {@code chunkPosition}. */
  /**
   * Native {@code UnionAllScan}: every row of every arm's table, in arm order, densely into {@code
   * chunkPosition}.
   */
  public FactorizedTableScan(
      int id, List<? extends RowBufferSource> arms, int chunkPosition, int[] outputScope) {
    this(
        id,
        arms.getFirst(),
        filled(arms.getFirst().tableLayouts().size(), chunkPosition),
        new int[0],
        outputScope,
        identity(arms.getFirst().tableLayouts().size()),
        false,
        null,
        List.copyOf(arms),
        -1,
        false);
  }

  public FactorizedTableScan(int id, RowBufferSource child, int chunkPosition, int[] outputScope) {
    this(
        id,
        child,
        filled(child.tableLayouts().size(), chunkPosition),
        new int[0],
        outputScope,
        identity(child.tableLayouts().size()),
        false,
        null);
  }

  /**
   * A scan of every table column but the last, {@code INT64} walk count, densely into {@code
   * chunkPosition}: one batch per run of rows with one count, the count as its multiplicity.
   */
  public static FactorizedTableScan weighted(
      int id, RowBufferSource child, int chunkPosition, int[] outputScope) {
    int columns = child.tableLayouts().size() - 1;
    return new FactorizedTableScan(
        id,
        child,
        filled(columns, chunkPosition),
        new int[0],
        outputScope,
        identity(columns),
        false,
        null,
        List.of(child),
        columns,
        false);
  }

  /**
   * A scan of the table columns {@code scanColumns}, output column {@code c} written into chunk
   * {@code columnChunks[c]}; the columns of one chunk are its slots {@code [0, m)} in column order.
   * {@code singleStateChunks} lists the chunks whose groups are single-state. Columns in several
   * chunks need the stored tuples' {@code shape}, whose payloads are the output columns in order.
   * With {@code nullRowWhenEmpty}, one row of nulls when the table is empty.
   */
  public FactorizedTableScan(
      int id,
      RowBufferSource child,
      int[] columnChunks,
      int[] singleStateChunks,
      int[] outputScope,
      int[] scanColumns,
      boolean nullRowWhenEmpty,
      FactorizedTable.Shape shape) {
    this(
        id,
        child,
        columnChunks,
        singleStateChunks,
        outputScope,
        scanColumns,
        nullRowWhenEmpty,
        shape,
        List.of(child),
        -1,
        false);
  }

  /**
   * A dense scan of every column of {@code child} into {@code chunkPosition} whose rows spread
   * across workers one row per slice ({@link #spreadRows}).
   */
  public static FactorizedTableScan spreading(
      int id, RowBufferSource child, int chunkPosition, int[] outputScope) {
    return new FactorizedTableScan(
        id,
        child,
        filled(child.tableLayouts().size(), chunkPosition),
        new int[0],
        outputScope,
        identity(child.tableLayouts().size()),
        false,
        null,
        List.of(child),
        -1,
        true);
  }

  private FactorizedTableScan(
      int id,
      RowBufferSource child,
      int[] columnChunks,
      int[] singleStateChunks,
      int[] outputScope,
      int[] scanColumns,
      boolean nullRowWhenEmpty,
      FactorizedTable.Shape shape,
      List<RowBufferSource> sources,
      int weightColumn,
      boolean spreadRows) {
    if (sources.size() > 1 && shape != null) {
      throw new IllegalArgumentException("a union scan reads dense tables");
    }
    this.sources = sources;
    if (scanColumns.length != columnChunks.length) {
      throw new IllegalArgumentException("one output chunk per scanned column");
    }
    this.scanColumns = scanColumns.clone();
    this.nullRowWhenEmpty = nullRowWhenEmpty;
    this.id = id;
    this.child = child;
    this.columnChunks = columnChunks.clone();
    this.chunks = java.util.Arrays.stream(columnChunks).distinct().toArray();
    this.singleState = new boolean[chunks.length];
    for (int i = 0; i < chunks.length; i++) {
      for (int single : singleStateChunks) {
        singleState[i] |= chunks[i] == single;
      }
    }
    if (chunks.length > 1 && (shape == null || shape.listGroups() == 0)) {
      throw new IllegalArgumentException("columns in several chunks need stored tuples with lists");
    }
    this.shape = chunks.length > 1 ? shape : null;
    this.outputScope = outputScope.clone();
    if (weightColumn >= 0 && (sources.size() > 1 || this.shape != null || nullRowWhenEmpty)) {
      throw new IllegalArgumentException("a weighted scan reads one dense table");
    }
    this.weightColumn = weightColumn;
    if (spreadRows && (this.shape != null || sources.size() > 1 || weightColumn >= 0)) {
      throw new IllegalArgumentException("a spreading scan reads one dense table");
    }
    this.spreadRows = spreadRows;
    this.hash = 31 * id + type().stableCode();
  }

  private static int[] filled(int length, int value) {
    int[] result = new int[length];
    java.util.Arrays.fill(result, value);
    return result;
  }

  private static int[] identity(int length) {
    int[] result = new int[length];
    for (int i = 0; i < length; i++) {
      result[i] = i;
    }
    return result;
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public int[] sharedStateReads() {
    int[] reads = new int[sources.size()];
    for (int i = 0; i < reads.length; i++) {
      reads[i] = sources.get(i).producer().id();
    }
    return reads;
  }

  @Override
  public PhysicalOperatorType type() {
    return sources.size() > 1
        ? PhysicalOperatorType.UNION_ALL_SCAN
        : PhysicalOperatorType.TABLE_FUNCTION_CALL;
  }

  @Override
  public List<PhysicalOperator> children() {
    List<PhysicalOperator> producers = new java.util.ArrayList<>(sources.size());
    for (RowBufferSource source : sources) {
      producers.add(source.producer());
    }
    return producers;
  }

  @Override
  public boolean isSource() {
    return true;
  }

  /** The accumulated table is read, never consumed, until its last reading pipeline ends. */
  @Override
  public boolean repeatableSource() {
    return true;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    if (sources.size() > 1) {
      List<AccumulatedTables> arms = new java.util.ArrayList<>();
      for (RowBufferSource source : sources) {
        arms.add(((RowBufferSource) context.sharedState(source.producer().id())).accumulated());
      }
      return new RowRanges(AccumulatedTables.concat(arms), false, context.vectorCapacity());
    }
    return ranges((RowBufferSource) context.sharedState(child.producer().id()), context);
  }

  /** The ranges of the finalized tables {@code collected} holds, morseled as this scan reads. */
  public RowRanges ranges(RowBufferSource collected, ExecutionContext context) {
    AccumulatedTables tables = collected.accumulated();
    return new RowRanges(
        tables,
        nullRowWhenEmpty,
        shape == null
            ? context.vectorCapacity()
            : tuplesPerMorsel(tables, context.vectorCapacity()));
  }

  /**
   * The tuples of one tuple-scan morsel: as many as hold about {@code capacity} rows of the tables'
   * average tuple (the product of each list group's average list length), at least one. Native
   * hands out one tuple per morsel; a morsel of about a vector's rows keeps the dispenser off the
   * per-batch path, as the dense scan's ranges do.
   */
  private int tuplesPerMorsel(AccumulatedTables tables, int capacity) {
    long tuples = 0;
    long[] listRows = new long[shape.listGroups()];
    for (int t = 0; t < tables.size(); t++) {
      tuples += tables.rows(t);
      for (int g = 0; g < listRows.length; g++) {
        listRows[g] += tables.listRows(t, g);
      }
    }
    if (tuples == 0) {
      return 1;
    }
    double rowsPerTuple = 1;
    for (long rows : listRows) {
      rowsPerTuple *= Math.max(1.0, (double) rows / tuples);
    }
    return (int) Math.max(1, Math.min(capacity, capacity / rowsPerTuple));
  }

  /**
   * The output layouts in output order: the scanned columns' layouts, internal IDs nullable when
   * the scan may yield its row of nulls. A tuple scan's columns are the stored payloads.
   */
  private List<VectorLayout> outputLayouts() {
    List<VectorLayout> layouts = shape == null ? child.tableLayouts() : child.layouts();
    List<VectorLayout> result = new java.util.ArrayList<>(scanColumns.length);
    for (int column : scanColumns) {
      VectorLayout layout = layouts.get(column);
      result.add(
          nullRowWhenEmpty && layout.form() == VectorLayout.Form.INTERNAL_ID && !layout.nullable()
              ? VectorLayout.internalId(true)
              : layout);
    }
    return result;
  }

  /** The table-column vector array {@link RowBuffer#copyRows} reads: null for unscanned columns. */
  private ValueVector[] tableVectors(ValueVector[] outputs) {
    ValueVector[] result = new ValueVector[child.tableLayouts().size()];
    for (int c = 0; c < scanColumns.length; c++) {
      result[scanColumns[c]] = outputs[c];
    }
    return result;
  }

  /**
   * Native {@code FTableScanSharedState}: ranges of {@code morselRows} rows of the accumulated
   * tables, handed out once. A range is resolved against each table's cumulative range count, so
   * the dispenser holds one count per table, not one entry per range.
   */
  public static final class RowRanges implements OperatorSharedState {

    private final AccumulatedTables tables;
    private int morselRows;
    private long[] rangeEnds;
    private final AtomicLong cursor = new AtomicLong();

    /**
     * Set when the table is empty and the scan yields one row of nulls, until a worker takes it.
     */
    private final java.util.concurrent.atomic.AtomicBoolean nullRow;

    RowRanges(AccumulatedTables tables, boolean nullRowWhenEmpty, int morselRows) {
      this.tables = tables;
      this.morselRows = morselRows;
      this.rangeEnds = rangeEnds(tables, morselRows);
      long rangeCount = rangeEnds.length == 0 ? 0 : rangeEnds[rangeEnds.length - 1];
      this.emptyNullRow = nullRowWhenEmpty && rangeCount == 0;
      this.nullRow = new java.util.concurrent.atomic.AtomicBoolean(emptyNullRow);
    }

    private static long[] rangeEnds(AccumulatedTables tables, int morselRows) {
      long[] ends = new long[tables.size()];
      long rangeCount = 0;
      for (int t = 0; t < tables.size(); t++) {
        rangeCount = Math.addExact(rangeCount, (tables.rows(t) + morselRows - 1) / morselRows);
        ends[t] = rangeCount;
      }
      return ends;
    }

    /**
     * Shrinks the ranges when there are fewer than {@code workers}: to about {@link
     * Pipeline#SLICES_PER_WORKER} per worker, of at least {@code minimumRows} rows. Called once,
     * before any worker starts.
     */
    /** The ranges handed out, over every table. */
    long rangeCount() {
      return rangeEnds.length == 0 ? 0 : rangeEnds[rangeEnds.length - 1];
    }

    void split(int workers, int minimumRows) {
      long count = rangeCount();
      if (count == 0 || count >= workers) {
        return;
      }
      long rows = 0;
      for (int t = 0; t < tables.size(); t++) {
        rows += tables.rows(t);
      }
      long target = (long) workers * Pipeline.SLICES_PER_WORKER;
      long size = Math.max(minimumRows, (rows + target - 1) / target);
      if (size < morselRows) {
        morselRows = (int) size;
        rangeEnds = rangeEnds(tables, morselRows);
      }
    }

    /** Whether the tables hold no row and the scan yields one row of nulls instead. */
    private final boolean emptyNullRow;

    /**
     * Hands every range out again, and the row of nulls of an empty optional table: a worker-local
     * dispenser of a cross product's build side restarts for every probe batch.
     */
    public void reset() {
      cursor.set(0);
      nullRow.set(emptyNullRow);
    }

    /** Whether the tables hold no row at all. */
    public boolean empty() {
      return rangeEnds.length == 0 || rangeEnds[rangeEnds.length - 1] == 0;
    }

    /** Whether the calling worker takes the one row of nulls of an empty optional accumulate. */
    boolean takeNullRow() {
      return nullRow.compareAndSet(true, false);
    }

    /** The next range or list slice, or -1 when every one was handed out. */
    public long next() {
      long range = cursor.getAndIncrement();
      return range < rangeCount() + sliceTuples.length ? range : -1;
    }

    /**
     * The fewest rows of one list slice: below it a tuple's list is not worth handing out in
     * pieces.
     */
    static final int MIN_LIST_SLICE_ROWS = 8;

    // List slices of heavy tuples (sliceLists). Per heavy tuple, ordered by table then tuple: the
    // end of slice 0, which the tuple's own range emits. Per further slice, one extra morsel
    // handed out after the ranges: its table, tuple and list rows [start, end).
    private int slicedGroup;
    private int[] heavyTables = new int[0];
    private long[] heavyTuples = new long[0];
    private int[] heavyFirstEnds = new int[0];
    private int[] sliceTables = new int[0];
    private long[] sliceTuples = new long[0];
    private int[] sliceStarts = new int[0];
    private int[] sliceEnds = new int[0];

    /**
     * Cuts the longest lists of tuple tables into list slices for {@code workers} workers: with
     * {@code L} rows in the list group with the most rows, a slice holds {@code S = max(}{@value
     * #MIN_LIST_SLICE_ROWS}{@code , ceil(L / (workers * }{@link Pipeline#SLICES_PER_WORKER}{@code
     * )))} rows, and a tuple whose list there is longer than {@code S} is cut into {@code k =
     * ceil(d / S)} slices, slice {@code j} keeping rows {@code [d·j/k, d·(j+1)/k)}: its range emits
     * slice 0 and one more morsel each further slice, with the tuple's flat payloads and its other
     * lists whole, so every combination of list rows is emitted once. Reads every tuple's list
     * length once; tables of a spilling accumulate are not cut. Called once, before any worker
     * starts.
     */
    void sliceLists(int workers, int listGroups) {
      if (workers <= 1 || listGroups == 0 || sliceTuples.length > 0) {
        return;
      }
      for (int t = 0; t < tables.size(); t++) {
        if (tables.residentTable(t) == null) {
          return;
        }
      }
      long most = -1;
      for (int g = 0; g < listGroups; g++) {
        long rows = 0;
        for (int t = 0; t < tables.size(); t++) {
          rows += tables.listRows(t, g);
        }
        if (rows > most) {
          most = rows;
          slicedGroup = g;
        }
      }
      long pieces = (long) workers * Pipeline.SLICES_PER_WORKER;
      long sliceRows = Math.max(MIN_LIST_SLICE_ROWS, (most + pieces - 1) / pieces);
      int heavy = 0;
      int extra = 0;
      for (int t = 0; t < tables.size(); t++) {
        FactorizedTable table = tables.residentTable(t);
        long tuples = tables.rows(t);
        for (long tuple = 0; tuple < tuples; tuple++) {
          int rows = table.listRows(tuple, slicedGroup);
          if (rows > sliceRows) {
            heavy++;
            extra += (int) ((rows + sliceRows - 1) / sliceRows) - 1;
          }
        }
      }
      if (heavy == 0) {
        return;
      }
      int[] newHeavyTables = new int[heavy];
      long[] newHeavyTuples = new long[heavy];
      int[] newFirstEnds = new int[heavy];
      int[] newSliceTables = new int[extra];
      long[] newSliceTuples = new long[extra];
      int[] newSliceStarts = new int[extra];
      int[] newSliceEnds = new int[extra];
      int h = 0;
      int e = 0;
      for (int t = 0; t < tables.size(); t++) {
        FactorizedTable table = tables.residentTable(t);
        long tuples = tables.rows(t);
        for (long tuple = 0; tuple < tuples; tuple++) {
          int rows = table.listRows(tuple, slicedGroup);
          if (rows <= sliceRows) {
            continue;
          }
          int slices = (int) ((rows + sliceRows - 1) / sliceRows);
          newHeavyTables[h] = t;
          newHeavyTuples[h] = tuple;
          newFirstEnds[h] = (int) ((long) rows / slices);
          h++;
          for (int j = 1; j < slices; j++) {
            newSliceTables[e] = t;
            newSliceTuples[e] = tuple;
            newSliceStarts[e] = (int) ((long) rows * j / slices);
            newSliceEnds[e] = (int) ((long) rows * (j + 1) / slices);
            e++;
          }
        }
      }
      heavyTables = newHeavyTables;
      heavyTuples = newHeavyTuples;
      heavyFirstEnds = newFirstEnds;
      sliceTables = newSliceTables;
      sliceTuples = newSliceTuples;
      sliceStarts = newSliceStarts;
      sliceEnds = newSliceEnds;
    }

    /** The list group whose lists {@link #sliceLists} cut. */
    int slicedGroup() {
      return slicedGroup;
    }

    /** Whether {@code range} is a list slice of a heavy tuple rather than a range of tuples. */
    boolean isListSlice(long range) {
      return range >= rangeCount();
    }

    /** List slice {@code range}'s table. */
    int sliceTable(long range) {
      return sliceTables[(int) (range - rangeCount())];
    }

    /** List slice {@code range}'s tuple. */
    long sliceTuple(long range) {
      return sliceTuples[(int) (range - rangeCount())];
    }

    /** The first row of list slice {@code range} within its tuple's list. */
    int sliceStart(long range) {
      return sliceStarts[(int) (range - rangeCount())];
    }

    /** The row after list slice {@code range} within its tuple's list. */
    int sliceEnd(long range) {
      return sliceEnds[(int) (range - rangeCount())];
    }

    /**
     * The rows of the sliced list of tuple {@code tuple} of table {@code table} that its own range
     * emits, slice 0, or -1 when the tuple's list is not cut.
     */
    int firstSliceEnd(int table, long tuple) {
      int low = 0;
      int high = heavyTuples.length - 1;
      while (low <= high) {
        int middle = (low + high) >>> 1;
        int order =
            heavyTables[middle] != table
                ? Integer.compare(heavyTables[middle], table)
                : Long.compare(heavyTuples[middle], tuple);
        if (order < 0) {
          low = middle + 1;
        } else if (order > 0) {
          high = middle - 1;
        } else {
          return heavyFirstEnds[middle];
        }
      }
      return -1;
    }

    /** Whether some tuple's list is cut into slices. */
    boolean slicesLists() {
      return heavyTuples.length > 0;
    }

    /** The list slices handed out after the ranges. */
    int listSliceCount() {
      return sliceTuples.length;
    }

    /** The table holding {@code range}. */
    int table(long range) {
      int table = 0;
      while (range >= rangeEnds[table]) {
        table++;
      }
      return table;
    }

    /** The first row of {@code range} in its table {@code table}. */
    long start(long range, int table) {
      return (range - (table == 0 ? 0 : rangeEnds[table - 1])) * morselRows;
    }

    /** The rows of {@code range}, which starts at {@code start} of {@code table}. */
    int count(int table, long start) {
      return (int) Math.min(morselRows, tables.rows(table) - start);
    }

    /** The rows of every table, plus the row of nulls of an empty optional accumulate. */
    long rows() {
      long rows = nullRow.get() ? 1 : 0;
      for (int t = 0; t < tables.size(); t++) {
        rows += tables.rows(t);
      }
      return rows;
    }
  }

  /**
   * A one-chunk scan splits by rows, a tuple scan by tuples, at least one per range, and a tuple
   * scan then cuts its heavy tuples' longest lists ({@link RowRanges#sliceLists}).
   */
  @Override
  public int splitMorsels(ExecutionContext context, int workers, int minimumRows) {
    RowRanges ranges = (RowRanges) context.sharedState(id);
    ranges.split(workers, shape == null && !spreadRows ? minimumRows : 1);
    if (shape != null) {
      ranges.sliceLists(workers, shape.listGroups());
    }
    return (int) Math.min(Integer.MAX_VALUE, ranges.rangeCount() + ranges.listSliceCount());
  }

  /** The rows of a one-chunk scan; a tuple scan's batches follow the stored lists. */
  @Override
  public long exactWork(ExecutionContext context) {
    return shape != null || spreadRows ? -1 : ((RowRanges) context.sharedState(id)).rows();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return reader(worker, (RowRanges) worker.execution().sharedState(id), id, true);
  }

  /**
   * The worker state that reads {@code ranges} into this scan's output chunks, profiled as operator
   * {@code operatorId}. A source claims morsels and reports exhaustion; a reader inside another
   * operator, such as a cross product's build scan, does neither, and holds every spilled run of
   * the table in memory while it lives, as it reads the whole table once per probe batch.
   */
  public StreamingState reader(
      WorkerContext worker, RowRanges ranges, int operatorId, boolean source) {
    AccumulatedTables.Reader access =
        ranges.tables.reader(worker.governor(), worker.execution().queryScope());
    try {
      if (!source) {
        access.holdAll();
      }
      return reader(worker, ranges, access, operatorId, source);
    } catch (RuntimeException | Error failure) {
      try {
        access.close();
      } catch (RuntimeException e) {
        failure.addSuppressed(e);
      }
      throw failure;
    }
  }

  private StreamingState reader(
      WorkerContext worker,
      RowRanges ranges,
      AccumulatedTables.Reader access,
      int operatorId,
      boolean source) {
    List<VectorLayout> layouts = outputLayouts();
    if (shape != null) {
      return perTuple(worker, layouts, ranges, access, operatorId, source);
    }
    DataChunk chunk = worker.chunk(chunks[0]);
    ValueVector[] outputs = VectorLayouts.install(chunk, layouts, worker);
    ValueVector[] vectors = tableVectors(outputs);
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    NestedValues[] readers = RowBuffer.readers(child.tableLayouts(), worker.governor());
    return new StreamingState(operatorId, worker) {
      // A range longer than this pipeline's chunk (ranges follow the execution's
      // capacity, a pipeline's chunks may be smaller) is copied in several batches.
      private long pending = -1;
      private int pendingOffset;

      @Override
      public boolean next() {
        worker.checkCancelled(operatorId);
        if (completedEarly()) {
          return false;
        }
        long range = pending >= 0 ? pending : ranges.next();
        if (range < 0) {
          if (ranges.takeNullRow()) {
            chunk.reset(1);
            for (ValueVector output : outputs) {
              output.setNull(0);
            }
            profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
            profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, 1);
            return true;
          }
          if (source) {
            worker.morsels().sourceExhausted();
          }
          return false;
        }
        int table = ranges.table(range);
        long start = ranges.start(range, table);
        int total = ranges.count(table, start);
        int offset = pendingOffset;
        if (offset == 0 && source) {
          worker.morsels().morselClaimed(operatorId, start, start + total, null);
          profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        }
        int rows = Math.min(total - offset, chunk.capacity());
        if (weightColumn >= 0) {
          rows = weightRun(access.tuples(table), start + offset, rows);
        }
        if (offset + rows < total) {
          pending = range;
          pendingOffset = offset + rows;
        } else {
          pending = -1;
          pendingOffset = 0;
        }
        chunk.reset(rows);
        long copied = access.tuples(table).copyRows(start + offset, rows, vectors, readers);
        profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, rows);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }

      /**
       * The rows from {@code first}, at most {@code rows}, that share its walk count, which becomes
       * the batch multiplicity.
       */
      private int weightRun(RowBuffer tuples, long first, int rows) {
        long walks = tuples.getFixed(first, weightColumn);
        int run = 1;
        while (run < rows && tuples.getFixed(first + run, weightColumn) == walks) {
          run++;
        }
        worker.resultSet().setMultiplicity(walks);
        return run;
      }

      @Override
      public void close() {
        RuntimeException failure = RowBuffer.closeReaders(readers, null);
        try {
          access.close();
        } catch (RuntimeException e) {
          failure = Cleanup.attach(failure, e);
        }
        if (failure != null) {
          throw failure;
        }
      }
    };
  }

  private boolean isSingleState(int chunkPosition) {
    for (int i = 0; i < chunks.length; i++) {
      if (chunks[i] == chunkPosition) {
        return singleState[i];
      }
    }
    return false;
  }

  /** One stored tuple per batch: flat payloads at row 0 of the single-state chunk, lists whole. */
  private StreamingState perTuple(
      WorkerContext worker,
      List<VectorLayout> layouts,
      RowRanges ranges,
      AccumulatedTables.Reader access,
      int operatorId,
      boolean source) {
    DataChunk[] outputs = new DataChunk[chunks.length];
    ValueVector[] columns = new ValueVector[layouts.size()];
    for (int i = 0; i < chunks.length; i++) {
      outputs[i] = worker.chunk(chunks[i]);
      List<VectorLayout> chunkLayouts = new java.util.ArrayList<>();
      for (int c = 0; c < columnChunks.length; c++) {
        if (columnChunks[c] == chunks[i]) {
          chunkLayouts.add(layouts.get(c));
        }
      }
      ValueVector[] installed = VectorLayouts.install(outputs[i], chunkLayouts, worker);
      int slot = 0;
      for (int c = 0; c < columnChunks.length; c++) {
        if (columnChunks[c] == chunks[i]) {
          columns[c] = installed[slot++];
        }
      }
    }
    // The columns of single-state chunks: their chunk keeps the task's flat single value, so the
    // scan declares their one-row window itself instead of resetting the chunk.
    int singleStateColumns = 0;
    for (int c = 0; c < columnChunks.length; c++) {
      singleStateColumns += isSingleState(columnChunks[c]) ? 1 : 0;
    }
    ValueVector[] singleStateVectors = new ValueVector[singleStateColumns];
    for (int c = 0, next = 0; c < columnChunks.length; c++) {
      if (isSingleState(columnChunks[c])) {
        singleStateVectors[next++] = columns[c];
      }
    }
    return new TupleState(
        worker, ranges, access, outputs, columns, singleStateVectors, operatorId, source);
  }

  /**
   * The worker state of a tuple scan: the claimed morsel of tuples, the tuple being emitted, and
   * its lists' piece odometer.
   */
  private final class TupleState extends StreamingState {

    private final RowRanges ranges;
    private final AccumulatedTables.Reader access;
    private final boolean source;
    private final DataChunk[] outputs;
    private final ValueVector[] columns;
    private final ValueVector[] singleStateVectors;
    private final DataChunk[] all;
    private final ValueVector[] flatVectors;
    private final DataChunk[] listChunks;
    private final ValueVector[][] listVectors;
    private final NestedValues[] tupleReaders;
    private final NestedValues[][] listReaders;
    private final long[] listStarts;
    private final int[] listRows;
    private final int[] pieces;
    private final MemoryMetrics metrics;
    private FactorizedTable table;
    private int tableIndex;
    private long tuple;
    private long morselEnd;
    private boolean pending;
    // The list rows [sliceStart, sliceEnd) of the claimed list slice's tuple, -1 for a range.
    private int sliceStart = -1;
    private int sliceEnd;
    // Copied bytes not yet added to the shared memory metrics; see recordCopy.
    private long unrecordedCopies;

    TupleState(
        WorkerContext worker,
        RowRanges ranges,
        AccumulatedTables.Reader access,
        DataChunk[] outputs,
        ValueVector[] columns,
        ValueVector[] singleStateVectors,
        int operatorId,
        boolean source) {
      super(operatorId, worker);
      this.source = source;
      this.ranges = ranges;
      this.access = access;
      this.metrics = worker.governor().metrics();
      this.outputs = outputs;
      this.columns = columns;
      this.singleStateVectors = singleStateVectors;
      this.all = worker.chunks().toArray(DataChunk[]::new);
      int groups = shape.listGroups();
      this.flatVectors = new ValueVector[child.tableLayouts().size()];
      for (int c = 0; c < shape.flatColumns(); c++) {
        flatVectors[c] = columns[shape.flatPayload(c)];
      }
      this.listChunks = new DataChunk[groups];
      this.listVectors = new ValueVector[groups][];
      this.listReaders = new NestedValues[groups][];
      for (int g = 0; g < groups; g++) {
        int[] payloads = shape.listPayloads(g);
        listChunks[g] = worker.chunk(columnChunks[payloads[0]]);
        listVectors[g] = new ValueVector[payloads.length];
        for (int k = 0; k < payloads.length; k++) {
          listVectors[g][k] = columns[payloads[k]];
        }
      }
      this.tupleReaders = RowBuffer.readers(child.tableLayouts(), worker.governor());
      for (int g = 0; g < groups; g++) {
        listReaders[g] =
            RowBuffer.readers(shape.listLayouts(child.layouts(), g), worker.governor());
      }
      this.listStarts = new long[groups];
      this.listRows = new int[groups];
      this.pieces = new int[groups];
    }

    @Override
    public boolean next() {
      worker.checkCancelled(operatorId);
      if (completedEarly()) {
        return false;
      }
      if (!pending) {
        if (tuple + 1 < morselEnd) {
          tuple++;
        } else {
          long range = ranges.next();
          if (range < 0) {
            return nullRow();
          }
          if (ranges.isListSlice(range)) {
            tableIndex = ranges.sliceTable(range);
            tuple = ranges.sliceTuple(range);
            morselEnd = tuple + 1;
            sliceStart = ranges.sliceStart(range);
            sliceEnd = ranges.sliceEnd(range);
          } else {
            tableIndex = ranges.table(range);
            tuple = ranges.start(range, tableIndex);
            morselEnd = tuple + ranges.count(tableIndex, tuple);
          }
          table = access.table(tableIndex);
          if (source) {
            worker.morsels().morselClaimed(operatorId, tuple, morselEnd, null);
            profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
          }
        }
        for (int g = 0; g < pieces.length; g++) {
          listStarts[g] = table.listStart(tuple, g);
          listRows[g] = table.listRows(tuple, g);
          pieces[g] = 0;
        }
        if (ranges.slicesLists()) {
          sliceList();
        }
        pending = true;
      }
      emit();
      advance();
      return true;
    }

    /**
     * Narrows the cut list of the current tuple to the claimed list slice, or, for a heavy tuple of
     * a range, to slice 0.
     */
    private void sliceList() {
      int group = ranges.slicedGroup();
      if (sliceStart >= 0) {
        listStarts[group] += sliceStart;
        listRows[group] = sliceEnd - sliceStart;
        sliceStart = -1;
        return;
      }
      int firstEnd = ranges.firstSliceEnd(tableIndex, tuple);
      if (firstEnd >= 0) {
        listRows[group] = firstEnd;
      }
    }

    /** The row of nulls of an empty optional accumulate, or the end of the source. */
    private boolean nullRow() {
      if (!ranges.takeNullRow()) {
        if (source) {
          worker.morsels().sourceExhausted();
        }
        return false;
      }
      for (int i = 0; i < outputs.length; i++) {
        if (!singleState[i]) {
          outputs[i].reset(1);
        }
      }
      for (ValueVector column : singleStateVectors) {
        column.resetForReuse();
        column.setBaseAndCount(0, 1);
      }
      for (ValueVector column : columns) {
        column.setNull(0);
      }
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
      profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, 1);
      return true;
    }

    /** Writes the current piece of every list and the tuple's flat payloads. */
    private void emit() {
      for (ValueVector column : singleStateVectors) {
        column.resetForReuse();
        column.setBaseAndCount(0, 1);
      }
      long copied =
          shape.flatColumns() == 0
              ? 0
              : table.tuples().copyRowsUnrecorded(tuple, 1, flatVectors, tupleReaders);
      long selected = 1;
      for (int g = 0; g < pieces.length; g++) {
        int capacity = listChunks[g].capacity();
        int offset = pieces[g] * capacity;
        int rows = Math.min(capacity, listRows[g] - offset);
        listChunks[g].reset(rows);
        copied +=
            table
                .list(g)
                .copyRowsUnrecorded(listStarts[g] + offset, rows, listVectors[g], listReaders[g]);
        selected *= rows;
      }
      recordCopy(copied);
      profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, selected);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(all, outputScope, worker.resultSet().multiplicity()));
    }

    /** Steps the pieces' odometer, last list fastest; the tuple is done when it wraps. */
    private void advance() {
      for (int g = pieces.length - 1; g >= 0; g--) {
        if ((long) (pieces[g] + 1) * listChunks[g].capacity() < listRows[g]) {
          pieces[g]++;
          return;
        }
        pieces[g] = 0;
      }
      pending = false;
    }

    /**
     * Counts the bytes copied for one emitted tuple; they reach the shared memory metrics in sums
     * of at least {@link #COPY_FLUSH_BYTES} and when the state closes, not per tuple.
     */
    private void recordCopy(long bytes) {
      unrecordedCopies += bytes;
      if (unrecordedCopies >= COPY_FLUSH_BYTES) {
        flushCopies();
      }
    }

    private void flushCopies() {
      if (unrecordedCopies > 0) {
        metrics.recordCopy(CopyReason.RESULT, unrecordedCopies);
        unrecordedCopies = 0;
      }
    }

    @Override
    public void close() {
      flushCopies();
      RuntimeException failure = RowBuffer.closeReaders(tupleReaders, null);
      for (NestedValues[] readers : listReaders) {
        if (readers != null) {
          failure = RowBuffer.closeReaders(readers, failure);
        }
      }
      try {
        access.close();
      } catch (RuntimeException e) {
        failure = Cleanup.attach(failure, e);
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  @Override
  public String describe() {
    StringBuilder tables = new StringBuilder();
    for (RowBufferSource source : sources) {
      tables.append(tables.isEmpty() ? "#" : ",#").append(source.producer().id());
    }
    return (sources.size() > 1 ? "union of " : "accumulated table of ")
        + tables
        + " columns="
        + scannedNames()
        + (nullRowWhenEmpty ? " null row when empty" : "")
        + (spreadRows ? " spread rows" : "")
        + (chunks.length == 1
            ? " out=chunk " + chunks[0]
            : " out=chunks " + java.util.Arrays.toString(columnChunks) + " one tuple per batch");
  }

  private List<String> scannedNames() {
    List<String> names = shape == null ? child.tableNames() : child.names();
    List<String> result = new java.util.ArrayList<>(scanColumns.length);
    for (int column : scanColumns) {
      result.add(names.get(column));
    }
    return result;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
