package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.testing.ArrowForeignViews;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;

/**
 * The explicit Arrow publication boundary over one {@link ValueVector}: {@link #retain} keeps the
 * vector's data and validity buffers alive with fresh Arrow references through the sanctioned
 * {@link PublicationRetain} channel and builds one Arrow field-vector wrapper over exactly those
 * bytes, without copying. Arrow views, bounded FFM views, Vector API operations, and
 * generated-stage-shaped access therefore observe the same physical buffers. The wrapper is created
 * only here, at import/export/result boundaries; vector access, selection conversion, and
 * expression-shaped code never create one.
 *
 * <p>Logical range: the field-node value count is the vector's declared logical count ({@code
 * vector.count()}), and the null count covers exactly that range; producers declare the window with
 * {@code setBaseAndCount} or a chunk reset before publication. The data buffer handed to Arrow is
 * still the full physical window - the whole retained buffer at base zero, the remaining rows from
 * a nonzero base - so buffer identity and the zero-copy data path are unchanged, and a shifted
 * window can never address past the retained buffer.
 *
 * <p>Validity tails: the wrapper slices the vector's validity bytes zero-copy. A published count
 * that is not a multiple of eight requires the bits above it in the final byte to be zero (every
 * batch that went through a chunk reset, and every whole vector whose producer respected the tail
 * contract). A contaminated shared tail byte - a slice whose parent rows continue past the exposed
 * count - is rejected deterministically before any retain: repairing it would either copy bytes
 * (the zero-copy boundary forbids interop copies) or mutate the parent's borrowed bytes. Producers
 * clear the tail with {@link ValueVector#clearPublicationTail()}, which knows the window's base and
 * count, before publishing such a slice. No byte is ever copied.
 *
 * <p>Publishable layouts are fixed widths 1, 2, 4, and 8 (published as the matching Arrow primitive
 * width; no typed interpretation of the raw little-endian values is claimed) and bit-packed
 * Boolean. A slice is publishable when its bit-packed buffers start at a byte-aligned bit offset,
 * because Arrow field buffers carry no bit offset: that means any base for non-nullable fixed
 * width, and base multiples of eight for nullable fixed width and for Boolean. UTF-8 and
 * internal-ID publication is deferred and rejected before any retain.
 *
 * <p>Lifetime: the view owns only its retained Arrow references, any validity scratch, and the
 * wrapper. {@link #close()} releases exactly those (idempotently); the vector's leases, owners,
 * scope, and any transferred result retain are untouched and stay authoritative. This class
 * participates in the batch lifetime ({@code BATCH_LOCAL}) and must not outlive the batch that
 * produced it.
 */
public final class ArrowVectorView implements AutoCloseable {

  private static final BufferAllocator VIEWS = new RootAllocator();

  private final org.apache.arrow.vector.FieldVector wrapper;
  private final PublicationRetain retainedData;
  private final PublicationRetain retainedValidity;
  private final ArrowBuf wrapperData;
  private final ArrowBuf wrapperValidity;
  private final long dataWindowOffsetBytes;
  private final long validityWindowOffsetBytes;
  private final long retainedDataBytes;
  private final long retainedValidityBytes;
  private final long valueCount;
  private final long nullCount;
  private boolean closed;

  private ArrowVectorView(
      org.apache.arrow.vector.FieldVector wrapper,
      PublicationRetain retainedData,
      PublicationRetain retainedValidity,
      ArrowBuf wrapperData,
      ArrowBuf wrapperValidity,
      long dataWindowOffsetBytes,
      long validityWindowOffsetBytes,
      long retainedDataBytes,
      long retainedValidityBytes,
      long valueCount,
      long nullCount) {
    this.wrapper = wrapper;
    this.retainedData = retainedData;
    this.retainedValidity = retainedValidity;
    this.wrapperData = wrapperData;
    this.wrapperValidity = wrapperValidity;
    this.dataWindowOffsetBytes = dataWindowOffsetBytes;
    this.validityWindowOffsetBytes = validityWindowOffsetBytes;
    this.retainedDataBytes = retainedDataBytes;
    this.retainedValidityBytes = retainedValidityBytes;
    this.valueCount = valueCount;
    this.nullCount = nullCount;
  }

