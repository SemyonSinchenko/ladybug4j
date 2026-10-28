package io.github.semyonsinchenko.ladybug4j.codegen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The partition of a classified stage IR into runs (design D4). A run is one loop over one row
 * domain, evaluated for the whole batch before the next run starts:
 *
 * <ul>
 *   <li>a vector block: consecutive vector-class nodes of one domain, 64 rows per word, Vector API
 *       lanes on the dense path and selected rows on the scalar selected path;
 *   <li>a scalar island: consecutive scalar-lane nodes of one domain, over the selected rows;
 *   <li>a batch run: flat nodes and flat filters, once per batch.
 * </ul>
 *
 * <p>Nodes keep scalar post-order. A fallible node is a run of its own, so it runs over the
 * selection current at its position and reports the scalar first error. A refinement joins the
 * current block or island of its domain, so later nodes of that domain see the refined working
 * mask; a run's refinements are checked for an empty selection when the run ends. Flat nodes join
 * the prelude of the current block or island, evaluated before its loop, unless the run already
 * refined its selection: a flat node must not run before a filter that could drop the batch.
 *
 * <p>A value lives in registers when every reader is in its own run. A value read by a later run is
 * materialized in stage-owned scratch, unless a projection writes it, in which case the output
 * vector is its storage. Flat values live in frame batch slots.
 */
final class Partition {

  /** The loop form of a run. */
  enum Kind {
    VECTOR,
    ISLAND,
    BATCH
  }

  /** Where a node's value lives between its producer and its readers. */
  enum Storage {
    LEAF,
    REGISTER,
    SCRATCH,
    OUTPUT,
    BATCH
  }

  /**
   * One run.
   *
   * @param domain the chunk position of a block or island, {@link StageIR#FLAT} for a batch run
   * @param prelude flat nodes evaluated once before the loop
   * @param events the call nodes and actions of the loop body (or of a batch run), in order
   */
  record Run(
      int index,
      Kind kind,
      int domain,
      List<Integer> prelude,
      List<StageIR.Event> events,
      boolean fallible) {

    boolean refines() {
      for (StageIR.Event event : events) {
        if (event.action() instanceof StageIR.RefineSelection) {
          return true;
        }
      }
      return false;
    }

    int nodeCount() {
      int count = prelude.size();
      for (StageIR.Event event : events) {
        if (event.action() == null) {
          count++;
        }
      }
      return count;
    }
  }

  private final StageIR ir;
  private final List<Run> runs;
  private final int[] runOf;
  private final Storage[] storage;
  private final int[] storageIndex;
  private final List<Integer> scratch;
  private final List<Integer> batch;
  private final String ineligible;

  private Partition(
      StageIR ir,
      List<Run> runs,
      int[] runOf,
      Storage[] storage,
      int[] storageIndex,
      List<Integer> scratch,
      List<Integer> batch,
      String ineligible) {
    this.ir = ir;
    this.runs = List.copyOf(runs);
    this.runOf = runOf;
    this.storage = storage;
    this.storageIndex = storageIndex;
    this.scratch = List.copyOf(scratch);
    this.batch = List.copyOf(batch);
    this.ineligible = ineligible;
  }

  /**
   * Partitions {@code ir} classified as {@code classes}, starting a new run whenever one reaches
   * {@code maxNodesPerRun} nodes.
   */
  static Partition of(StageIR ir, List<Capabilities.Classification> classes, int maxNodesPerRun) {
    List<Draft> drafts = new ArrayList<>();
    Draft current = null;
    for (StageIR.Event event : ir.events()) {
      if (event.action() instanceof StageIR.WriteColumn) {
        continue;
      }
      if (event.action() instanceof StageIR.RefineSelection refine) {
        if (refine.domain() == StageIR.FLAT) {
          if (current == null || current.kind != Kind.BATCH) {
            current = add(drafts, new Draft(Kind.BATCH, StageIR.FLAT, false));
          }
        } else if (current == null
            || current.kind == Kind.BATCH
            || current.domain != refine.domain()
            || current.fallible) {
          current = add(drafts, new Draft(Kind.VECTOR, refine.domain(), false));
        }
        current.events.add(event);
        continue;
      }
      StageIR.Node node = ir.nodes().get(event.node());
      Kind kind = kindOf(classes.get(node.id()).nodeClass());
      if (kind == Kind.BATCH) {
        if (current != null
            && current.kind != Kind.BATCH
            && !current.fallible
            && !current.refines()
            && current.nodeCount() < maxNodesPerRun) {
          current.prelude.add(node.id());
        } else if (current != null
            && current.kind == Kind.BATCH
            && current.nodeCount() < maxNodesPerRun) {
          current.events.add(event);
        } else {
          current = add(drafts, new Draft(Kind.BATCH, StageIR.FLAT, false));
          current.events.add(event);
        }
        continue;
      }
      boolean joins =
          current != null
              && current.kind == kind
              && current.domain == node.domain()
              && !current.fallible
              && !node.fallible()
              && current.nodeCount() < maxNodesPerRun;
      if (!joins
          && current != null
          && current.kind == Kind.BATCH
          && !current.refines()
          && current.nodeCount() < maxNodesPerRun) {
        // A batch run without a filter becomes the prelude of the block or island that follows.
        for (StageIR.Event batchEvent : current.events) {
          current.prelude.add(batchEvent.node());
        }
        current.events.clear();
        current.kind = kind;
        current.domain = node.domain();
        current.fallible = node.fallible();
        joins = true;
      }
      if (!joins) {
        current = add(drafts, new Draft(kind, node.domain(), node.fallible()));
      }
      current.events.add(event);
    }
    return build(ir, classes, drafts);
  }

