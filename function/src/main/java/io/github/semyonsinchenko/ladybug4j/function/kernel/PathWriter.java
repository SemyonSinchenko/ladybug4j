package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;

/**
 * The output cursor of {@code PATH_PACK} (change 114, design D6): writes one batch's {@code
 * RECURSIVE_REL} path values into a result vector of the path layout, a struct of the {@code
 * _NODES} and {@code _RELS} lists. Each element is written field by field from a segment's value
 * through per-segment field maps fixed when the evaluator is created: result field {@code f} of a
 * node or relationship element reads source field {@code map[f]} of the segment's value, or is null
 * where the segment's tables lack that field ({@code -1}), as native {@code
 * PathExpressionEvaluator::copyFieldVectors} does.
 *
 * <p>Segments are the path's pattern elements in order: node values ({@link #NODE}), fixed
 * relationship values ({@link #REL}) and recursive relationship values ({@link #RECURSIVE}). Values
 * are copied through the shared nested copies, without per-row objects; the element domains grow
 * geometrically under the governor and are reused across batches.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), borrowed by the batch's kernel, owned and
 * closed by its evaluator. Not thread-safe.
 */
public final class PathWriter implements AutoCloseable {

  /** A node value segment. */
  public static final int NODE = 0;

  /** A fixed relationship value segment. */
  public static final int REL = 1;

  /** A recursive relationship value segment. */
  public static final int RECURSIVE = 2;

  private final VectorLayout layout;
  private final int[] kinds;
  private final int[][] nodeMaps;
  private final int[][] relMaps;
  private final NestedValues nodeCopies;
  private final NestedValues relCopies;
  private final MemoryScope scope;
  private final ValueVector nullNodeFields;
  private final ValueVector nullRelFields;
  private ValueVector target;
  private VectorView out;
  // Read views of the constant null elements, opened once.
  private final VectorView nullNodeView;
  private final VectorView nullRelView;
  private VectorView nodeOffsets;
  private VectorView relOffsets;
  private int next;
  private int nodeCount;
  private int relCount;
  private long copiedBytes;

  /**
   * @param layout the path layout
   * @param kinds the kind of each segment argument
   * @param nodeMaps per segment, the source field of each result node field ({@code null} for a
   *     relationship segment)
   * @param relMaps per segment, the source field of each result relationship field ({@code null}
   *     for a node segment)
   */
  public PathWriter(
      VectorLayout layout,
      int[] kinds,
      int[][] nodeMaps,
      int[][] relMaps,
      MemoryGovernor governor) {
    if (layout.form() != VectorLayout.Form.STRUCT || layout.childCount() != 2) {
      throw new IllegalArgumentException("a path writer needs a path layout: " + layout);
    }
    this.layout = layout;
    this.kinds = kinds.clone();
    this.nodeMaps = nodeMaps.clone();
    this.relMaps = relMaps.clone();
    VectorLayout nodeElement = layout.child(0).child(0);
    VectorLayout relElement = layout.child(1).child(0);
    NestedValues nodes = null;
    NestedValues rels = null;
    MemoryScope created = null;
    ValueVector nullNodes = null;
    ValueVector nullRels = null;
    try {
      nodes = new NestedValues(nodeElement, governor);
      rels = new NestedValues(relElement, governor);
      created = MemoryScope.create("path-writer", ScopeRole.WORKER);
      nullNodes = nullValue(nodeElement, governor, created);
      nullRels = nullValue(relElement, governor, created);
    } catch (RuntimeException | Error failure) {
      if (nullRels != null) {
        nullRels.close();
      }
      if (nullNodes != null) {
        nullNodes.close();
      }
      if (created != null) {
        created.close();
      }
      if (rels != null) {
        rels.close();
      }
      if (nodes != null) {
        nodes.close();
      }
      throw failure;
    }
    this.nodeCopies = nodes;
    this.relCopies = rels;
    this.scope = created;
    this.nullNodeFields = nullNodes;
    this.nullRelFields = nullRels;
    this.nullNodeView = nullNodes.storeView();
    this.nullRelView = nullRels.storeView();
  }

  /** A one-row element whose every field is null: the source of an absent field. */
  private static ValueVector nullValue(
      VectorLayout element, MemoryGovernor governor, MemoryScope scope) {
    ValueVector value = ValueVector.allocateChild(element, 1, governor, scope, 1);
    try {
      value.setBaseAndCount(0, 1);
      VectorView view = value.openWriteView(0, 1);
      for (int f = 0; f < element.childCount(); f++) {
        if (element.child(f).nullable()) {
          view.child(f).setNull(0);
        }
      }
      return value;
    } catch (RuntimeException | Error failure) {
      value.close();
      throw failure;
    }
  }