  /**
   * Retains {@code vector}'s underlying buffers and creates the Arrow wrapper over them without
   * copying data. Unsupported layouts are rejected before any retain or wrapper allocation, and
   * {@code metrics} records exactly one Arrow wrapper.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for
   *     layouts outside the publishable subset described in the class documentation
   */
  public static ArrowVectorView retain(ValueVector vector, MemoryMetrics metrics) {
    if (vector == null) {
      throw new IllegalArgumentException("vector");
    }
    if (metrics == null) {
      throw new IllegalArgumentException("metrics");
    }
    rejectUnpublishable(vector);
    long count = vector.count();
    rejectContaminatedTail(vector, count);
    long nullCount = countNulls(vector);
    // Retain acquisition, wrapper creation, and wrapper loading are one transaction: a failure at
    // any step releases every retain through PublicationRetain.close(), which is what decrements
    // the owners' authority. Closing the raw ArrowBuf instead would strand activeLeases and defer
    // physical release forever.
    PublicationRetain data = null;
    PublicationRetain validity = null;
    MemoryOwner.Member dataBuffer = vector.valueBufferForPublication();
    MemoryOwner.Member validityBuffer =
        vector.layout().nullable() ? vector.validityBufferForPublication() : null;
    try {
      data = dataBuffer.owner().retainForPublication();
      validity = validityBuffer != null ? validityBuffer.owner().retainForPublication() : null;
      ArrowVectorView view =
          createWrapper(
              vector, data, dataBuffer, validity, validityBuffer, count, nullCount, metrics);
      metrics.recordArrowWrapper();
      return view;
    } catch (RuntimeException | Error failure) {
      if (validity != null) {
        validity.close();
      }
      if (data != null) {
        data.close();
      }
      throw failure;
    }
  }

  /** The wrapped Arrow field vector over the retained buffers. */
  public org.apache.arrow.vector.ValueVector arrowVector() {
    ensureOpen();
    return wrapper;
  }

  /** The field-node value count: the vector's declared logical count. */
  public long valueCount() {
    ensureOpen();
    return valueCount;
  }

  /** The number of null rows inside the published logical range. */
  public long nullCount() {
    ensureOpen();
    return nullCount;
  }

  /** The capacity of the retained data buffer: its range of the owner's allocation. */
  public long retainedDataBytes() {
    ensureOpen();
    return retainedDataBytes;
  }

  /** The capacity of the validity buffer backing the wrapper; zero for non-nullable layouts. */
  public long retainedValidityBytes() {
    ensureOpen();
    return retainedValidityBytes;
  }

  /**
   * The raw address of the data window handed to the Arrow wrapper, for boundary identity tests
   * only. The value is the sanctioned publication retain's captured address plus the window's byte
   * offset; it is never persisted and stays valid while this view is open.
   */
  public long dataAddressForDiagnostics() {
    ensureOpen();
    return retainedData.addressForDiagnostics() + dataWindowOffsetBytes;
  }

  /**
   * The raw address of the validity window handed to the Arrow wrapper, for boundary identity tests
   * only; same lifetime and handling as {@link #dataAddressForDiagnostics}.
   *
   * @throws IllegalStateException for non-nullable layouts, which publish no validity buffer
   */
  public long validityAddressForDiagnostics() {
    ensureOpen();
    if (wrapperValidity == null) {
      throw new IllegalStateException("non-nullable views publish no validity buffer");
    }
    return retainedValidity.addressForDiagnostics() + validityWindowOffsetBytes;
  }

  /**
   * Releases the wrapper, this view's retained Arrow references, and any validity scratch, exactly
   * once. The vector's leases and owners, and any lease transferred to a result scope, are
   * untouched.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      // Arrow wrapper close is idempotent, so a caller that closed it first is tolerated.
      wrapper.close();
    } finally {
      retainedData.close();
      if (retainedValidity != null) {
        retainedValidity.close();
      }
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("arrow vector view is closed");
    }
  }

  /** Rejects every layout outside the publishable subset before any retain or allocation. */
  private static void rejectUnpublishable(ValueVector vector) {
    VectorLayout layout = vector.layout();
    switch (layout.form()) {
      case FIXED_WIDTH -> {
        int width = layout.byteWidth();
        if (width != 1 && width != 2 && width != 4 && width != 8) {
          unpublishable("layout not publishable: " + layout);
        }
        if (layout.nullable() && vector.base() % Byte.SIZE != 0) {
          unpublishable("nullable validity bit offset " + vector.base() + " is not byte aligned");
        }
      }
      case BOOLEAN -> {
        if (vector.base() % Byte.SIZE != 0) {
          unpublishable("bit-packed value offset " + vector.base() + " is not byte aligned");
        }
      }
      case UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED ->
          unpublishable("layout not publishable: " + layout);
    }
  }