  private static Draft add(List<Draft> drafts, Draft draft) {
    drafts.add(draft);
    return draft;
  }

  private static Kind kindOf(NodeClass nodeClass) {
    return switch (nodeClass) {
      case VECTOR_DENSE, VECTOR_MASKED -> Kind.VECTOR;
      case SCALAR_LANE -> Kind.ISLAND;
      case VECTOR_GATHER, SCALAR_BATCH, BARRIER, SIDE_EFFECT, UNSUPPORTED -> Kind.BATCH;
    };
  }

  private static Partition build(
      StageIR ir, List<Capabilities.Classification> classes, List<Draft> drafts) {
    int nodeCount = ir.nodes().size();
    int[] runOf = new int[nodeCount];
    Arrays.fill(runOf, -1);
    int[] eventRun = new int[ir.events().size()];
    Arrays.fill(eventRun, -1);
    List<Run> runs = new ArrayList<>();
    for (int r = 0; r < drafts.size(); r++) {
      Draft draft = drafts.get(r);
      runs.add(
          new Run(
              r,
              draft.kind,
              draft.domain,
              List.copyOf(draft.prelude),
              List.copyOf(draft.events),
              draft.fallible));
      for (int node : draft.prelude) {
        runOf[node] = r;
      }
      for (StageIR.Event event : draft.events) {
        eventRun[event.index()] = r;
        if (event.action() == null) {
          runOf[event.node()] = r;
        }
      }
    }
    String ineligible = null;
    Storage[] storage = new Storage[nodeCount];
    int[] storageIndex = new int[nodeCount];
    Arrays.fill(storageIndex, -1);
    boolean[] crossesRuns = new boolean[nodeCount];
    for (StageIR.Event event : ir.events()) {
      if (event.action() instanceof StageIR.WriteColumn) {
        continue;
      }
      List<Integer> reads =
          event.action() != null
              ? List.of(event.action().node())
              : ir.nodes().get(event.node()).inputs();
      int reader = eventRun[event.index()];
      for (int read : reads) {
        if (runOf[read] >= 0 && runOf[read] != reader) {
          crossesRuns[read] = true;
        }
      }
    }
    int[] written = new int[nodeCount];
    Arrays.fill(written, -1);
    for (StageIR.WriteColumn write : ir.writes()) {
      StageIR.Node node = ir.nodes().get(write.node());
      if (node.leaf() || node.op() == StageIR.Op.UNSUPPORTED) {
        ineligible = "projection #" + write.operatorId() + " writes a constant or input column";
      } else if (written[node.id()] >= 0) {
        ineligible = "n" + node.id() + " is projected twice";
      } else {
        written[node.id()] = write.output();
      }
    }
    List<Integer> scratch = new ArrayList<>();
    List<Integer> batch = new ArrayList<>();
    for (StageIR.Node node : ir.nodes()) {
      int id = node.id();
      if (node.leaf() || node.op() == StageIR.Op.UNSUPPORTED) {
        storage[id] = Storage.LEAF;
      } else if (kindOf(classes.get(id).nodeClass()) == Kind.BATCH) {
        storage[id] = Storage.BATCH;
        storageIndex[id] = batch.size();
        batch.add(id);
      } else if (written[id] >= 0) {
        storage[id] = Storage.OUTPUT;
        storageIndex[id] = written[id];
      } else if (crossesRuns[id]) {
        storage[id] = Storage.SCRATCH;
        storageIndex[id] = scratch.size();
        scratch.add(id);
      } else {
        storage[id] = Storage.REGISTER;
      }
    }
    return new Partition(ir, runs, runOf, storage, storageIndex, scratch, batch, ineligible);
  }

  /** The runs in evaluation order. */
  List<Run> runs() {
    return runs;
  }

  /** The run evaluating node {@code node}, or -1 for a leaf. */
  int runOf(int node) {
    return runOf[node];
  }

  /** Where node {@code node}'s value lives. */
  Storage storage(int node) {
    return storage[node];
  }

  /** The scratch, output, or batch-slot index of node {@code node}, or -1. */
  int storageIndex(int node) {
    return storageIndex[node];
  }

  /** The materialized nodes, in scratch-column order. */
  List<Integer> scratch() {
    return scratch;
  }

  /** The flat nodes, in batch-slot order. */
  List<Integer> batch() {
    return batch;
  }

  /** The reason the partition cannot be generated, or {@code null}. */
  String ineligible() {
    return ineligible;
  }

  StageIR ir() {
    return ir;
  }

  private static final class Draft {
    Kind kind;
    int domain;
    boolean fallible;
    final List<Integer> prelude = new ArrayList<>();
    final List<StageIR.Event> events = new ArrayList<>();

    Draft(Kind kind, int domain, boolean fallible) {
      this.kind = kind;
      this.domain = domain;
      this.fallible = fallible;
    }

    boolean refines() {
      for (StageIR.Event event : events) {
        if (event.action() instanceof StageIR.RefineSelection) {
          return true;
        }
      }
      return false;
    }

    int nodeCount() {
      int count = prelude.size();
      for (StageIR.Event event : events) {
        if (event.action() == null) {
          count++;
        }
      }
      return count;
    }
  }
}
