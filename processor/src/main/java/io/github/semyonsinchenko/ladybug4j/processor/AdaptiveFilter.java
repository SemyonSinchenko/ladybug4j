package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import java.util.Arrays;
import java.util.List;

/**
 * A run of adjacent error-free filters evaluated as one operator (native type {@code FILTER}),
 * marked by the opt-in rule {@code AdaptiveConjunctOrder}. Each worker refines the selection
 * conjunct by conjunct as {@link Filter} does, stopping at the first conjunct that leaves the batch
 * empty, and starts in application order (the filter nearest the source first). Conjuncts whose
 * result is flat run first in application order: each decides a whole batch at once.
 *
 * <p>When two to {@value #MAX_ORDERED} conjuncts are unflat and all refine one chunk, the worker
 * orders them from samples. On a sampled batch it evaluates every unflat conjunct alone on the full
 * input, timing each (a time counts for at most {@value #MAX_COST_RATIO} times the batch's least),
 * records as a bit pattern which conjuncts every input row passes, and counts the rows of every
 * pattern. Every batch is sampled until {@value #REORDER_ROWS} rows were sampled, then every
 * {@value #SAMPLE_PERIOD}th batch. Each time {@value #REORDER_ROWS} more rows were sampled, the
 * worker takes the order of least expected time by an exact dynamic program over the sets of
 * conjuncts already applied: a conjunct costs its observed time per row times the rows that pass
 * every conjunct before it, counted from the patterns, so correlated conjuncts are ordered by their
 * joint pass rates rather than by their pass rates alone. The counts and times are then halved, so
 * the order follows drift in the data. Every conjunct is error-free, so every order gives the rows
 * of the filters alone and raises nothing.
 *
 * <p>An unflat conjunct's chunk is a group a flatten may re-emit, so, as {@link Filter} does, the
 * operator saves the selection of every chunk a conjunct refines after each pull and restores it
 * before the next. The operator is not a member of an expression-stage region: it ends one, and its
 * conjuncts run on the interpreter.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the evaluators, saved selections,
 * patterns and counts are worker-local and allocated once per worker.
 */
final class AdaptiveFilter implements PhysicalOperator {

  /** The most unflat conjuncts the filter orders; with more, it keeps application order. */
  static final int MAX_ORDERED = 6;

  /** After the first order, every this many batches is sampled. */
  static final int SAMPLE_PERIOD = 64;

  /** The sampled rows between two orderings. */
  static final int REORDER_ROWS = 8192;

  /**
   * The most times the fastest conjunct's time one conjunct's time counts for in one sampled batch,
   * so a preemption or a pause inside one timed call does not rank a cheap conjunct as expensive.
   */
  static final int MAX_COST_RATIO = 16;

  private final int id;
  private final PhysicalOperator child;
  private final List<ExpressionDescription> predicates;
  private final int[] outputScope;
  private final int hash;

