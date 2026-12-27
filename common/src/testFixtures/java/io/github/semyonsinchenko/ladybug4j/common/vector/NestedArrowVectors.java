package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.CommonContracts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.ArrowFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.testing.ArrowForeignViews;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.ReferenceManager;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.IntervalUnit;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.UnionMode;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * The explicit Arrow Java IPC/export boundary for nested vectors: {@link #adapt} turns {@link
 * NestedPublication}s into the Arrow field vectors of one {@link VectorSchemaRoot} whose buffers
 * are bounded foreign views ({@link PublicationRetain#exportView}) of the retained buffers, so
 * Arrow Java's IPC writer serializes a nested batch without a data, offset, type-ID, or validity
 * byte being copied first. Only this boundary creates the wrappers; kernels never see them.
 *
 * <p>Field mapping, from each column's complete {@link LogicalType}, whose execution layout must
 * equal the published layout: {@code LIST} to List (child {@value #ITEM}), {@code ARRAY} to
 * FixedSizeList of its size (child {@value #ITEM}), {@code STRUCT} and structural {@code MAP} (a
 * list of {@code KEY}/{@code VALUE} structs) to Struct and List with their field names, {@code
 * UNION} to a dense Union with type IDs {@code 0..n-1} and the member names, and every leaf to the
 * Arrow type of its native Arrow format in the contract type table: signed and unsigned integers of
 * every width, {@code FLOAT}, {@code DOUBLE}, {@code DATE}, timestamps, {@code INT128} as
 * decimal128(38, 0), {@code DECIMAL} stored in 16 bytes, {@code INTERVAL} as month_day_nano over a
 * value buffer the caller has already converted, {@code BOOL}, {@code STRING} as Utf8 (nested
 * stores use int32 offsets), and {@code BLOB} as Binary. {@code INTERNAL_ID} becomes a Struct of
 * the non-nullable int64 children {@code offset} and {@code table}, the client export's ID shape. A
 * type without an Arrow format or with a mismatched layout is rejected before any view exists.
 * Nullability follows the layout; a non-nullable node loads an empty validity buffer, for which
 * Arrow Java synthesizes an all-valid bitmap from the node counts (as it also does for a nullable
 * node with no nulls or only nulls) without reading or copying published bytes.
 *
 * <p>Ownership: on success the instance takes every retain of the given publications ({@link
 * NestedPublication#transferRetains()}) and owns the wrappers. Each foreign view's Arrow reference
 * count is authoritative: the wrappers hold the only references after {@code adapt} returns, so the
 * views release when the root closes. {@link #close()} closes the root; the retains close exactly
 * once, when the last foreign view is released: at once if no view is referenced elsewhere, or
 * later, from whichever thread releases the last outstanding view (for example a record batch that
 * outlived the adapter). Bytes in use are never freed early, and cleanup never becomes unreachable.
 * On failure in {@code adapt}, every wrapper and view is released and the publications stay owned
 * by the caller.
 *
 * <p>Lifetime: an IPC/export-boundary object ({@code BATCH_LOCAL}); setup allocates objects
 * proportional to the schema, never to rows. It must be closed before the allocator it was given.
 */
public final class NestedArrowVectors implements AutoCloseable {

  /** The child field name of list and fixed-size list fields. */
  public static final String ITEM = "item";

  private static final String ID_OFFSET = "offset";
  private static final String ID_TABLE = "table";

  /**
   * One adapted buffer slot of a publication node: its retain and range, and the foreign view's
   * reference manager (null when the slot loaded an empty buffer instead of a view).
   */
  private record Slot(PublicationRetain retain, long offset, ReferenceManager view) {}

  /**
   * Created and released foreign views and the deferred, exactly-once release of the retains; view
   * release may run on any thread.
   */
  private static final class ViewCounts {
    private final AtomicInteger created = new AtomicInteger();
    private final AtomicInteger released = new AtomicInteger();
    private final AtomicInteger outstanding = new AtomicInteger();
    private final AtomicBoolean closeRequested = new AtomicBoolean();
    private final AtomicBoolean retainsClosed = new AtomicBoolean();
    private volatile List<PublicationRetain> retains = List.of();
    private volatile RuntimeException failure;

    void viewCreated() {
      created.incrementAndGet();
      outstanding.incrementAndGet();
    }

    void viewReleased() {
      released.incrementAndGet();
      if (outstanding.decrementAndGet() == 0 && closeRequested.get()) {
        closeRetains();
      }
    }

    void requestClose() {
      closeRequested.set(true);
      if (outstanding.get() == 0) {
        closeRetains();
      }
    }

    private void closeRetains() {
      if (!retainsClosed.compareAndSet(false, true)) {
        return;
      }
      RuntimeException first = null;
      for (PublicationRetain retain : retains) {
        try {
          retain.close();
        } catch (RuntimeException closeFailure) {
          if (first == null) {
            first = closeFailure;
          } else {
            first.addSuppressed(closeFailure);
          }
        }
      }
      failure = first;
    }
  }

  private final VectorSchemaRoot root;
  private final List<List<List<Slot>>> slots;
  private final ViewCounts counts;
  private boolean closed;

  private NestedArrowVectors(
      VectorSchemaRoot root, List<List<List<Slot>>> slots, ViewCounts counts) {
    this.root = root;
    this.slots = slots;
    this.counts = counts;
  }

  /**
   * Wraps {@code columns} as the fields {@code names} of one Arrow root under {@code allocator},
   * which accounts the foreign views and any synthesized validity. Every column's root node must
   * publish the same row count. Records one Arrow wrapper per column in {@code metrics}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for a
   *     fixed width other than 1, 2, 4, or 8, before any view exists
   * @throws IllegalArgumentException for mismatched names, row counts, or an empty column list
   */
  public static NestedArrowVectors adapt(
      List<String> names,
      List<LogicalType> types,
      List<NestedPublication> columns,
      BufferAllocator allocator,
      MemoryMetrics metrics) {
    if (names == null || types == null || columns == null || allocator == null || metrics == null) {
      throw new IllegalArgumentException(
          "names, types, columns, allocator, and metrics are required");
    }
    if (columns.isEmpty() || names.size() != columns.size() || types.size() != columns.size()) {
      throw new IllegalArgumentException(
          names.size() + " names for " + columns.size() + " columns; at least one is required");
    }
    // Each column needs its own publication: a publication's retains transfer exactly once.
    for (int c = 0; c < columns.size(); c++) {
      if (columns.get(c) == null) {
        throw new IllegalArgumentException("column " + c + " has no publication");
      }
      for (int earlier = 0; earlier < c; earlier++) {
        if (columns.get(earlier) == columns.get(c)) {
          throw new IllegalArgumentException(
              "columns " + earlier + " and " + c + " share one publication; each needs its own");
        }
      }
    }
    long rows = columns.get(0).nodes().get(0).length();
    List<Field> fields = new ArrayList<>(columns.size());
    for (int c = 0; c < columns.size(); c++) {
      List<NestedPublication.Node> nodes = columns.get(c).nodes();
      if (nodes.get(0).length() != rows) {
        throw new IllegalArgumentException(
            "column " + c + " publishes " + nodes.get(0).length() + " rows, expected " + rows);
      }
      for (NestedPublication.Node node : nodes) {
        if (node.length() > Integer.MAX_VALUE) {
          throw new IllegalArgumentException("Arrow Java nodes hold at most 2^31 - 1 values");
        }
      }
      VectorLayout published = nodes.get(0).layout();
      if (!NestedVectors.layoutOf(types.get(c)).sameShape(published)) {
        throw new IllegalArgumentException(
            "column "
                + c
                + " of type "
                + types.get(c)
                + " does not have the published layout "
                + published);
      }
      fields.add(field(names.get(c), types.get(c), published));
    }

    ViewCounts counts = new ViewCounts();
    List<FieldVector> vectors = new ArrayList<>(columns.size());
    List<ArrowBuf> heldViews = new ArrayList<>();
    List<List<List<Slot>>> slots = new ArrayList<>(columns.size());
    try {
      for (int c = 0; c < columns.size(); c++) {
        FieldVector vector = fields.get(c).createVector(allocator);
        vectors.add(vector);
        Loader loader = new Loader(columns.get(c).nodes(), allocator, counts, heldViews);
        loader.load(vector);
        slots.add(List.copyOf(loader.columnSlots));
        metrics.recordArrowWrapper();
      }
    } catch (RuntimeException | Error failure) {
      for (FieldVector vector : vectors) {
        vector.close();
      }
      throw failure;
    } finally {
      // The wrappers took their own references; dropping the creation references leaves them the
      // sole holders, so each view releases when its wrapper does (or now, on failure).
      for (ArrowBuf view : heldViews) {
        view.close();
      }
    }
    // Ownership moves transactionally: on any failure from here, every loaded wrapper closes
    // (releasing its views) and every retain already transferred closes exactly once, while the
    // publications not yet transferred stay with the caller.
    List<PublicationRetain> retains = new ArrayList<>();
    try {
      for (NestedPublication column : columns) {
        retains.addAll(column.transferRetains());
      }
      counts.retains = List.copyOf(retains);
      VectorSchemaRoot root = new VectorSchemaRoot(new Schema(fields), vectors, (int) rows);
      return new NestedArrowVectors(root, List.copyOf(slots), counts);
    } catch (RuntimeException | Error failure) {
      for (FieldVector vector : vectors) {
        vector.close();
      }
      for (PublicationRetain retain : retains) {
        try {
          retain.close();
        } catch (RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
      }
      throw failure;
    }
  }

  /** The Arrow root over the retained buffers; valid until {@link #close()}. */
  public VectorSchemaRoot root() {
    ensureOpen();
    return root;
  }

  /** Foreign views created by {@link #adapt}. */
  public int viewsCreated() {
    return counts.created.get();
  }

  /** Foreign views whose last Arrow reference has dropped. */
  public int viewsReleased() {
    return counts.released.get();
  }

  /**
   * The raw address of the view loaded for buffer {@code slot} of publication node {@code node} of
   * column {@code column}, for boundary identity tests only: the retain's captured address plus the
   * slot's offset, never persisted.
   *
   * @throws IllegalStateException when that slot loaded an empty buffer instead of a view
   */
  public long viewAddressForDiagnostics(int column, int node, int slot) {
    ensureOpen();
    Slot adapted = slots.get(column).get(node).get(slot);
    if (adapted.view() == null) {
      throw new IllegalStateException("slot " + slot + " of node " + node + " loaded no view");
    }
    return adapted.retain().addressForDiagnostics() + adapted.offset();
  }

  /**
   * Whether {@code buffer} shares the reference count of the view loaded for that slot, that is,
   * whether it is that view or a buffer Arrow derived from it without copying.
   */
  public boolean sharesView(int column, int node, int slot, ArrowBuf buffer) {
    ensureOpen();
    ReferenceManager view = slots.get(column).get(node).get(slot).view();
    return view != null && buffer.getReferenceManager() == view;
  }

  /**
   * Closes the root, releasing every view, and then every retain exactly once; idempotent.
   *
   * @throws IllegalStateException when a view is still referenced outside the root; the retains
   *     then stay open so no referenced byte is freed
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    root.close();
    counts.requestClose();
    RuntimeException failure = counts.failure;
    if (failure != null) {
      throw failure;
    }
  }

  /** Whether every retain has been released: after close, once the last foreign view went. */
  public boolean retainsReleased() {
    return counts.retainsClosed.get();
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("nested Arrow vectors are closed");
    }
  }

  private static Field field(String name, LogicalType type, VectorLayout layout) {
    return switch (layout.form()) {
      case FIXED_WIDTH, BOOLEAN, UTF8 ->
          new Field(name, fieldType(layout, leafType(type, layout)), null);
      case INTERNAL_ID ->
          new Field(
              name,
              fieldType(layout, ArrowType.Struct.INSTANCE),
              List.of(idChild(ID_OFFSET), idChild(ID_TABLE)));
      case LIST ->
          new Field(
              name,
              fieldType(layout, ArrowType.List.INSTANCE),
              List.of(field(ITEM, childTypes(type).get(0), layout.child(0))));
      case FIXED_LIST ->
          new Field(
              name,
              fieldType(layout, new ArrowType.FixedSizeList(layout.listSize())),
              List.of(field(ITEM, childTypes(type).get(0), layout.child(0))));
      case STRUCT ->
          new Field(name, fieldType(layout, ArrowType.Struct.INSTANCE), children(type, layout));
      case DENSE_UNION -> {
        int[] typeIds = new int[layout.children().size()];
        for (int i = 0; i < typeIds.length; i++) {
          typeIds[i] = i;
        }
        yield new Field(
            name,
            fieldType(layout, new ArrowType.Union(UnionMode.Dense, typeIds)),
            children(type, layout));
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    };
  }

  /** The child types in layout child order; a union's native tag is not a child. */
  private static List<LogicalType> childTypes(LogicalType type) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> List.of(list.child());
      case LogicalType.ArrayTypeInfo array -> List.of(array.child());
      case LogicalType.StructTypeInfo struct -> {
        int first =
            type.id()
                    == io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.UNION
                ? 1
                : 0;
        List<LogicalType> types = new ArrayList<>(struct.fields().size());
        for (int i = first; i < struct.fields().size(); i++) {
          types.add(struct.fields().get(i).type());
        }
        yield types;
      }
      case LogicalType.DecimalTypeInfo decimal -> List.of();
      case LogicalType.None none -> List.of();
    };
  }

  /** The Arrow type of a scalar leaf, from its native Arrow format in the contract table. */
  private static ArrowType leafType(LogicalType type, VectorLayout layout) {
    // The contract keeps native's duration format, which cannot hold months and days. The caller
    // publishes an INTERVAL leaf whose value buffer it has converted to month_day_nano.
    if (type.id() == LogicalTypeId.INTERVAL) {
      return new ArrowType.Interval(IntervalUnit.MONTH_DAY_NANO);
    }
    ArrowFormat format = type.id().arrowFormat();
    return switch (format) {
      case BOOLEAN -> ArrowType.Bool.INSTANCE;
      case INT8 -> new ArrowType.Int(8, true);
      case INT16 -> new ArrowType.Int(16, true);
      case INT32 -> new ArrowType.Int(32, true);
      case INT64 -> new ArrowType.Int(64, true);
      case UINT8 -> new ArrowType.Int(8, false);
      case UINT16 -> new ArrowType.Int(16, false);
      case UINT32 -> new ArrowType.Int(32, false);
      case UINT64 -> new ArrowType.Int(64, false);
      case FLOAT -> new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE);
      case DOUBLE -> new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE);
      case DECIMAL128_38_0 -> new ArrowType.Decimal(38, 0, 128);
      case DECIMAL -> {
        if (layout.form() != VectorLayout.Form.FIXED_WIDTH || layout.byteWidth() != 16) {
          throw Placeholder.fail(
              CommonContracts.NESTED_VECTORS,
              "no Arrow IPC field for " + type + " stored in " + layout);
        }
        LogicalType.DecimalTypeInfo decimal = (LogicalType.DecimalTypeInfo) type.extraTypeInfo();
        yield new ArrowType.Decimal(decimal.precision(), decimal.scale(), 128);
      }
      case DATE_DAY -> new ArrowType.Date(DateUnit.DAY);
      case TIMESTAMP_SEC -> new ArrowType.Timestamp(TimeUnit.SECOND, null);
      case TIMESTAMP_MILLI -> new ArrowType.Timestamp(TimeUnit.MILLISECOND, null);
      case TIMESTAMP_MICRO -> new ArrowType.Timestamp(TimeUnit.MICROSECOND, null);
      case TIMESTAMP_NANO -> new ArrowType.Timestamp(TimeUnit.NANOSECOND, null);
      case TIMESTAMP_MICRO_UTC -> new ArrowType.Timestamp(TimeUnit.MICROSECOND, "UTC");
      case UTF8 -> ArrowType.Utf8.INSTANCE;
      case BINARY -> ArrowType.Binary.INSTANCE;
      case NOT_EXPORTABLE, DURATION_MICRO, UUID, LIST, FIXED_SIZE_LIST, MAP, STRUCT, UNION ->
          throw Placeholder.fail(
              CommonContracts.NESTED_VECTORS, "no Arrow IPC leaf field for " + type);
    };
  }

  private static List<Field> children(LogicalType type, VectorLayout layout) {
    List<LogicalType> types = childTypes(type);
    List<Field> children = new ArrayList<>(layout.children().size());
    for (int i = 0; i < layout.children().size(); i++) {
      children.add(field(layout.names().get(i), types.get(i), layout.child(i)));
    }
    return children;
  }

  private static FieldType fieldType(VectorLayout layout, ArrowType type) {
    return layout.nullable() ? FieldType.nullable(type) : FieldType.notNullable(type);
  }

  private static Field idChild(String name) {
    return new Field(name, FieldType.notNullable(new ArrowType.Int(64, true)), null);
  }

  /** Loads one column's publication nodes into its Arrow vector tree in schema preorder. */
  private static final class Loader {
    private final List<NestedPublication.Node> nodes;
    private final BufferAllocator allocator;
    private final ViewCounts counts;
    private final List<ArrowBuf> heldViews;
    private final List<List<Slot>> columnSlots = new ArrayList<>();
    private int next;

    Loader(
        List<NestedPublication.Node> nodes,
        BufferAllocator allocator,
        ViewCounts counts,
        List<ArrowBuf> heldViews) {
      this.nodes = nodes;
      this.allocator = allocator;
      this.counts = counts;
      this.heldViews = heldViews;
    }

    void load(FieldVector root) {
      loadNode(root);
      if (next != nodes.size()) {
        throw new IllegalStateException(
            "publication has " + nodes.size() + " nodes, the schema consumed " + next);
      }
    }

    private void loadNode(FieldVector vector) {
      NestedPublication.Node node = nodes.get(next++);
      List<NestedPublication.Buffer> published = node.buffers();
      List<Slot> nodeSlots = new ArrayList<>(published.size());
      List<ArrowBuf> buffers = new ArrayList<>(published.size());
      for (NestedPublication.Buffer buffer : published) {
        buffers.add(view(buffer, nodeSlots));
      }
      columnSlots.add(List.copyOf(nodeSlots));
      ArrowFieldNode fieldNode = new ArrowFieldNode(node.length(), node.nullCount());
      List<FieldVector> children = vector.getChildrenFromFields();
      switch (node.layout().form()) {
        case INTERNAL_ID -> {
          // Published [validity, table IDs, ID offsets] become a struct of offset and table.
          ArrowFieldNode childNode = new ArrowFieldNode(node.length(), 0);
          vector.loadFieldBuffers(fieldNode, List.of(buffers.get(0)));
          ArrowBuf empty = allocator.getEmpty();
          children.get(0).loadFieldBuffers(childNode, List.of(empty, buffers.get(2)));
          children.get(1).loadFieldBuffers(childNode, List.of(empty, buffers.get(1)));
        }
        case FIXED_WIDTH, BOOLEAN, UTF8, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> {
          vector.loadFieldBuffers(fieldNode, buffers);
          if (children.size() != node.layout().children().size()) {
            throw new IllegalStateException(
                "Arrow field has " + children.size() + " children for " + node.layout());
          }
          for (FieldVector child : children) {
            loadNode(child);
          }
        }
        case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
      }
    }

    private ArrowBuf view(NestedPublication.Buffer buffer, List<Slot> nodeSlots) {
      if (buffer.retain() == null || buffer.length() == 0) {
        nodeSlots.add(new Slot(buffer.retain(), buffer.offset(), null));
        return allocator.getEmpty();
      }
      ArrowBuf view =
          ArrowForeignViews.view(
              buffer.retain(), allocator, buffer.offset(), buffer.length(), counts::viewReleased);
      counts.viewCreated();
      heldViews.add(view);
      nodeSlots.add(new Slot(buffer.retain(), buffer.offset(), view.getReferenceManager()));
      return view;
    }
  }
}