  private static void unpublishable(String reason) {
    throw new IllegalArgumentException(reason);
  }

  private static ArrowVectorView createWrapper(
      ValueVector vector,
      PublicationRetain data,
      MemoryOwner.Member dataBuffer,
      PublicationRetain validity,
      MemoryOwner.Member validityBuffer,
      long count,
      long nullCount,
      MemoryMetrics metrics) {
    VectorLayout layout = vector.layout();
    // Wrappers are foreign views under one allocator of their own; the retains keep the bytes.
    BufferAllocator allocator = VIEWS;
    org.apache.arrow.vector.FieldVector wrapper = newWrapper(fieldOf(layout), allocator, layout);
    // A failure while forming the window or loading the buffers must close the wrapper, which
    // releases whatever buffer references it already adopted; the retains themselves are rolled
    // back by the caller's transaction.
    try {
      return createLoadedWrapper(
          vector,
          wrapper,
          data,
          dataBuffer,
          validity,
          validityBuffer,
          layout,
          allocator,
          count,
          nullCount);
    } catch (RuntimeException | Error failure) {
      wrapper.close();
      throw failure;
    }
  }

  private static ArrowVectorView createLoadedWrapper(
      ValueVector vector,
      org.apache.arrow.vector.FieldVector wrapper,
      PublicationRetain data,
      MemoryOwner.Member dataBuffer,
      PublicationRetain validity,
      MemoryOwner.Member validityBuffer,
      VectorLayout layout,
      BufferAllocator allocator,
      long count,
      long nullCount) {
    int base = vector.base();
    int capacity = vector.capacity();
    // A grouped buffer is a range of its owner's allocation; windows are relative to that range.
    long dataWindowOffset = dataBuffer.offset() + windowOffsetBytes(layout, base);
    long dataWindowBytes = dataWindowBytes(layout, base, capacity, count, dataBuffer.bytes());
    ArrowBuf wrapperData =
        ArrowForeignViews.view(data, allocator, dataWindowOffset, dataWindowBytes, () -> {});
    ArrowBuf wrapperValidity = null;
    long validityWindowOffset = 0;
    List<ArrowBuf> buffers;
    if (layout.nullable()) {
      long validityBytes = (count + 7L) >>> 3;
      validityWindowOffset = validityBuffer.offset() + (base >>> 3);
      wrapperValidity =
          ArrowForeignViews.view(
              validity, allocator, validityWindowOffset, validityBytes, () -> {});
      buffers = List.of(wrapperValidity, wrapperData);
    } else {
      // Non-nullable Arrow fields still load two buffers; the empty buffer makes Arrow synthesize
      // an all-valid validity bitmap, so no data bytes are copied and none of our references are
      // adopted by the wrapper.
      buffers = List.of(allocator.getEmpty(), wrapperData);
    }
    wrapper.loadFieldBuffers(new ArrowFieldNode(count, nullCount), buffers);
    // The wrapper took its own references; the views' first references are not needed.
    wrapperData.close();
    if (wrapperValidity != null) {
      wrapperValidity.close();
    }
    return new ArrowVectorView(
        wrapper,
        data,
        validity,
        wrapperData,
        wrapperValidity,
        dataWindowOffset,
        validityWindowOffset,
        dataBuffer.bytes(),
        validityBuffer == null ? 0 : validityBuffer.bytes(),
        count,
        nullCount);
  }

  /**
   * The byte extent of the published data window: the whole logical capacity at base zero, or the
   * physical rows remaining from a nonzero base, so a shifted window can never slice past the
   * retained buffer. A window smaller than the declared count reports a corrupt vector instead.
   */
  private static long dataWindowBytes(
      VectorLayout layout, int base, int capacity, long count, long bufferBytes) {
    if (base == 0) {
      return windowSpanBytes(layout, capacity);
    }
    long totalRows = bufferRows(layout, bufferBytes);
    long availableRows = totalRows - base;
    if (availableRows < count) {
      throw new IllegalStateException(
          "shifted window ["
              + base
              + ", "
              + (base + count)
              + ") exceeds the retained buffer's "
              + totalRows
              + " rows");
    }
    return windowSpanBytes(layout, availableRows);
  }