  /** {@code predicates} in application order, the one nearest the source first. */
  AdaptiveFilter(
      int id, PhysicalOperator child, List<ExpressionDescription> predicates, int[] outputScope) {
    if (predicates.size() < 2) {
      throw new IllegalArgumentException("an adaptive filter needs two conjuncts or more");
    }
    for (ExpressionDescription predicate : predicates) {
      if (ExpressionDescription.mayRaise(predicate)) {
        throw new IllegalArgumentException(
            "adaptive filter conjunct may raise: " + predicate.source().renderedText());
      }
    }
    this.id = id;
    this.child = child;
    this.predicates = List.copyOf(predicates);
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.FILTER.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.FILTER;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  List<ExpressionDescription> predicates() {
    return predicates;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return new State(worker, input);
  }

  /** The worker-local evaluation: evaluators, saved selections, order, patterns and counts. */
  final class State extends StreamingState {
    private final DataChunk[] chunks;
    private final ExpressionEvaluator[] evaluators;
    private final DataChunk[] selectChunks;
    private final boolean[] flat;
    private final DataChunk[] savedChunks;
    private final SavedSelection[] saved;
    // Flat conjuncts first in application order, then the unflat ones; the tail from flatCount on
    // is what sampling reorders.
    private final int[] order;
    private final int flatCount;
    private final OperatorLocalState input;
    private boolean edited;
    private long batches;
    // Sampling state, null when the filter keeps application order.
    private final int[] unflat;
    private final SavedSelection sampleInput;
    private final byte[] patterns;
    private final SelectionCursor cursor;
    private final double[] patternRows;
    private final double[] costNanos;
    private final long[] batchNanos;
    private final double[] survivors;
    private final double[] best;
    private final int[] choice;
    private long sampledRows;
    private long rowsSinceOrder;

    State(WorkerContext worker, OperatorLocalState input) {
      super(id, worker);
      this.input = input;
      int count = predicates.size();
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      this.evaluators = new ExpressionEvaluator[count];
      this.selectChunks = new DataChunk[count];
      this.flat = new boolean[count];
      DataChunk[] distinct = new DataChunk[count];
      int distinctCount = 0;
      try {
        for (int c = 0; c < count; c++) {
          ExpressionEvaluator evaluator =
              ExpressionEvaluators.create(
                  predicates.get(c),
                  worker.chunks(),
                  worker.parameters(),
                  worker.governor(),
                  worker.scope());
          evaluators[c] = evaluator;
          flat[c] = evaluator.isResultFlat();
          selectChunks[c] = flat[c] ? chunks[0] : owningChunk(evaluator, predicates.get(c));
          if (!flat[c] && indexOf(distinct, distinctCount, selectChunks[c]) < 0) {
            distinct[distinctCount++] = selectChunks[c];
          }
        }
      } catch (RuntimeException failure) {
        closeEvaluators(failure);
        throw failure;
      }
      this.savedChunks = new DataChunk[distinctCount];
      this.saved = new SavedSelection[distinctCount];
      for (int s = 0; s < distinctCount; s++) {
        savedChunks[s] = distinct[s];
        saved[s] = new SavedSelection(distinct[s].capacity());
      }
      this.order = new int[count];
      int flats = 0;
      for (int c = 0; c < count; c++) {
        if (flat[c]) {
          order[flats++] = c;
        }
      }
      this.flatCount = flats;
      for (int c = 0, k = flats; c < count; c++) {
        if (!flat[c]) {
          order[k++] = c;
        }
      }
      int unflatCount = count - flats;
      if (distinctCount == 1 && unflatCount >= 2 && unflatCount <= MAX_ORDERED) {
        int subsets = 1 << unflatCount;
        this.unflat = Arrays.copyOfRange(order, flats, count);
        this.sampleInput = new SavedSelection(savedChunks[0].capacity());
        this.patterns = new byte[savedChunks[0].capacity()];
        this.cursor = new SelectionCursor();
        this.patternRows = new double[subsets];
        this.costNanos = new double[unflatCount];
        this.batchNanos = new long[unflatCount];
        this.survivors = new double[subsets];
        this.best = new double[subsets];
        this.choice = new int[subsets];
      } else {
        this.unflat = null;
        this.sampleInput = null;
        this.patterns = null;
        this.cursor = null;
        this.patternRows = null;
        this.costNanos = null;
        this.batchNanos = null;
        this.survivors = null;
        this.best = null;
        this.choice = null;
      }
    }

    private DataChunk owningChunk(ExpressionEvaluator evaluator, ExpressionDescription predicate) {
      for (DataChunk chunk : chunks) {
        if (chunk.state() == evaluator.resultVector().state()) {
          return chunk;
        }
      }
      throw new IllegalStateException(
          "filter " + predicate.source().renderedText() + " has no chunk owning its row domain");
    }

    @Override
    public boolean next() {
      while (true) {
        if (edited) {
          for (int s = 0; s < saved.length; s++) {
            saved[s].restore(savedChunks[s]);
          }
          edited = false;
        }
        if (!input.getNextTuple()) {
          return false;
        }
        for (int s = 0; s < saved.length; s++) {
          saved[s].save(savedChunks[s]);
        }
        edited = saved.length > 0;
        boolean passed = sampleNow() ? sampleAndEvaluate() : evaluate(0);
        if (passed) {
          profile.add(
              QueryProfile.Metric.OUTPUT_ROWS,
              operatorId,
              SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
          return true;
        }
      }
    }

    /** Whether the pulled batch is sampled: every batch before the first order, then a period. */
    private boolean sampleNow() {
      if (unflat == null) {
        return false;
      }
      long batch = batches++;
      return sampledRows < REORDER_ROWS || batch % SAMPLE_PERIOD == 0;
    }

    /**
     * Runs the conjuncts from {@code from} on in order on the pulled batch; whether every row set
     * stayed non-empty.
     */
    private boolean evaluate(int from) {
      long scalarRows = 0;
      boolean passed = true;
      for (int k = from; k < order.length; k++) {
        int c = order[k];
        DataChunk chunk = selectChunks[c];
        scalarRows += flat[c] ? 1 : chunk.state().selection().selectedCount();
        if (!evaluators[c].select(chunk)) {
          passed = false;
          break;
        }
      }
      profile.add(QueryProfile.Metric.SCALAR_ROWS, operatorId, scalarRows);
      return passed;
    }

    /**
     * Runs the flat conjuncts, then samples every unflat conjunct alone on the remaining input and
     * finally runs them in order; whether every row set stayed non-empty.
     */
    private boolean sampleAndEvaluate() {
      if (flatCount > 0 && !evaluateFlat()) {
        return false;
      }
      DataChunk chunk = savedChunks[0];
      sampleInput.save(chunk);
      int rows = sampleInput.selected();
      for (int i = 0; i < rows; i++) {
        patterns[sampleInput.position(i)] = 0;
      }
      for (int u = 0; u < unflat.length; u++) {
        if (u > 0) {
          sampleInput.restore(chunk);
        }
        sampleConjunct(u, chunk);
      }
      addCosts();
      for (int i = 0; i < rows; i++) {
        patternRows[patterns[sampleInput.position(i)]] += 1.0;
      }
      profile.add(QueryProfile.Metric.SCALAR_ROWS, operatorId, (long) rows * unflat.length);
      sampledRows += rows;
      rowsSinceOrder += rows;
      if (rowsSinceOrder >= REORDER_ROWS) {
        reorder();
      }
      sampleInput.restore(chunk);
      return evaluate(flatCount);
    }

    private boolean evaluateFlat() {
      for (int k = 0; k < flatCount; k++) {
        int c = order[k];
        profile.add(QueryProfile.Metric.SCALAR_ROWS, operatorId, 1L);
        if (!evaluators[c].select(selectChunks[c])) {
          return false;
        }
      }
      return true;
    }

    /** Times unflat conjunct {@code u} on the chunk's selection and marks the rows it passes. */
    private void sampleConjunct(int u, DataChunk chunk) {
      long start = System.nanoTime();
      boolean any = evaluators[unflat[u]].select(chunk);
      batchNanos[u] = System.nanoTime() - start;
      if (!any) {
        return;
      }
      byte bit = (byte) (1 << u);
      cursor.reset(chunk.state().selection());
      for (int position = cursor.next(); position >= 0; position = cursor.next()) {
        patterns[position] |= bit;
      }
    }

    /**
     * Adds the sampled batch's conjunct times, each at most {@value #MAX_COST_RATIO} times the
     * least.
     */
    private void addCosts() {
      long least = Long.MAX_VALUE;
      for (long nanos : batchNanos) {
        least = Math.min(least, nanos);
      }
      long cap = Math.max(1L, least) * MAX_COST_RATIO;
      for (int u = 0; u < batchNanos.length; u++) {
        costNanos[u] += Math.min(batchNanos[u], cap);
      }
    }

    /**
     * Takes the order of least expected time per batch and halves the counts. The rows reaching a
     * conjunct after the set {@code S} of conjuncts are those whose pattern contains {@code S}; the
     * least time to apply {@code S} is the least, over its last conjunct {@code j}, of the time for
     * {@code S} without {@code j} plus {@code j}'s time per row times those rows.
     */
    private void reorder() {
      int count = unflat.length;
      int subsets = 1 << count;
      System.arraycopy(patternRows, 0, survivors, 0, subsets);
      for (int bit = 0; bit < count; bit++) {
        for (int set = subsets - 1; set >= 0; set--) {
          if ((set & (1 << bit)) == 0) {
            survivors[set] += survivors[set | (1 << bit)];
          }
        }
      }
      double rows = Math.max(1.0, survivors[0]);
      best[0] = 0.0;
      for (int set = 1; set < subsets; set++) {
        double least = Double.MAX_VALUE;
        int last = -1;
        for (int j = 0; j < count; j++) {
          if ((set & (1 << j)) != 0) {
            int before = set & ~(1 << j);
            double time = best[before] + costNanos[j] / rows * survivors[before];
            if (time < least) {
              least = time;
              last = j;
            }
          }
        }
        best[set] = least;
        choice[set] = last;
      }
      for (int set = subsets - 1, k = order.length - 1; set != 0; k--) {
        int last = choice[set];
        order[k] = unflat[last];
        set &= ~(1 << last);
      }
      for (int p = 0; p < subsets; p++) {
        patternRows[p] *= 0.5;
      }
      for (int u = 0; u < count; u++) {
        costNanos[u] *= 0.5;
      }
      rowsSinceOrder = 0;
    }

    @Override
    public void close() {
      closeEvaluators(null);
    }

    private void closeEvaluators(RuntimeException pending) {
      RuntimeException failure = pending;
      for (ExpressionEvaluator evaluator : evaluators) {
        if (evaluator == null) {
          continue;
        }
        try {
          evaluator.close();
        } catch (RuntimeException closing) {
          if (failure == null) {
            failure = closing;
          } else if (failure != closing) {
            failure.addSuppressed(closing);
          }
        }
      }
      if (failure != null && failure != pending) {
        throw failure;
      }
    }
  }

  private static int indexOf(DataChunk[] chunks, int count, DataChunk chunk) {
    for (int i = 0; i < count; i++) {
      if (chunks[i] == chunk) {
        return i;
      }
    }
    return -1;
  }

  @Override
  public String describe() {
    StringBuilder text = new StringBuilder("predicates=[");
    for (int c = 0; c < predicates.size(); c++) {
      text.append(c == 0 ? "" : ", ").append(predicates.get(c).source().renderedText());
    }
    return text.append("] adaptiveOrder").toString();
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