  /** The output layout. */
  public VectorLayout layout() {
    return layout;
  }

  /** The kind of segment argument {@code index}. */
  public int kind(int index) {
    return kinds[index];
  }

  /**
   * Binds the batch's result vector, reset and windowed to {@code [0, count)} at base zero.
   *
   * @throws IllegalArgumentException for a vector of another layout or a nonzero base
   */
  public void bind(ValueVector result) {
    if (!result.layout().equals(layout) || result.base() != 0) {
      throw new IllegalArgumentException("path writer of " + layout + " bound to " + result);
    }
    target = result;
    out = result.openWriteView(0, result.count());
    nodeOffsets = out.child(0);
    relOffsets = out.child(1);
    nodeOffsets.setListOffset(0, 0);
    relOffsets.setListOffset(0, 0);
    result.child(0).child(0).setBaseAndCount(0, 0);
    result.child(1).child(0).setBaseAndCount(0, 0);
    next = 0;
    nodeCount = 0;
    relCount = 0;
    copiedBytes = 0;
  }

  /** Starts the path at {@code position}, after empty placeholders for every skipped row. */
  public void begin(int position) {
    fillTo(position);
  }

  /** Appends a node element read from row {@code row} of segment {@code segment}'s node value. */
  public void appendNode(int segment, VectorView node, int row) {
    ValueVector elements = target.child(0).child(0);
    reserve(target.child(0), nodeCount + 1);
    copiedBytes +=
        copyElement(nodeCopies, nodeMaps[segment], node, row, nullNodeView, elements, nodeCount);
    nodeCount++;
    elements.setBaseAndCount(0, nodeCount);
  }

  /**
   * Appends a relationship element read from row {@code row} of segment {@code segment}'s value.
   */
  public void appendRel(int segment, VectorView rel, int row) {
    ValueVector elements = target.child(1).child(0);
    reserve(target.child(1), relCount + 1);
    copiedBytes +=
        copyElement(relCopies, relMaps[segment], rel, row, nullRelView, elements, relCount);
    relCount++;
    elements.setBaseAndCount(0, relCount);
  }

  /** Ends the path at {@code position} as a valid value. */
  public void end(int position) {
    nodeOffsets.setListOffset(position + 1, nodeCount);
    relOffsets.setListOffset(position + 1, relCount);
    nodeOffsets.setValid(position);
    relOffsets.setValid(position);
    out.setValid(position);
    next = position + 1;
  }

  /** A path is never null; a skipped row becomes an empty placeholder path. */
  public void setNull(int position) {
    fillTo(position + 1);
  }

  /** Writes placeholders for the rows after the last written one; the batch is then complete. */
  public void finish() {
    fillTo(target.count());
    target.child(0).setBaseAndCount(0, target.count());
    target.child(1).setBaseAndCount(0, target.count());
    target = null;
    out = null;
    nodeOffsets = null;
    relOffsets = null;
  }

  /** The descendant bytes copied since the last {@link #bind} or take; resets the count. */
  public long takeCopiedBytes() {
    long copied = copiedBytes;
    copiedBytes = 0;
    return copied;
  }

  @Override
  public void close() {
    target = null;
    out = null;
    nullRelFields.close();
    nullNodeFields.close();
    scope.close();
    relCopies.close();
    nodeCopies.close();
  }

  /** Empty paths at rows {@code [next, end)}, keeping both lists' offsets monotonic. */
  private void fillTo(int end) {
    for (int row = next; row < end; row++) {
      nodeOffsets.setListOffset(row + 1, nodeCount);
      relOffsets.setListOffset(row + 1, relCount);
    }
    if (end > next) {
      next = end;
    }
  }

  private static void reserve(ValueVector list, int rows) {
    ValueVector elements = list.child(0);
    if (rows > elements.capacity()) {
      list.ensureChildCapacity(0, rows);
    }
  }

  /** Copies every result field of one element, null where the segment lacks the field. */
  private long copyElement(
      NestedValues copies,
      int[] map,
      VectorView source,
      int row,
      VectorView nullView,
      ValueVector elements,
      int targetRow) {
    long copied = 0;
    for (int f = 0; f < map.length; f++) {
      int from = map[f];
      copied +=
          from < 0
              ? copies.writeChildRange(0, f, nullView.child(f), 0, 1, elements.child(f), targetRow)
              : copies.writeChildRange(
                  0, f, source.child(from), row, 1, elements.child(f), targetRow);
    }
    return copied;
  }
}