  /** The rows a retained data buffer physically holds for {@code layout}. */
  private static long bufferRows(VectorLayout layout, long bufferBytes) {
    if (layout.form() == VectorLayout.Form.BOOLEAN) {
      return bufferBytes * Byte.SIZE;
    }
    return bufferBytes / layout.byteWidth();
  }

  /** The bytes a window of {@code rows} occupies in its buffer. */
  private static long windowSpanBytes(VectorLayout layout, long rows) {
    if (layout.form() == VectorLayout.Form.BOOLEAN) {
      return (rows + 7L) >>> 3;
    }
    return MemorySizes.checkedMultiply(rows, layout.byteWidth());
  }

  /**
   * Rejects a nullable window whose tail bits above {@code count} are set, before any retain: the
   * validity contract requires zero unused bits above the exposed count, and repairing a shared
   * tail byte here would either copy bytes or mutate the parent's borrowed bytes.
   */
  private static void rejectContaminatedTail(ValueVector vector, long count) {
    if (!vector.layout().nullable()) {
      return;
    }
    long tail = count & 7;
    if (tail == 0) {
      return;
    }
    long validityBytes = (count + 7L) >>> 3;
    MemorySegment validityWindow =
        vector.validitySegment().asSlice(vector.base() >>> 3, validityBytes);
    if (tailBitsAreContaminated(validityWindow, count)) {
      throw new IllegalStateException(
          "validity bits above the exposed count "
              + count
              + " are set; clear the publication tail with ValueVector.clearPublicationTail"
              + " (window-aware) before publishing a sliced window");
    }
  }

  /** Reads the bits above {@code count} in the window's final byte; true when any is set. */
  private static boolean tailBitsAreContaminated(MemorySegment validityWindow, long count) {
    long tail = count & 7;
    if (tail == 0) {
      return false;
    }
    long lastByteIndex = ((count + 7L) >>> 3) - 1;
    int lastByte = validityWindow.get(ValueLayout.JAVA_BYTE, lastByteIndex) & 0xFF;
    int tailMask = ~((1 << (int) tail) - 1) & 0xFF;
    return (lastByte & tailMask) != 0;
  }

  private static long windowOffsetBytes(VectorLayout layout, int base) {
    if (layout.form() == VectorLayout.Form.BOOLEAN) {
      return base >>> 3;
    }
    return MemorySizes.checkedMultiply(base, layout.byteWidth());
  }

  private static Field fieldOf(VectorLayout layout) {
    String name = "value";
    if (layout.form() == VectorLayout.Form.BOOLEAN) {
      return layout.nullable()
          ? Field.nullable(name, ArrowType.Bool.INSTANCE)
          : Field.notNullable(name, ArrowType.Bool.INSTANCE);
    }
    ArrowType type = new ArrowType.Int(layout.byteWidth() * Byte.SIZE, true);
    return layout.nullable() ? Field.nullable(name, type) : Field.notNullable(name, type);
  }

  private static org.apache.arrow.vector.FieldVector newWrapper(
      Field field, BufferAllocator allocator, VectorLayout layout) {
    if (layout.form() == VectorLayout.Form.BOOLEAN) {
      return new BitVector(field, allocator);
    }
    return switch (layout.byteWidth()) {
      case 1 -> new TinyIntVector(field, allocator);
      case 2 -> new SmallIntVector(field, allocator);
      case 4 -> new IntVector(field, allocator);
      case 8 -> new BigIntVector(field, allocator);
      default -> throw new AssertionError("unsupported widths are rejected earlier");
    };
  }

  /** Counts null rows over the published logical range through the vector's validated access. */
  private static long countNulls(ValueVector vector) {
    if (!vector.layout().nullable()) {
      return 0;
    }
    long nulls = 0;
    for (int i = 0; i < vector.count(); i++) {
      if (vector.isNull(i)) {
        nulls++;
      }
    }
    return nulls;
  }
}
