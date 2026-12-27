package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.Int128Definitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The one shared owner of nested value operations: append, range and gather copies between nested
 * vectors and materialized nested stores, and the native key hash, equality, and lexicographic
 * comparison of nested values. Every operator that stores, moves, hashes, or compares nested values
 * goes through an instance of this class; scalar leaves go through the existing {@code *Values}
 * owners, {@link KeyHashing}, and the {@code *Definitions} kernels, so no leaf semantics exist
 * twice.
 *
 * <p>Shape: an instance resolves one complete schema once at construction into preorder node arrays
 * (layout, form, child nodes, leaf key type). Data traversal is per batch and per schema node,
 * never per row and never by Java recursion over values: a top-down pass expands the selected
 * parent rows of each node into the child rows they reference (list elements, fixed-list slots,
 * struct fields, active union members), using reusable primitive scratch, then a per-node loop
 * copies or evaluates leaves, and for hash, equality, and comparison a bottom-up pass folds child
 * results into parents. Each node dispatches on its form once per batch.
 *
 * <p>Semantics, pinned to Ladybug {@code v0.22.1} ({@code src/function/vector_hash_functions.cpp},
 * {@code src/function/comparison_functions.cpp}):
 *
 * <ul>
 *   <li>Hash: a null value at any level hashes {@code NativeFormat.HASH_NULL}. A list or fixed list
 *       folds its element hashes left to right from {@code HASH_NULL} with {@code combine(previous,
 *       element)}. A struct starts from its first field's hash and folds each later field with
 *       {@code combine(field, previous)}, native's argument order. A dense union hashes as native's
 *       {@code STRUCT(tag UINT16, members)}: the tag's integer hash, then every member in order
 *       with the inactive members as {@code HASH_NULL}. Union nullness comes from the parent
 *       validity bitmap, so a valid union whose active value is null hashes as a non-null struct
 *       with one null field.
 *   <li>Equality: two nulls are equal and a null never equals a value; lists need equal lengths and
 *       equal elements; structs equal fields in order; unions equal parent validity, tags and
 *       active values, so a valid union with a null active value is not equal to a null union.
 *       Floating leaves use IEEE equality, never comparator zero.
 *   <li>Comparison: lexicographic by first difference; a null orders after every value and equal to
 *       another null; on an equal common prefix the shorter list orders first; a union orders by
 *       parent validity, tag, then its active value.
 * </ul>
 *
 * <p>Copies produce canonical Arrow storage: a target writes rows in order, list children and union
 * members append at their current count (growing geometrically), and a null list stores no
 * elements. A materialized store is a parentless child-domain {@link ValueVector} from {@link
 * #newStore}; its row count is maintained by the copy operations.
 *
 * <p>Lifetime: one instance per worker and column ({@code WORKER_LOCAL}): its scratch grows
 * geometrically and is reused, so steady-state batches allocate no heap arrays. Growth beyond the
 * initial schema-sized arrays is reserved under the owner's governor before allocation, and the
 * owner closes the instance to return it. Hash and comparison entry points take each operand's
 * complete key shape and reject one that is not the admitted shape. Not thread-safe. It retains no
 * vector, view, or segment beyond a call.
 */
public final class NestedValues implements AutoCloseable {

  private static final int UNRESOLVED = Integer.MIN_VALUE;

  private final VectorLayout layout;
  private final KeyShape shape;
  private final int nodes;
  private final VectorLayout[] layouts;
  private final VectorLayout.Form[] forms;
  private final int[][] childNodes;
  // The preorder node after each node's subtree.
  private final int[] subtreeEnds;
  private final ValueForm[] leafForms;
  private final KeyType[] leafKeys;
  private final LogicalTypeId[] leafLogical;
  // Whether each node's subtree holds an INTERVAL leaf.
  private final boolean[] intervalSubtrees;

  // Per-node scratch, grown geometrically and reused across batches.
  private final int[][] left;
  private final int[][] right;
  private final int[] counts;
  private final int[][] segments;
  private final int[][] segmentEnds;
  private final int[][] tags;
  private final long[][] hashes;
  private final int[][] states;
  private final VectorView[] leftViews;
  private final VectorView[] rightViews;
  private final ValueVector[] targets;
  private final int[] targetRows;
  private VectorLayout acceptedLayout;
  private VectorLayout acceptedElementLayout;
  private final MemoryGovernor governor;
  // Heap scratch bytes grown beyond the initial schema-sized arrays, accounted under the governor.
  private long accountedBytes;
  private boolean closed;

  /**
   * Copy operations over {@code layout}; hash, equality, and comparison need a {@link KeyShape}.
   * Traversal scratch beyond its initial schema-sized arrays is reserved under {@code governor}
   * before it is allocated, so a value with many children fails with the managed memory error
   * instead of growing outside the budget; {@link #close()} returns it.
   */
  public NestedValues(VectorLayout layout, MemoryGovernor governor) {
    this(layout, null, governor);
  }

  /** Copy, hash, equality and, for orderable shapes, comparison over the admitted {@code shape}. */
  public NestedValues(KeyShape shape, MemoryGovernor governor) {
    this(shape.layout(), shape, governor);
  }

  private NestedValues(VectorLayout layout, KeyShape shape, MemoryGovernor governor) {
    if (governor == null) {
      throw new IllegalArgumentException("nested value operations need a governor");
    }
    this.governor = governor;
    if (!layout.isNested()) {
      throw new IllegalArgumentException("nested value operations need a nested layout: " + layout);
    }
    this.layout = layout;
    this.shape = shape;
    List<VectorLayout> nodeLayouts = new ArrayList<>();
    List<KeyShape> nodeShapes = new ArrayList<>();
    List<int[]> children = new ArrayList<>();
    flatten(layout, shape, nodeLayouts, nodeShapes, children);
    this.nodes = nodeLayouts.size();
    this.layouts = nodeLayouts.toArray(new VectorLayout[0]);
    this.forms = new VectorLayout.Form[nodes];
    this.childNodes = children.toArray(new int[0][]);
    this.subtreeEnds = new int[nodes];
    for (int node = nodes - 1; node >= 0; node--) {
      int end = node + 1;
      for (int child : childNodes[node]) {
        end = Math.max(end, subtreeEnds[child]);
      }
      subtreeEnds[node] = end;
    }
    this.leafForms = new ValueForm[nodes];
    this.leafKeys = new KeyType[nodes];
    this.leafLogical = new LogicalTypeId[nodes];
    for (int node = 0; node < nodes; node++) {
      forms[node] = layouts[node].form();
      if (!layouts[node].isNested()) {
        leafForms[node] = ValueForm.of(layouts[node]);
        KeyShape leaf = nodeShapes.get(node);
        if (leaf != null) {
          leafKeys[node] = leaf.scalar();
          leafLogical[node] = leaf.type().id();
        }
      }
    }
    this.intervalSubtrees = new boolean[nodes];
    for (int node = nodes - 1; node >= 0; node--) {
      boolean interval = leafKeys[node] == KeyType.INTERVAL;
      for (int child : childNodes[node]) {
        interval |= intervalSubtrees[child];
      }
      intervalSubtrees[node] = interval;
    }
    this.left = new int[nodes][];
    this.right = new int[nodes][];
    this.counts = new int[nodes];
    this.segments = new int[nodes][];
    this.segmentEnds = new int[nodes][];
    this.tags = new int[nodes][];
    this.hashes = new long[nodes][];
    this.states = new int[nodes][];
    this.leftViews = new VectorView[nodes];
    this.rightViews = new VectorView[nodes];
    this.targets = new ValueVector[nodes];
    this.targetRows = new int[nodes];
    for (int node = 0; node < nodes; node++) {
      left[node] = new int[16];
      right[node] = new int[16];
      segments[node] = new int[17];
      segmentEnds[node] = new int[16];
      tags[node] = new int[16];
      hashes[node] = new long[16];
      states[node] = new int[16];
    }
  }

  /** Appends {@code layout}'s subtree in preorder; recursion over schema metadata only. */
  private static int flatten(
      VectorLayout layout,
      KeyShape shape,
      List<VectorLayout> layouts,
      List<KeyShape> shapes,
      List<int[]> children) {
    int node = layouts.size();
    layouts.add(layout);
    shapes.add(shape);
    children.add(null);
    int[] own = new int[layout.childCount()];
    for (int i = 0; i < own.length; i++) {
      KeyShape childShape = shape == null ? null : shape.children().get(i);
      own[i] = flatten(layout.child(i), childShape, layouts, shapes, children);
    }
    children.set(node, own);
    return node;
  }

  /** The nested layout these operations serve. */
  public VectorLayout layout() {
    return layout;
  }

  /**
   * A new, empty materialized store for {@code layout}: a parentless child-domain vector of {@code
   * initialRows} rows (zero allowed) whose independent child domains start at {@code
   * initialChildRows} rows, governed by {@code governor} and registered in {@code scope}. The
   * caller closes the store's leases; the scope releases its owners.
   */
  public static ValueVector newStore(
      VectorLayout layout,
      int initialRows,
      int initialChildRows,
      MemoryGovernor governor,
      MemoryScope scope) {
    return ValueVector.allocateChild(layout, initialRows, governor, scope, initialChildRows);
  }

  // ---------------------------------------------------------------------------------------------
  // Copies.

  /**
   * Appends the {@code count} rows {@code positions[from..from + count)} of {@code source} to rows
   * {@code [targetRow, targetRow + count)} of {@code target}, with every descendant. A store target
   * grows to fit and its row count becomes {@code targetRow + count}; a batch target must already
   * hold the rows, and its producer publishes the window. Rows are written in order, so {@code
   * targetRow} is the target's next unwritten row.
   *
   * @return the descendant bytes copied: validity, offsets, type IDs, and values
   * @throws IllegalArgumentException if the layouts differ or the rows do not fit a batch target
   */
  public long append(
      VectorView source, int[] positions, int from, int count, ValueVector target, int targetRow) {
    int[] root = ensure(left, 0, count);
    System.arraycopy(positions, from, root, 0, count);
    return appendExpanded(source, count, target, targetRow);
  }

  /** Appends source view rows {@code [from, from + count)}; see {@link #append}. */
  public long appendRange(
      VectorView source, int from, int count, ValueVector target, int targetRow) {
    int[] root = ensure(left, 0, count);
    for (int i = 0; i < count; i++) {
      root[i] = from + i;
    }
    return appendExpanded(source, count, target, targetRow);
  }

  /**
   * Gathers the store rows {@code rows[from..from + count)} into rows {@code [targetRow, targetRow
   * + count)} of {@code target}; see {@link #append}.
   */
  public long gather(
      ValueVector store, long[] rows, int from, int count, ValueVector target, int targetRow) {
    VectorView source = store.state() == null ? store.storeView() : store.view();
    int[] root = ensure(left, 0, count);
    for (int i = 0; i < count; i++) {
      long row = rows[from + i];
      if (row < 0 || row >= source.count()) {
        throw new IndexOutOfBoundsException(
            "store row " + row + " outside [0, " + source.count() + ")");
      }
      root[i] = (int) row;
    }
    return appendExpanded(source, count, target, targetRow);
  }

  /**
   * Appends the {@code count} element rows {@code positions[from..from + count)} of {@code
   * elements}, a view of this list layout's child, with every descendant to the end of {@code
   * list}'s child domain, growing it geometrically under the governor. {@code list} is a vector of
   * this {@code LIST} layout; its offsets and parent validity stay the caller's to write.
   *
   * @return the descendant bytes copied
   * @throws IllegalArgumentException if the layouts differ
   * @throws IllegalStateException if this layout is not a list
   */
  public long appendElements(
      VectorView elements, int[] positions, int from, int count, ValueVector list) {
    int child = elementNode(VectorLayout.Form.LIST, list);
    System.arraycopy(positions, from, ensure(left, child, count), 0, count);
    return appendExpandedElements(child, elements, count, list);
  }

  /** Appends the element rows {@code [from, from + count)}; see {@link #appendElements}. */
  public long appendElementRange(VectorView elements, int from, int count, ValueVector list) {
    int child = elementNode(VectorLayout.Form.LIST, list);
    int[] rows = ensure(left, child, count);
    for (int i = 0; i < count; i++) {
      rows[i] = from + i;
    }
    return appendExpandedElements(child, elements, count, list);
  }

  /**
   * Writes the element rows {@code [from, from + count)} of {@code elements}, with descendants, to
   * child rows {@code [childRow, childRow + count)} of {@code fixedList}, a vector of this {@code
   * FIXED_LIST} layout. The child rows are written in ascending order, so {@code childRow} is the
   * next unwritten slot.
   *
   * @return the descendant bytes copied
   * @throws IllegalArgumentException if the layouts differ or the slots exceed the child capacity
   * @throws IllegalStateException if this layout is not a fixed list
   */
  public long writeElementRange(
      VectorView elements, int from, int count, ValueVector fixedList, int childRow) {
    int child = elementNode(VectorLayout.Form.FIXED_LIST, fixedList);
    ValueVector slots = fixedList.child(0);
    if (count < 0 || childRow < 0 || (long) childRow + count > slots.capacity()) {
      throw new IllegalArgumentException(
          "fixed-list slots [" + childRow + ", +" + count + ") outside " + slots.capacity());
    }
    int[] rows = ensure(left, child, count);
    for (int i = 0; i < count; i++) {
      rows[i] = from + i;
    }
    leftViews[child] = elements;
    counts[child] = count;
    expandFrom(child);
    targets[child] = slots;
    targetRows[child] = childRow;
    long copied = 0;
    for (int node = child; node < nodes; node++) {
      copied += copyNode(node);
    }
    Arrays.fill(targets, null);
    Arrays.fill(leftViews, null);
    return copied;
  }

  /** Whether the admitted shape holds an {@code INTERVAL} leaf at any depth. */
  public boolean hasIntervalLeaf() {
    return intervalSubtrees[0];
  }

  /**
   * Rewrites every {@code INTERVAL} leaf slot below the store rows {@code [from, from + count)} in
   * its canonical spelling, for a grouping table right after it appended these rows: the store is
   * canonical and append-only, so those rows own their child ranges. A slot below a null parent is
   * rewritten too and stays unread.
   */
  public void canonicalizeIntervalLeaves(ValueVector store, int from, int count) {
    Arrays.fill(counts, 0);
    targets[0] = store;
    targetRows[0] = from;
    counts[0] = count;
    for (int node = 0; node < nodes; node++) {
      if (counts[node] > 0 && intervalSubtrees[node]) {
        canonicalizeIntervalNode(node);
      }
    }
    Arrays.fill(targets, null);
  }

  /** Canonicalizes a leaf node, or hands an inner node's rows to its children. */
  private void canonicalizeIntervalNode(int node) {
    ValueVector vector = targets[node];
    int row = targetRows[node];
    int n = counts[node];
    int[] own = childNodes[node];
    switch (forms[node]) {
      case FIXED_WIDTH -> canonicalizeIntervals(vector.dataSnapshot(), row, n);
      case STRUCT -> {
        for (int k = 0; k < own.length; k++) {
          targets[own[k]] = vector.child(k);
          targetRows[own[k]] = row;
          counts[own[k]] = n;
        }
      }
      case FIXED_LIST -> {
        int size = layouts[node].listSize();
        targets[own[0]] = vector.child(0);
        targetRows[own[0]] = Math.multiplyExact(row, size);
        counts[own[0]] = Math.multiplyExact(n, size);
      }
      case LIST -> {
        int start = vector.listOffset(row);
        targets[own[0]] = vector.child(0);
        targetRows[own[0]] = start;
        counts[own[0]] = vector.listOffset(row + n) - start;
      }
      case DENSE_UNION -> unionMemberRanges(node, vector, row, n);
      case BOOLEAN, UTF8, INTERNAL_ID, UNSUPPORTED ->
          throw new IllegalStateException("no interval leaf below " + forms[node]);
    }
  }

  private static void canonicalizeIntervals(MemorySegment values, int from, int count) {
    long end = (long) from + count;
    for (long row = from; row < end; row++) {
      long at = row << 4;
      long word0 = values.get(NativeLayouts.LE_LONG, at);
      long micros = values.get(NativeLayouts.LE_LONG, at + 8);
      values.set(NativeLayouts.LE_LONG, at, IntervalMath.canonicalWord0(word0, micros));
      values.set(NativeLayouts.LE_LONG, at + 8, IntervalMath.canonicalMicros(word0, micros));
    }
  }

  /** Each union member's slots used by rows {@code [row, row + n)}: its lowest to highest. */
  private void unionMemberRanges(int node, ValueVector union, int row, int n) {
    int[] own = childNodes[node];
    int[] lowest = ensure(left, node, own.length);
    int[] highest = ensure(right, node, own.length);
    Arrays.fill(lowest, 0, own.length, Integer.MAX_VALUE);
    Arrays.fill(highest, 0, own.length, -1);
    MemorySegment typeIds = union.dataSnapshot();
    MemorySegment offsets = union.offsetData();
    long end = (long) row + n;
    for (long r = row; r < end; r++) {
      int member = typeIds.get(ValueLayout.JAVA_BYTE, r);
      int offset = offsets.get(NativeLayouts.LE_INT, r << 2);
      lowest[member] = Math.min(lowest[member], offset);
      highest[member] = Math.max(highest[member], offset);
    }
    for (int k = 0; k < own.length; k++) {
      targets[own[k]] = union.child(k);
      targetRows[own[k]] = highest[k] < 0 ? 0 : lowest[k];
      counts[own[k]] = highest[k] < 0 ? 0 : highest[k] - lowest[k] + 1;
    }
  }

  /** The preorder schema node of child {@code child} of schema node {@code node}; 0 is the root. */
  public int childNode(int node, int child) {
    return childNodes[node][child];
  }

  /**
   * Writes the rows {@code [from, from + count)} of {@code source}, a view of the shape of child
   * {@code child} of the {@code STRUCT} or {@code DENSE_UNION} schema node {@code node}, with every
   * descendant, to rows {@code [targetRow, targetRow + count)} of {@code target}, that child's
   * vector: a struct field from a separate source, such as a packed argument or a map's key list,
   * or a union member. The caller has given {@code target} room for the rows and writes the
   * parent's own validity, offsets, and type IDs.
   *
   * @return the descendant bytes copied
   * @throws IllegalArgumentException if the layouts differ or the rows do not fit {@code target}
   * @throws IllegalStateException if {@code node} is not a struct or dense union
   */
  public long writeChildRange(
      int node,
      int child,
      VectorView source,
      int from,
      int count,
      ValueVector target,
      int targetRow) {
    if (forms[node] != VectorLayout.Form.STRUCT && forms[node] != VectorLayout.Form.DENSE_UNION) {
      throw new IllegalStateException("child copy under " + layouts[node]);
    }
    int first = childNodes[node][child];
    if (!source.layout().sameShape(layouts[first]) || !target.layout().equals(layouts[first])) {
      throw new IllegalArgumentException(
          "child copy of "
              + source.layout()
              + " into "
              + target.layout()
              + " for "
              + layouts[first]);
    }
    if (count < 0 || targetRow < 0 || (long) targetRow + count > target.capacity()) {
      throw new IllegalArgumentException(
          "child rows [" + targetRow + ", +" + count + ") outside " + target.capacity());
    }
    int end = subtreeEnds[first];
    int[] rows = ensure(left, first, count);
    for (int i = 0; i < count; i++) {
      rows[i] = from + i;
    }
    leftViews[first] = source;
    counts[first] = count;
    expandRange(first, end);
    targets[first] = target;
    targetRows[first] = targetRow;
    long copied = 0;
    for (int at = first; at < end; at++) {
      copied += copyNode(at);
    }
    Arrays.fill(targets, null);
    Arrays.fill(leftViews, null);
    return copied;
  }

  /** The element node of this {@code form} layout after checking {@code target}'s layout. */
  private int elementNode(VectorLayout.Form form, ValueVector target) {
    if (layout.form() != form) {
      throw new IllegalStateException(form + " element copy over " + layout);
    }
    if (!hasLayout(target.layout())) {
      throw new IllegalArgumentException("element copy of " + layout + " into " + target);
    }
    return childNodes[0][0];
  }

  private long appendExpandedElements(int child, VectorView elements, int count, ValueVector list) {
    if (count < 0) {
      throw new IllegalArgumentException("negative element copy: " + count);
    }
    leftViews[child] = elements;
    counts[child] = count;
    expandFrom(child);
    ValueVector values = list.child(0);
    int start = values.count();
    int end = Math.addExact(start, count);
    list.ensureChildCapacity(0, end);
    values.setBaseAndCount(0, end);
    targets[child] = values;
    targetRows[child] = start;
    long copied = 0;
    for (int node = child; node < nodes; node++) {
      copied += copyNode(node);
    }
    Arrays.fill(targets, null);
    Arrays.fill(leftViews, null);
    return copied;
  }

  /**
   * Writes {@code count} placeholder rows at {@code [targetRow, targetRow + count)} of {@code
   * target}, a batch vector, in the same row order as the copies: null where a node is nullable,
   * otherwise an empty list, empty string, or member-zero union row, and aligned struct-field and
   * fixed-list slots. Placeholders fill window rows no selection reaches, so offsets stay monotonic
   * and every child range valid; they copy no value bytes.
   *
   * @throws IllegalArgumentException if the layout differs or the rows do not fit the target
   */
  public void appendPlaceholders(ValueVector target, int targetRow, int count) {
    if (!hasLayout(target.layout())) {
      throw new IllegalArgumentException("nested placeholders of " + layout + " in " + target);
    }
    if (count < 0
        || targetRow < 0
        || target.base() != 0
        || (long) targetRow + count > target.capacity()) {
      throw new IllegalArgumentException(
          "nested placeholder rows [" + targetRow + ", +" + count + ") outside " + target);
    }
    if (count == 0) {
      return;
    }
    targets[0] = target;
    targetRows[0] = targetRow;
    counts[0] = count;
    for (int node = 0; node < nodes; node++) {
      ValueVector out = targets[node];
      int row = targetRows[node];
      int n = counts[node];
      int[] own = childNodes[node];
      if (n == 0) {
        for (int child : own) {
          counts[child] = 0;
        }
        continue;
      }
      if (layouts[node].nullable() && forms[node] != VectorLayout.Form.DENSE_UNION) {
        Validity.fillRange(out.validityForCopy(), row, (long) row + n, false);
        out.declareMayHaveNulls();
      }
      switch (forms[node]) {
        case BOOLEAN, FIXED_WIDTH, INTERNAL_ID -> {}
        case UTF8 -> {
          long cursor = out.reserveUtf8(row, 0);
          MemorySegment ends = out.offsetData();
          for (int i = 0; i < n; i++) {
            ends.set(NativeLayouts.LE_INT, ((long) row + i + 1) << 2, (int) cursor);
          }
          out.commitUtf8(row, n);
        }
        case STRUCT -> {
          for (int k = 0; k < own.length; k++) {
            targets[own[k]] = out.child(k);
            targetRows[own[k]] = row;
            counts[own[k]] = n;
          }
        }
        case FIXED_LIST -> {
          int size = layouts[node].listSize();
          targets[own[0]] = out.child(0);
          targetRows[own[0]] = Math.multiplyExact(row, size);
          counts[own[0]] = Math.multiplyExact(n, size);
        }
        case LIST -> {
          int start = out.child(0).count();
          MemorySegment offsets = out.offsetData();
          for (int i = 0; i <= n; i++) {
            offsets.set(NativeLayouts.LE_INT, ((long) row + i) << 2, start);
          }
          counts[own[0]] = 0;
        }
        case DENSE_UNION -> {
          ValueVector first = out.child(0);
          int start = first.count();
          out.ensureChildCapacity(0, Math.addExact(start, n));
          first.setBaseAndCount(0, start + n);
          targets[own[0]] = first;
          targetRows[own[0]] = start;
          counts[own[0]] = n;
          for (int k = 1; k < own.length; k++) {
            counts[own[k]] = 0;
          }
          for (int i = 0; i < n; i++) {
            out.setNullUnionRow(row + i, start + i);
          }
        }
        case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
      }
    }
    Arrays.fill(targets, null);
  }

  private long appendExpanded(VectorView source, int count, ValueVector target, int targetRow) {
    if (!hasLayout(source.layout()) || !hasLayout(target.layout())) {
      throw new IllegalArgumentException(
          "nested copy of " + source.layout() + " into " + target.layout() + " for " + layout);
    }
    if (count < 0 || targetRow < 0) {
      throw new IllegalArgumentException("negative nested copy: " + count + " at " + targetRow);
    }
    int end = Math.toIntExact((long) targetRow + count);
    if (target.base() != 0) {
      throw new IllegalArgumentException("a nested copy target starts at base zero");
    }
    boolean store = target.state() == null;
    if (store) {
      target.ensureDomainCapacity(end);
    } else if (end > target.capacity()) {
      throw new IllegalArgumentException(
          "nested copy rows [" + targetRow + ", " + end + ") exceed capacity " + target.capacity());
    }
    expandOne(source, count);
    long copied = 0;
    targets[0] = target;
    targetRows[0] = targetRow;
    for (int node = 0; node < nodes; node++) {
      copied += copyNode(node);
    }
    if (store) {
      target.setBaseAndCount(0, Math.max(end, target.count()));
    }
    Arrays.fill(targets, null);
    Arrays.fill(leftViews, null);
    return copied;
  }

  /** Copies one node's expanded rows and prepares its children's targets. */
  private long copyNode(int node) {
    ValueVector target = targets[node];
    int row = targetRows[node];
    int n = counts[node];
    VectorView source = leftViews[node];
    int[] positions = left[node];
    long copied = 0;
    // Targets start at base zero, so their segments are written at absolute buffer rows; no view
    // object is created per copy.
    if (n > 0 && layouts[node].nullable()) {
      MemorySegment validity = target.validityForCopy();
      if (!source.mayHaveNulls()) {
        Validity.fillRange(validity, row, (long) row + n, true);
      } else {
        boolean wroteNull = false;
        for (int i = 0; i < n; i++) {
          if (source.isValid(positions[i])) {
            Validity.setValid(validity, (long) row + i);
          } else {
            Validity.setNull(validity, (long) row + i);
            wroteNull = true;
          }
        }
        if (wroteNull) {
          target.declareMayHaveNulls();
        }
      }
      copied += (n + 7L) >>> 3;
    }
    int[] own = childNodes[node];
    switch (forms[node]) {
      case FIXED_WIDTH -> {
        FixedWidthValues.append(leafForms[node], source, positions, n, target.dataSnapshot(), row);
        copied += (long) layouts[node].byteWidth() * n;
      }
      case BOOLEAN -> {
        MemorySegment values = target.dataSnapshot();
        Validity.fillRange(values, row, (long) row + n, false);
        BooleanValues.append(true, source, positions, n, values, row);
        copied += (n + 7L) >>> 3;
      }
      case INTERNAL_ID -> {
        InternalIdValues.append(
            source, positions, n, target.tableIdData(), target.idOffsetData(), row);
        copied += 16L * n;
      }
      case UTF8 -> copied += Utf8Values.appendToVector(source, positions, n, target, row);
      case STRUCT -> {
        for (int k = 0; k < own.length; k++) {
          targets[own[k]] = target.child(k);
          targetRows[own[k]] = row;
        }
      }
      case FIXED_LIST -> {
        targets[own[0]] = target.child(0);
        targetRows[own[0]] = row * layouts[node].listSize();
      }
      case LIST -> {
        int child = own[0];
        ValueVector elements = target.child(0);
        int start = elements.count();
        int added = counts[child];
        target.ensureChildCapacity(0, Math.addExact(start, added));
        elements.setBaseAndCount(0, start + added);
        targets[child] = elements;
        targetRows[child] = start;
        int[] segment = segments[node];
        MemorySegment offsets = target.offsetData();
        offsets.set(NativeLayouts.LE_INT, (long) row << 2, start + segment[0]);
        for (int i = 0; i < n; i++) {
          offsets.set(NativeLayouts.LE_INT, ((long) row + i + 1) << 2, start + segment[i + 1]);
        }
        copied += 4L * n;
      }
      case DENSE_UNION -> {
        for (int k = 0; k < own.length; k++) {
          int member = own[k];
          ValueVector values = target.child(k);
          int start = values.count();
          target.ensureChildCapacity(k, Math.addExact(start, counts[member]));
          values.setBaseAndCount(0, start + counts[member]);
          targets[member] = values;
          targetRows[member] = start;
        }
        int[] segment = segments[node];
        int[] tag = tags[node];
        MemorySegment typeIds = target.dataSnapshot();
        MemorySegment offsets = target.offsetData();
        for (int i = 0; i < n; i++) {
          long at = (long) row + i;
          typeIds.set(ValueLayout.JAVA_BYTE, at, (byte) tag[i]);
          offsets.set(NativeLayouts.LE_INT, at << 2, targetRows[own[tag[i]]] + segment[i]);
        }
        copied += 5L * n;
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
    return copied;
  }

  /**
   * The top-down expansion of the {@code count} root rows in {@code left[0]} of {@code root}: per
   * node, the child-view rows its selected rows reference. A null list contributes no elements;
   * struct fields and fixed-list slots stay aligned with their parent rows.
   */
  private void expandOne(VectorView root, int count) {
    leftViews[0] = root;
    counts[0] = count;
    expandFrom(0);
  }

  /**
   * The top-down expansion from node {@code from}, whose rows, view, and count are set; every later
   * preorder node belongs to its subtree when {@code from} is the root's only child.
   */
  private void expandFrom(int from) {
    expandRange(from, nodes);
  }

  /** The top-down expansion of nodes {@code [from, end)}, one subtree in preorder. */
  private void expandRange(int from, int end) {
    for (int node = from; node < end; node++) {
      VectorView view = leftViews[node];
      int n = counts[node];
      int[] positions = left[node];
      int[] own = childNodes[node];
      switch (forms[node]) {
        case STRUCT -> {
          for (int k = 0; k < own.length; k++) {
            int child = own[k];
            leftViews[child] = view.child(k);
            System.arraycopy(positions, 0, ensure(left, child, n), 0, n);
            counts[child] = n;
          }
        }
        case FIXED_LIST -> {
          int child = own[0];
          int size = layouts[node].listSize();
          int rows = Math.multiplyExact(n, size);
          int[] childRows = ensure(left, child, rows);
          for (int i = 0, at = 0; i < n; i++) {
            int first = positions[i] * size;
            for (int k = 0; k < size; k++) {
              childRows[at++] = first + k;
            }
          }
          leftViews[child] = view.child(0);
          counts[child] = rows;
        }
        case LIST -> {
          int child = own[0];
          boolean nulls = view.mayHaveNulls();
          long total = 0;
          for (int i = 0; i < n; i++) {
            int p = positions[i];
            if (!nulls || view.isValid(p)) {
              total += view.listEnd(p) - view.listStart(p);
            }
          }
          int[] childRows = ensure(left, child, Math.toIntExact(total));
          int[] segment = ensureSegments(node, n);
          int at = 0;
          for (int i = 0; i < n; i++) {
            segment[i] = at;
            int p = positions[i];
            if (!nulls || view.isValid(p)) {
              for (int e = view.listStart(p), stop = view.listEnd(p); e < stop; e++) {
                childRows[at++] = e;
              }
            }
          }
          segment[n] = at;
          leftViews[child] = view.child(0);
          counts[child] = at;
        }
        case DENSE_UNION -> {
          for (int k = 0; k < own.length; k++) {
            ensure(left, own[k], n);
            counts[own[k]] = 0;
            leftViews[own[k]] = view.child(k);
          }
          int[] segment = ensureSegments(node, n);
          int[] tag = ensure(tags, node, n);
          for (int i = 0; i < n; i++) {
            int p = positions[i];
            int t = view.typeId(p);
            int member = own[t];
            tag[i] = t;
            segment[i] = counts[member];
            left[member][counts[member]++] = view.unionOffset(p);
          }
        }
        case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID -> {}
        case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Hash.

  /**
   * The native hashes of the nested values at {@code positions[from..from + count)} of {@code view}
   * into {@code out[outFrom..outFrom + count)}.
   *
   * @throws IllegalStateException if these operations were built without a key shape
   */
  public void hash(
      KeyShape operand,
      VectorView view,
      int[] positions,
      int from,
      int count,
      long[] out,
      int outFrom) {
    requireOperand(operand);
    requireLayout(view);
    System.arraycopy(positions, from, ensure(left, 0, count), 0, count);
    expandOne(view, count);
    for (int node = nodes - 1; node >= 0; node--) {
      hashNode(node);
    }
    System.arraycopy(hashes[0], 0, out, outFrom, count);
    Arrays.fill(leftViews, null);
  }

  /**
   * Writes the native hash of every selected nested value of {@code view} at its position of {@code
   * hashOut}, a non-nullable {@code int64} view of the same row domain, or, with {@code combine},
   * replaces the stored hash with {@code combine(previous, hash)}: the batch entry point of a
   * hash-table key column. One traversal per batch over the selected rows, whatever the selection
   * form; unselected rows are neither read nor written.
   *
   * @throws IllegalStateException if these operations were built without a key shape
   */
  public void hash(
      KeyShape operand,
      VectorView view,
      SelectionVector selection,
      VectorView hashOut,
      boolean combine) {
    requireOperand(operand);
    requireLayout(view);
    int count = Math.toIntExact(selection.selectedCount());
    int[] root = ensure(left, 0, count);
    switch (selection.form()) {
      case ALL -> {
        int start = selection.start();
        for (int i = 0; i < count; i++) {
          root[i] = start + i;
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        for (int i = 0; i < count; i++) {
          root[i] = positions.get(NativeLayouts.LE_INT, (long) i << 2);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        int at = 0;
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            root[at++] = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
          }
        }
      }
    }
    expandOne(view, count);
    for (int node = nodes - 1; node >= 0; node--) {
      hashNode(node);
    }
    long[] out = hashes[0];
    for (int i = 0; i < count; i++) {
      int row = root[i];
      hashOut.setLong(
          row, combine ? HashDefinitions.combine(hashOut.getLong(row), out[i]) : out[i]);
    }
    Arrays.fill(leftViews, null);
  }

  /** The native hash of the nested value at {@code position} of {@code view}. */
  public long hashAt(KeyShape operand, VectorView view, int position) {
    requireOperand(operand);
    requireLayout(view);
    ensure(left, 0, 1)[0] = position;
    expandOne(view, 1);
    for (int node = nodes - 1; node >= 0; node--) {
      hashNode(node);
    }
    Arrays.fill(leftViews, null);
    return hashes[0][0];
  }

  private void hashNode(int node) {
    int n = counts[node];
    long[] out = ensureHashes(node, n);
    VectorView view = leftViews[node];
    int[] positions = left[node];
    int[] own = childNodes[node];
    boolean nulls = view.mayHaveNulls();
    switch (forms[node]) {
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID ->
          KeyHashing.hashInto(leafKeys[node], view, positions, n, out);
      case STRUCT -> {
        for (int i = 0; i < n; i++) {
          if (nulls && !view.isValid(positions[i])) {
            out[i] = NativeFormat.HASH_NULL;
            continue;
          }
          long hash = hashes[own[0]][i];
          for (int k = 1; k < own.length; k++) {
            hash = HashDefinitions.combine(hashes[own[k]][i], hash);
          }
          out[i] = hash;
        }
      }
      case FIXED_LIST -> {
        long[] elements = hashes[own[0]];
        int size = layouts[node].listSize();
        for (int i = 0; i < n; i++) {
          if (nulls && !view.isValid(positions[i])) {
            out[i] = NativeFormat.HASH_NULL;
            continue;
          }
          long hash = NativeFormat.HASH_NULL;
          for (int e = i * size, stop = e + size; e < stop; e++) {
            hash = HashDefinitions.combine(hash, elements[e]);
          }
          out[i] = hash;
        }
      }
      case LIST -> {
        long[] elements = hashes[own[0]];
        int[] segment = segments[node];
        for (int i = 0; i < n; i++) {
          if (nulls && !view.isValid(positions[i])) {
            out[i] = NativeFormat.HASH_NULL;
            continue;
          }
          long hash = NativeFormat.HASH_NULL;
          for (int e = segment[i]; e < segment[i + 1]; e++) {
            hash = HashDefinitions.combine(hash, elements[e]);
          }
          out[i] = hash;
        }
      }
      case DENSE_UNION -> {
        int[] segment = segments[node];
        int[] tag = tags[node];
        boolean unionNulls = view.mayHaveNulls();
        for (int i = 0; i < n; i++) {
          if (unionNulls && !view.isValid(positions[i])) {
            out[i] = NativeFormat.HASH_NULL;
            continue;
          }
          int t = tag[i];
          int member = own[t];
          long hash = HashDefinitions.hashInteger(t);
          for (int k = 0; k < own.length; k++) {
            long memberHash = k == t ? hashes[member][segment[i]] : NativeFormat.HASH_NULL;
            hash = HashDefinitions.combine(memberHash, hash);
          }
          out[i] = hash;
        }
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Elements of a list shape.

  /**
   * The native hashes of the element rows {@code rows[0..count)} of {@code elements}, a view of
   * this {@code LIST} shape's element, into {@code out[0..count)}: the element subtree's hash pass,
   * started at the element node.
   *
   * @throws IllegalStateException if these operations were built without a key shape or over
   *     another form than a list
   */
  public void hashElements(VectorView elements, int[] rows, int count, long[] out) {
    requireShape();
    int child = listElementNode();
    requireElementLayout(child, elements);
    System.arraycopy(rows, 0, ensure(left, child, count), 0, count);
    leftViews[child] = elements;
    counts[child] = count;
    expandFrom(child);
    for (int node = nodes - 1; node >= child; node--) {
      hashNode(node);
    }
    System.arraycopy(hashes[child], 0, out, 0, count);
    Arrays.fill(leftViews, null);
  }

  /**
   * Native equality of element row {@code leftRow} of {@code leftElements} and element row {@code
   * rightRow} of {@code rightElements}, both views of this {@code LIST} shape's element; see {@link
   * #equal} for the rules.
   */
  public boolean equalElementsAt(
      VectorView leftElements, int leftRow, VectorView rightElements, int rightRow) {
    requireShape();
    return elementPair(leftElements, leftRow, rightElements, rightRow, false) == 0;
  }

  /**
   * Native lexicographic comparison of two element rows of views of this {@code LIST} shape's
   * element; negative, zero, or positive. A null element orders after every value.
   *
   * @throws IllegalStateException if the element has a leaf without native ordered comparison
   */
  public int compareElementsAt(
      VectorView leftElements, int leftRow, VectorView rightElements, int rightRow) {
    requireOrderable();
    return elementPair(leftElements, leftRow, rightElements, rightRow, true);
  }

  /** The pair passes of {@link #pairsExpanded}, started at the element node of a list shape. */
  private int elementPair(
      VectorView leftElements,
      int leftRow,
      VectorView rightElements,
      int rightRow,
      boolean compare) {
    int child = listElementNode();
    requireElementLayout(child, leftElements);
    requireElementLayout(child, rightElements);
    ensure(left, child, 1)[0] = leftRow;
    ensure(right, child, 1)[0] = rightRow;
    leftViews[child] = leftElements;
    rightViews[child] = rightElements;
    counts[child] = 1;
    for (int node = child + 1; node < nodes; node++) {
      counts[node] = 0;
    }
    for (int node = child; node < nodes; node++) {
      expandPairs(node, compare);
    }
    for (int node = nodes - 1; node >= child; node--) {
      foldPairs(node, compare);
    }
    Arrays.fill(leftViews, null);
    Arrays.fill(rightViews, null);
    return states[child][0];
  }

  /** The element node of this {@code LIST} layout, whose subtree is every later node. */
  private int listElementNode() {
    if (forms[0] != VectorLayout.Form.LIST) {
      throw new IllegalStateException("element operations over " + layout);
    }
    return childNodes[0][0];
  }

  /**
   * Checks that {@code elements} has the element node's layout; a structurally equal layout seen
   * once is accepted by identity afterwards, as {@link #hasLayout} does for the root.
   */
  private void requireElementLayout(int child, VectorView elements) {
    VectorLayout other = elements.layout();
    if (other == layouts[child] || other == acceptedElementLayout) {
      return;
    }
    if (!layouts[child].equals(other)) {
      throw new IllegalArgumentException(
          "elements of " + other + " do not have the element shape of " + layout);
    }
    acceptedElementLayout = other;
  }

  // ---------------------------------------------------------------------------------------------
  // Equality and comparison.

  /**
   * Native nested equality of the pairs {@code (leftPositions[i], rightPositions[i])}, {@code 0 <=
   * i < count}, of two views of this shape into {@code out[0..count)}. The views may be a probe
   * batch, a stored batch, or the same view.
   */
  public void equal(
      KeyShape leftShape,
      VectorView leftView,
      int[] leftPositions,
      KeyShape rightShape,
      VectorView rightView,
      int[] rightPositions,
      int count,
      boolean[] out) {
    requireOperand(leftShape);
    requireOperand(rightShape);
    pairs(leftView, leftPositions, rightView, rightPositions, count, false);
    int[] state = states[0];
    for (int i = 0; i < count; i++) {
      out[i] = state[i] == 0;
    }
  }

  /**
   * {@link #equal(VectorView, int[], VectorView, int[], int, boolean[])} over little-endian int32
   * position segments, writing pair {@code i}'s outcome to row {@code i} of {@code boolOut}: the
   * batch entry point of the vector key-equality path. The caller has bounds-checked the positions.
   */
  public void equal(
      KeyShape leftShape,
      VectorView leftView,
      MemorySegment leftPositions,
      KeyShape rightShape,
      VectorView rightView,
      MemorySegment rightPositions,
      int count,
      VectorView boolOut) {
    requireOperand(leftShape);
    requireOperand(rightShape);
    int[] lp = ensure(left, 0, count);
    int[] rp = ensure(right, 0, count);
    for (int i = 0; i < count; i++) {
      lp[i] = leftPositions.get(NativeLayouts.LE_INT, (long) i << 2);
      rp[i] = rightPositions.get(NativeLayouts.LE_INT, (long) i << 2);
    }
    pairsExpanded(leftView, rightView, count, false);
    int[] state = states[0];
    for (int i = 0; i < count; i++) {
      boolOut.setBoolean(i, state[i] == 0);
    }
  }

  /** Native nested equality of one pair; see {@link #equal}. */
  public boolean equalAt(
      KeyShape leftShape,
      VectorView leftView,
      int leftRow,
      KeyShape rightShape,
      VectorView rightView,
      int rightRow) {
    requireOperand(leftShape);
    requireOperand(rightShape);
    ensure(left, 0, 1)[0] = leftRow;
    ensure(right, 0, 1)[0] = rightRow;
    pairsExpanded(leftView, rightView, 1, false);
    return states[0][0] == 0;
  }

  /**
   * Native lexicographic comparison of the pairs into {@code out[0..count)}: negative, zero, or
   * positive as the left value orders before, equal to, or after the right one.
   *
   * @throws IllegalStateException if the shape has a leaf without native ordered comparison
   */
  public void compare(
      KeyShape leftShape,
      VectorView leftView,
      int[] leftPositions,
      KeyShape rightShape,
      VectorView rightView,
      int[] rightPositions,
      int count,
      int[] out) {
    requireOrderable();
    requireOperand(leftShape);
    requireOperand(rightShape);
    pairs(leftView, leftPositions, rightView, rightPositions, count, true);
    System.arraycopy(states[0], 0, out, 0, count);
  }

  /** Native lexicographic comparison of one pair; see {@link #compare}. */
  public int compareAt(
      KeyShape leftShape,
      VectorView leftView,
      int leftRow,
      KeyShape rightShape,
      VectorView rightView,
      int rightRow) {
    requireOrderable();
    requireOperand(leftShape);
    requireOperand(rightShape);
    ensure(left, 0, 1)[0] = leftRow;
    ensure(right, 0, 1)[0] = rightRow;
    pairsExpanded(leftView, rightView, 1, true);
    return states[0][0];
  }

  private void pairs(
      VectorView leftView,
      int[] leftPositions,
      VectorView rightView,
      int[] rightPositions,
      int count,
      boolean compare) {
    System.arraycopy(leftPositions, 0, ensure(left, 0, count), 0, count);
    System.arraycopy(rightPositions, 0, ensure(right, 0, count), 0, count);
    pairsExpanded(leftView, rightView, count, compare);
  }

  /**
   * Resolves every root pair: a top-down pass resolves null pairs, length or tag differences, and
   * leaves, and appends the child pairs of unresolved nested pairs; a bottom-up pass folds each
   * unresolved pair from its children's first difference.
   */
  private void pairsExpanded(
      VectorView leftRoot, VectorView rightRoot, int count, boolean compare) {
    requireLayout(leftRoot);
    requireLayout(rightRoot);
    leftViews[0] = leftRoot;
    rightViews[0] = rightRoot;
    counts[0] = count;
    for (int node = 1; node < nodes; node++) {
      counts[node] = 0;
    }
    for (int node = 0; node < nodes; node++) {
      expandPairs(node, compare);
    }
    for (int node = nodes - 1; node >= 0; node--) {
      foldPairs(node, compare);
    }
    Arrays.fill(leftViews, null);
    Arrays.fill(rightViews, null);
  }

  private void expandPairs(int node, boolean compare) {
    int n = counts[node];
    VectorView lv = leftViews[node];
    VectorView rv = rightViews[node];
    int[] lp = left[node];
    int[] rp = right[node];
    int[] state = ensureStates(node, n);
    int[] own = childNodes[node];
    if (!layouts[node].isNested()) {
      leafPairs(node, lv, lp, rv, rp, n, state, compare);
      return;
    }
    for (int k = 0; k < own.length; k++) {
      int child = own[k];
      leftViews[child] = lv.child(k);
      rightViews[child] = rv.child(k);
    }
    // Pair i's child pairs are [segment[i], segmentEnd[i]) of its child lists (for a union, of
    // the active member's list); its tag slot keeps a list's length order or a union's tag.
    int[] segment = ensureSegments(node, n);
    int[] segmentEnd = ensure(segmentEnds, node, n);
    int[] tag = ensure(tags, node, n);
    // Nulls resolve first; one form dispatch per node and batch then expands the rest.
    for (int i = 0; i < n; i++) {
      boolean leftValid = lv.isValid(lp[i]);
      boolean rightValid = rv.isValid(rp[i]);
      segment[i] = 0;
      segmentEnd[i] = 0;
      state[i] =
          leftValid && rightValid ? UNRESOLVED : leftValid == rightValid ? 0 : (leftValid ? -1 : 1);
    }
    switch (forms[node]) {
      case STRUCT -> {
        for (int i = 0; i < n; i++) {
          if (state[i] != UNRESOLVED) {
            continue;
          }
          if (own.length == 0) {
            state[i] = 0;
            continue;
          }
          segment[i] = counts[own[0]];
          segmentEnd[i] = segment[i] + 1;
          for (int child : own) {
            appendPair(child, lp[i], rp[i]);
          }
        }
      }
      case FIXED_LIST -> {
        int child = own[0];
        int size = layouts[node].listSize();
        for (int i = 0; i < n; i++) {
          if (state[i] != UNRESOLVED) {
            continue;
          }
          segment[i] = counts[child];
          segmentEnd[i] = segment[i] + size;
          int l = lp[i] * size;
          int r = rp[i] * size;
          for (int k = 0; k < size; k++) {
            appendPair(child, l + k, r + k);
          }
        }
      }
      case LIST -> {
        int child = own[0];
        for (int i = 0; i < n; i++) {
          if (state[i] != UNRESOLVED) {
            continue;
          }
          int leftStart = lv.listStart(lp[i]);
          int rightStart = rv.listStart(rp[i]);
          int leftLength = lv.listEnd(lp[i]) - leftStart;
          int rightLength = rv.listEnd(rp[i]) - rightStart;
          tag[i] = Integer.compare(leftLength, rightLength);
          segment[i] = counts[child];
          if (!compare && leftLength != rightLength) {
            state[i] = 1;
            segmentEnd[i] = segment[i];
            continue;
          }
          int common = Math.min(leftLength, rightLength);
          segmentEnd[i] = segment[i] + common;
          for (int k = 0; k < common; k++) {
            appendPair(child, leftStart + k, rightStart + k);
          }
        }
      }
      case DENSE_UNION -> {
        for (int i = 0; i < n; i++) {
          if (state[i] != UNRESOLVED) {
            continue;
          }
          int leftTag = lv.typeId(lp[i]);
          int rightTag = rv.typeId(rp[i]);
          if (leftTag != rightTag) {
            state[i] = compare ? Integer.compare(leftTag, rightTag) : 1;
            continue;
          }
          int member = own[leftTag];
          tag[i] = leftTag;
          segment[i] = counts[member];
          segmentEnd[i] = segment[i] + 1;
          appendPair(member, lv.unionOffset(lp[i]), rv.unionOffset(rp[i]));
        }
      }
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED ->
          throw new AssertionError("leaves are resolved above");
    }
  }

  private void appendPair(int node, int leftRow, int rightRow) {
    int at = counts[node];
    ensureKeep(left, node, at + 1)[at] = leftRow;
    ensureKeep(right, node, at + 1)[at] = rightRow;
    counts[node] = at + 1;
  }

  private void foldPairs(int node, boolean compare) {
    if (!layouts[node].isNested()) {
      return;
    }
    int n = counts[node];
    int[] state = states[node];
    int[] segment = segments[node];
    int[] segmentEnd = segmentEnds[node];
    int[] tag = tags[node];
    int[] own = childNodes[node];
    // One form dispatch per node and batch; each pair folds its children's first difference.
    switch (forms[node]) {
      case STRUCT -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            int result = 0;
            for (int k = 0; k < own.length && result == 0; k++) {
              result = states[own[k]][segment[i]];
            }
            state[i] = resolved(result, compare);
          }
        }
      }
      case FIXED_LIST, LIST -> {
        int[] elements = states[own[0]];
        boolean list = forms[node] == VectorLayout.Form.LIST;
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            int result = 0;
            for (int e = segment[i]; e < segmentEnd[i] && result == 0; e++) {
              result = elements[e];
            }
            // On an equal common prefix the shorter list orders first.
            if (result == 0 && list) {
              result = tag[i];
            }
            state[i] = resolved(result, compare);
          }
        }
      }
      case DENSE_UNION -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] = resolved(states[own[tag[i]]][segment[i]], compare);
          }
        }
      }
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED ->
          throw new AssertionError("leaves are resolved in the top-down pass");
    }
  }

  private static int resolved(int result, boolean compare) {
    return compare ? Integer.signum(result) : (result == 0 ? 0 : 1);
  }

  /**
   * Resolves leaf pairs with the existing comparison definitions; one switch per node and batch.
   */
  private void leafPairs(
      int node,
      VectorView lv,
      int[] lp,
      VectorView rv,
      int[] rp,
      int n,
      int[] state,
      boolean compare) {
    for (int i = 0; i < n; i++) {
      boolean leftValid = lv.isValid(lp[i]);
      boolean rightValid = rv.isValid(rp[i]);
      state[i] =
          leftValid && rightValid ? UNRESOLVED : leftValid == rightValid ? 0 : (leftValid ? -1 : 1);
    }
    if (compare) {
      compareLeaves(node, lv, lp, rv, rp, n, state);
    } else {
      equalLeaves(node, lv, lp, rv, rp, n, state);
    }
  }

  private void equalLeaves(
      int node, VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    switch (leafKeys[node]) {
      case BOOL -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                ComparisonDefinitions.equalsBool(lv.getBoolean(lp[i]), rv.getBoolean(rp[i]))
                    ? 0
                    : 1;
          }
        }
      }
      case INT8, UINT8 -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                ComparisonDefinitions.equalsInt64(lv.getByte(lp[i]), rv.getByte(rp[i])) ? 0 : 1;
          }
        }
      }
      case INT16, UINT16 -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                ComparisonDefinitions.equalsInt64(lv.getShort(lp[i]), rv.getShort(rp[i])) ? 0 : 1;
          }
        }
      }
      case INT32, UINT32 -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                ComparisonDefinitions.equalsInt32(lv.getInt(lp[i]), rv.getInt(rp[i])) ? 0 : 1;
          }
        }
      }
      case INT64, UINT64 -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                ComparisonDefinitions.equalsInt64(lv.getLong(lp[i]), rv.getLong(rp[i])) ? 0 : 1;
          }
        }
      }
      case INT128, UINT128 -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                Int128Definitions.equalsInt128(
                        lv.int128Low(lp[i]),
                        lv.int128High(lp[i]),
                        rv.int128Low(rp[i]),
                        rv.int128High(rp[i]))
                    ? 0
                    : 1;
          }
        }
      }
      case INTERVAL -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                IntervalDefinitions.equalsInterval(
                        lv.int128Low(lp[i]),
                        lv.int128High(lp[i]),
                        rv.int128Low(rp[i]),
                        rv.int128High(rp[i]))
                    ? 0
                    : 1;
          }
        }
      }
      case FLOAT -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                ComparisonDefinitions.equalsFloat(lv.getFloat(lp[i]), rv.getFloat(rp[i])) ? 0 : 1;
          }
        }
      }
      case DOUBLE -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                ComparisonDefinitions.equalsDouble(lv.getDouble(lp[i]), rv.getDouble(rp[i]))
                    ? 0
                    : 1;
          }
        }
      }
      case STRING -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            long ls = lv.utf8Start(lp[i]);
            long rs = rv.utf8Start(rp[i]);
            state[i] =
                ComparisonDefinitions.equalsString(
                        lv.data(),
                        ls,
                        (int) (lv.utf8End(lp[i]) - ls),
                        rv.data(),
                        rs,
                        (int) (rv.utf8End(rp[i]) - rs))
                    ? 0
                    : 1;
          }
        }
      }
      case INTERNAL_ID -> {
        for (int i = 0; i < n; i++) {
          if (state[i] == UNRESOLVED) {
            state[i] =
                ComparisonDefinitions.equalsInternalId(
                        lv.tableIdAt(lp[i]),
                        lv.offsetAt(lp[i]),
                        rv.tableIdAt(rp[i]),
                        rv.offsetAt(rp[i]))
                    ? 0
                    : 1;
          }
        }
      }
    }
  }

  /**
   * Resolves the unresolved leaf pairs of {@code node} in native order: one dispatch per call on
   * the leaf's type, then the type's own loop. Native composes nested comparisons from GreaterThan
   * and Equals (comparison_functions.h), so the fixed-width loops compute {@code 2 * greater +
   * equal - 1} from those definitions: 1, 0, or -1 when the pair is neither greater nor equal. The
   * form has no data-dependent branch, which matters on unordered leaves.
   */
  private void compareLeaves(
      int node, VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    LogicalTypeId id = leafLogical[node];
    if (id == LogicalTypeId.BOOL) {
      compareBoolLeaves(lv, lp, rv, rp, n, state);
    } else if (id == LogicalTypeId.INT64) {
      compareInt64Leaves(lv, lp, rv, rp, n, state);
    } else if (id == LogicalTypeId.DATE) {
      compareInt32Leaves(lv, lp, rv, rp, n, state);
    } else if (id == LogicalTypeId.STRING) {
      compareStringLeaves(lv, lp, rv, rp, n, state);
    } else if (id == LogicalTypeId.INTERNAL_ID) {
      compareInternalIdLeaves(lv, lp, rv, rp, n, state);
    } else if (id == LogicalTypeId.DOUBLE) {
      compareDoubleLeaves(lv, lp, rv, rp, n, state);
    } else if (id == LogicalTypeId.FLOAT) {
      compareFloatLeaves(lv, lp, rv, rp, n, state);
    } else if (id == LogicalTypeId.INTERVAL) {
      compareIntervalLeaves(lv, lp, rv, rp, n, state);
    } else if (FunctionRegistry.isTemporal(id)) {
      // The timestamp types (DATE took its branch above) order numerically over their
      // stored INT64 value.
      compareInt64Leaves(lv, lp, rv, rp, n, state);
    } else if (FunctionRegistry.isKernelInteger(id)
        || id == LogicalTypeId.INT128
        || id == LogicalTypeId.UINT128
        || id == LogicalTypeId.DECIMAL) {
      // The other integer widths, signed or unsigned by their key type; SERIAL is
      // an INT64 key, and a decimal the signed key of its physical width.
      switch (leafKeys[node]) {
        case INT128 -> compareInt128Leaves(lv, lp, rv, rp, n, state);
        case UINT128 -> compareUInt128Leaves(lv, lp, rv, rp, n, state);
        case INT64 -> compareInt64Leaves(lv, lp, rv, rp, n, state);
        case INT32 -> compareInt32Leaves(lv, lp, rv, rp, n, state);
        case INT16 -> compareInt16Leaves(lv, lp, rv, rp, n, state);
        case INT8 -> compareInt8Leaves(lv, lp, rv, rp, n, state);
        case UINT64 -> compareUInt64Leaves(lv, lp, rv, rp, n, state);
        case UINT32 -> compareUInt32Leaves(lv, lp, rv, rp, n, state);
        case UINT16 -> compareUInt16Leaves(lv, lp, rv, rp, n, state);
        case UINT8 -> compareUInt8Leaves(lv, lp, rv, rp, n, state);
        case BOOL, FLOAT, DOUBLE, STRING, INTERNAL_ID, INTERVAL ->
            throw new IllegalStateException("no native ordered comparison for leaf " + id);
      }
    } else {
      throw new IllegalStateException("no native ordered comparison for leaf " + id);
    }
  }

  /** The normalized interval order, a recorded divergence from native's contradictory one. */
  private static void compareIntervalLeaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        long leftWord0 = lv.int128Low(lp[i]);
        long leftMicros = lv.int128High(lp[i]);
        long rightWord0 = rv.int128Low(rp[i]);
        long rightMicros = rv.int128High(rp[i]);
        int greater =
            IntervalDefinitions.greaterThanInterval(leftWord0, leftMicros, rightWord0, rightMicros)
                ? 1
                : 0;
        int equal =
            IntervalDefinitions.equalsInterval(leftWord0, leftMicros, rightWord0, rightMicros)
                ? 1
                : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareBoolLeaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        boolean a = lv.getBoolean(lp[i]);
        boolean b = rv.getBoolean(rp[i]);
        int greater = ComparisonDefinitions.greaterThanBool(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsBool(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareInt64Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        long a = lv.getLong(lp[i]);
        long b = rv.getLong(rp[i]);
        int greater = ComparisonDefinitions.greaterThanInt64(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsInt64(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareInt32Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        int a = lv.getInt(lp[i]);
        int b = rv.getInt(rp[i]);
        int greater = ComparisonDefinitions.greaterThanInt32(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsInt32(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareInt16Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        short a = lv.getShort(lp[i]);
        short b = rv.getShort(rp[i]);
        int greater = ComparisonDefinitions.greaterThanInt16(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsInt16(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareInt8Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        byte a = lv.getByte(lp[i]);
        byte b = rv.getByte(rp[i]);
        int greater = ComparisonDefinitions.greaterThanInt8(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsInt8(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareUInt64Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        long a = lv.getLong(lp[i]);
        long b = rv.getLong(rp[i]);
        int greater = ComparisonDefinitions.greaterThanUInt64(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsUInt64(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareUInt32Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        int a = lv.getInt(lp[i]);
        int b = rv.getInt(rp[i]);
        int greater = ComparisonDefinitions.greaterThanUInt32(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsUInt32(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareUInt16Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        short a = lv.getShort(lp[i]);
        short b = rv.getShort(rp[i]);
        int greater = ComparisonDefinitions.greaterThanUInt16(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsUInt16(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareUInt8Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        byte a = lv.getByte(lp[i]);
        byte b = rv.getByte(rp[i]);
        int greater = ComparisonDefinitions.greaterThanUInt8(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsUInt8(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  private static void compareInt128Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        long al = lv.int128Low(lp[i]);
        long ah = lv.int128High(lp[i]);
        long bl = rv.int128Low(rp[i]);
        long bh = rv.int128High(rp[i]);
        state[i] =
            Int128Definitions.lessThanInt128(al, ah, bl, bh)
                ? -1
                : Int128Definitions.greaterThanInt128(al, ah, bl, bh) ? 1 : 0;
      }
    }
  }

  private static void compareUInt128Leaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        long al = lv.int128Low(lp[i]);
        long ah = lv.int128High(lp[i]);
        long bl = rv.int128Low(rp[i]);
        long bh = rv.int128High(rp[i]);
        state[i] =
            Int128Definitions.lessThanUInt128(al, ah, bl, bh)
                ? -1
                : Int128Definitions.greaterThanUInt128(al, ah, bl, bh) ? 1 : 0;
      }
    }
  }

  private static void compareStringLeaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    MemorySegment leftData = lv.data();
    MemorySegment rightData = rv.data();
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        long ls = lv.utf8Start(lp[i]);
        int ll = (int) (lv.utf8End(lp[i]) - ls);
        long rs = rv.utf8Start(rp[i]);
        int rl = (int) (rv.utf8End(rp[i]) - rs);
        state[i] =
            ComparisonDefinitions.lessThanString(leftData, ls, ll, rightData, rs, rl)
                ? -1
                : ComparisonDefinitions.greaterThanString(leftData, ls, ll, rightData, rs, rl)
                    ? 1
                    : 0;
      }
    }
  }

  private static void compareInternalIdLeaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        long lt = lv.tableIdAt(lp[i]);
        long lo = lv.offsetAt(lp[i]);
        long rt = rv.tableIdAt(rp[i]);
        long ro = rv.offsetAt(rp[i]);
        int greater = ComparisonDefinitions.greaterThanInternalId(lt, lo, rt, ro) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsInternalId(lt, lo, rt, ro) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  /**
   * Native composes nested comparisons from GreaterThan and Equals (comparison_functions.h): a leaf
   * pair that is neither greater nor equal orders first, so a NaN leaf is less than every value in
   * both orders. The scalar IEEE {@code <} does not apply here.
   */
  private static void compareDoubleLeaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        double a = lv.getDouble(lp[i]);
        double b = rv.getDouble(rp[i]);
        int greater = ComparisonDefinitions.greaterThanDouble(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsDouble(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  /** The {@link #compareDoubleLeaves} rule over {@code FLOAT} leaves. */
  private static void compareFloatLeaves(
      VectorView lv, int[] lp, VectorView rv, int[] rp, int n, int[] state) {
    for (int i = 0; i < n; i++) {
      if (state[i] == UNRESOLVED) {
        float a = lv.getFloat(lp[i]);
        float b = rv.getFloat(rp[i]);
        int greater = ComparisonDefinitions.greaterThanFloat(a, b) ? 1 : 0;
        int equal = ComparisonDefinitions.equalsFloat(a, b) ? 1 : 0;
        state[i] = 2 * greater + equal - 1;
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Scratch and checks.

  private void requireShape() {
    if (shape == null) {
      throw new IllegalStateException("nested hash and equality need a key shape for " + layout);
    }
  }

  /**
   * Requires that an operand's complete schema is the admitted shape: two values whose physical
   * layouts coincide but whose parameterized types differ (for example {@code LIST(DATE)} and
   * {@code LIST(INT32)}) are never hashed or compared as the same key.
   */
  private void requireOperand(KeyShape operand) {
    requireShape();
    if (operand != shape && !shape.equals(operand)) {
      throw new IllegalArgumentException(
          "nested key of schema "
              + (operand == null ? "null" : operand.type())
              + " cannot be hashed or compared as schema "
              + shape.type());
    }
  }

  /** The admitted key shape, or {@code null} for copy-only operations. */
  public KeyShape shape() {
    return shape;
  }

  private void requireOrderable() {
    requireShape();
    if (!shape.orderable()) {
      throw new IllegalStateException(
          "no native ordered comparison for "
              + shape.type()
              + "; leaves must be BOOL, an integer type,"
              + " DATE, a timestamp type, STRING or INTERNAL_ID");
    }
  }

  private void requireLayout(VectorView view) {
    if (!hasLayout(view.layout())) {
      throw new IllegalArgumentException(
          "nested values of " + view.layout() + " do not have the shape " + layout);
    }
  }

  /**
   * Whether {@code other} equals this shape's layout. A structurally equal layout object seen once
   * is accepted by identity afterwards, so per-pair and per-run checks skip the deep comparison.
   */
  private boolean hasLayout(VectorLayout other) {
    if (other == layout || other == acceptedLayout) {
      return true;
    }
    if (!other.equals(layout)) {
      return false;
    }
    acceptedLayout = other;
    return true;
  }

  private int[] ensureSegments(int node, int n) {
    if (segments[node].length < n + 1) {
      int size = grown(segments[node].length, n + 1);
      account(segments[node].length, size, Integer.BYTES);
      segments[node] = new int[size];
    }
    return segments[node];
  }

  private int[] ensureStates(int node, int n) {
    return ensure(states, node, n);
  }

  private long[] ensureHashes(int node, int n) {
    if (hashes[node].length < n) {
      int size = grown(hashes[node].length, n);
      account(hashes[node].length, size, Long.BYTES);
      hashes[node] = new long[size];
    }
    return hashes[node];
  }

  /** The node's scratch with room for {@code n}; its previous content is not kept. */
  private int[] ensure(int[][] arrays, int node, int n) {
    if (arrays[node].length < n) {
      int size = grown(arrays[node].length, n);
      account(arrays[node].length, size, Integer.BYTES);
      arrays[node] = new int[size];
    }
    return arrays[node];
  }

  /** The node's scratch with room for {@code n}, keeping its previous content. */
  private int[] ensureKeep(int[][] arrays, int node, int n) {
    if (arrays[node].length < n) {
      int size = grown(arrays[node].length, n);
      account(arrays[node].length, size, Integer.BYTES);
      arrays[node] = Arrays.copyOf(arrays[node], size);
    }
    return arrays[node];
  }

  /**
   * Reserves the growth of one scratch array from {@code oldLength} to {@code newLength} elements
   * under the governor before it is allocated; a denial leaves the old array in place.
   */
  private void account(int oldLength, int newLength, int elementBytes) {
    if (closed) {
      throw new IllegalStateException("nested value operations are closed");
    }
    long delta = MemorySizes.checkedMultiply((long) newLength - oldLength, elementBytes);
    governor.reserve(delta);
    governor.commitReservation(delta);
    accountedBytes += delta;
  }

  /** The scratch bytes currently accounted under the governor. */
  public long accountedScratchBytes() {
    return accountedBytes;
  }

  /**
   * Returns every accounted scratch byte to the governor and drops the grown scratch; idempotent.
   * Later calls fail.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (int node = 0; node < nodes; node++) {
      left[node] = new int[0];
      right[node] = new int[0];
      segments[node] = new int[0];
      segmentEnds[node] = new int[0];
      tags[node] = new int[0];
      hashes[node] = new long[0];
      states[node] = new int[0];
    }
    long released = accountedBytes;
    accountedBytes = 0;
    governor.releaseAllocation(released);
  }

  private static int grown(int current, int needed) {
    long next = Math.max(needed, MemorySizes.checkedMultiply(Math.max(current, 1), 2));
    return (int) Math.min(next, Integer.MAX_VALUE - 8);
  }
}
