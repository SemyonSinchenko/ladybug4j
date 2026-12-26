package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.internal.NativeMemory;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The producer side of the Arrow C Data Interface, written with FFM and no Arrow library: it fills
 * a consumer-allocated {@code ArrowArrayStream} and, through it, consumer-allocated {@code
 * ArrowSchema} and {@code ArrowArray} base structs. As the interface prescribes, the consumer
 * allocates only those base structs; everything they point to (child structs, pointer arrays,
 * format and name strings, metadata, error text) lives in one native block per exported tree that
 * this class allocates, and the data buffers are the bytes of open {@link PublicationRetain}s.
 *
 * <p>Callbacks: six upcall stubs created once per process in the global arena and never freed (a
 * consumer may release an array after its database closed): one {@code release} per struct kind and
 * the stream's {@code get_schema}, {@code get_next} and {@code get_last_error}. A struct's {@code
 * private_data} holds a handle id, never an address, resolved through a process-wide handle table.
 * Every callback catches every {@link Throwable}: an exception must never unwind into native code.
 *
 * <p>Release: every struct of an exported tree, the consumer's base struct included, counts once. A
 * struct's release releases its children whose {@code release} is still set (a child the consumer
 * moved away has it cleared at its old place and is released later from its new one), then clears
 * its own {@code release}. The tree's block is freed, and its {@code released} callback runs, when
 * its last struct is released, on whichever thread does so. Release never blocks on a lock held
 * across execution or I/O and never calls into the consumer.
 *
 * <p>Threading: a stream's {@code get_schema} and {@code get_next} may run on any thread, one at a
 * time, as the interface requires of its consumer.
 */
public final class ArrowCData {

  /** A schema node: its C Data format string, name, metadata, nullability, and children. */
  public record Schema(
      String format,
      String name,
      Map<String, String> metadata,
      boolean nullable,
      List<Schema> children) {

    public Schema {
      metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
      children = children == null ? List.of() : List.copyOf(children);
    }

    /** A nullable node without metadata. */
    public static Schema of(String format, String name, Schema... children) {
      return new Schema(format, name, Map.of(), true, List.of(children));
    }

    /** This node made non-nullable. */
    public Schema notNullable() {
      return new Schema(format, name, metadata, false, children);
    }
  }

  /**
   * One buffer of an exported array: {@code [offset, offset + length)} of {@code retain}'s buffer,
   * or the C {@code NULL} pointer when {@code retain} is {@code null}.
   */
  public record Buffer(PublicationRetain retain, long offset, long length) {

    /** The {@code NULL} buffer pointer: an absent validity bitmap, or an empty buffer. */
    public static final Buffer NONE = new Buffer(null, 0, 0);
  }

  /** An array node: its length, null count, buffers in C Data order, and children. */
  public record Array(long length, long nullCount, List<Buffer> buffers, List<Array> children) {}

  /**
   * One exported batch: its array tree, and the callback that runs exactly once when the consumer
   * released the tree's last struct, or when the batch could not be written.
   */
  public record Batch(Array array, Runnable released) {}

  /** The producer behind one exported stream. */
  public interface Stream {

    /** The schema of every batch, a struct ({@code +s}) of the columns. */
    Schema schema();

    /**
     * The next batch, or {@code null} at the end of the stream.
     *
     * @throws RuntimeException whose message is the {@code get_last_error} text of the failure
     */
    Batch next();

    /** The consumer released the stream; never throws. */
    void release();
  }

  private static final System.Logger LOGGER = System.getLogger(ArrowCData.class.getName());

  /** {@code ArrowSchema}: format, name, metadata, flags, n_children, children, dictionary. */
  private static final long SCHEMA_BYTES = 72;

  private static final long SCHEMA_FORMAT = 0;
  private static final long SCHEMA_NAME = 8;
  private static final long SCHEMA_METADATA = 16;
  private static final long SCHEMA_FLAGS = 24;
  private static final long SCHEMA_CHILD_COUNT = 32;
  private static final long SCHEMA_CHILDREN = 40;
  private static final long SCHEMA_RELEASE = 56;
  private static final long SCHEMA_PRIVATE = 64;

  /** {@code ArrowArray}: length, null_count, offset, n_buffers, n_children, buffers, children. */
  private static final long ARRAY_BYTES = 80;

  private static final long ARRAY_LENGTH = 0;
  private static final long ARRAY_NULL_COUNT = 8;
  private static final long ARRAY_BUFFER_COUNT = 24;
  private static final long ARRAY_CHILD_COUNT = 32;
  private static final long ARRAY_BUFFERS = 40;
  private static final long ARRAY_CHILDREN = 48;
  private static final long ARRAY_RELEASE = 64;
  private static final long ARRAY_PRIVATE = 72;

  /** {@code ArrowArrayStream}: get_schema, get_next, get_last_error, release, private_data. */
  public static final long STREAM_BYTES = 40;

  private static final long STREAM_GET_SCHEMA = 0;
  private static final long STREAM_GET_NEXT = 8;
  private static final long STREAM_GET_LAST_ERROR = 16;
  private static final long STREAM_RELEASE = 24;
  private static final long STREAM_PRIVATE = 32;

  private static final long FLAG_NULLABLE = 2;

  /** {@code errno} values the stream callbacks return. */
  private static final int EIO = 5;

  private static final int ENOMEM = 12;
  private static final int EINVAL = 22;

  private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG;
  private static final ValueLayout.OfInt NATIVE_INT =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.nativeOrder());

  private static final MemorySegment RELEASE_SCHEMA;
  private static final MemorySegment RELEASE_ARRAY;
  private static final MemorySegment RELEASE_STREAM;
  private static final MemorySegment GET_SCHEMA;
  private static final MemorySegment GET_NEXT;
  private static final MemorySegment GET_LAST_ERROR;

  static {
    MethodHandles.Lookup lookup = MethodHandles.lookup();
    try {
      MethodType release = MethodType.methodType(void.class, MemorySegment.class);
      FunctionDescriptor releaseDescriptor = FunctionDescriptor.ofVoid(ValueLayout.ADDRESS);
      RELEASE_SCHEMA =
          NativeMemory.upcall(
              lookup.findStatic(ArrowCData.class, "releaseSchema", release), releaseDescriptor);
      RELEASE_ARRAY =
          NativeMemory.upcall(
              lookup.findStatic(ArrowCData.class, "releaseArray", release), releaseDescriptor);
      RELEASE_STREAM =
          NativeMemory.upcall(
              lookup.findStatic(ArrowCData.class, "releaseStream", release), releaseDescriptor);
      MethodType fill = MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class);
      FunctionDescriptor fillDescriptor =
          FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS);
      GET_SCHEMA =
          NativeMemory.upcall(
              lookup.findStatic(ArrowCData.class, "getSchema", fill), fillDescriptor);
      GET_NEXT =
          NativeMemory.upcall(lookup.findStatic(ArrowCData.class, "getNext", fill), fillDescriptor);
      MethodHandle lastError =
          lookup.findStatic(
              ArrowCData.class,
              "getLastError",
              MethodType.methodType(MemorySegment.class, MemorySegment.class));
      GET_LAST_ERROR =
          NativeMemory.upcall(
              lastError, FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    } catch (ReflectiveOperationException unexpected) {
      throw new ExceptionInInitializerError(unexpected);
    }
  }

  /** Live trees and streams by the handle id their structs' {@code private_data} holds. */
  private static final ConcurrentHashMap<Long, Object> HANDLES = new ConcurrentHashMap<>();

  private static final AtomicLong NEXT_HANDLE = new AtomicLong();

  /** The bytes of live export blocks: structs, pointer arrays, strings, and error texts. */
  private static final AtomicLong BLOCK_BYTES = new AtomicLong();

  /** Callbacks that failed or met an unknown handle; logged once. */
  private static final AtomicLong CALLBACK_FAILURES = new AtomicLong();

  private static final AtomicBoolean FAILURE_LOGGED = new AtomicBoolean();

  private ArrowCData() {}

  /**
   * A bounded view of the consumer-allocated {@code ArrowArrayStream} at {@code address}.
   *
   * @throws IllegalArgumentException for address zero
   */
  public static MemorySegment streamStruct(long address) {
    return NativeMemory.foreign(address, STREAM_BYTES);
  }

  /**
   * Fills the consumer-allocated {@code target}, a view of at least {@link #STREAM_BYTES} bytes,
   * with a stream over {@code stream}. From here on the consumer owns the stream: its release, on
   * any thread, runs {@link Stream#release()}. Nothing is written when this throws.
   */
  public static void exportStream(Stream stream, MemorySegment target) {
    if (target.byteSize() < STREAM_BYTES) {
      throw new IllegalArgumentException("an ArrowArrayStream needs " + STREAM_BYTES + " bytes");
    }
    long handle = NEXT_HANDLE.incrementAndGet();
    HANDLES.put(handle, new StreamState(stream));
    target.asSlice(0, STREAM_BYTES).fill((byte) 0);
    target.set(ValueLayout.ADDRESS, STREAM_GET_SCHEMA, GET_SCHEMA);
    target.set(ValueLayout.ADDRESS, STREAM_GET_NEXT, GET_NEXT);
    target.set(ValueLayout.ADDRESS, STREAM_GET_LAST_ERROR, GET_LAST_ERROR);
    target.set(LONG, STREAM_PRIVATE, handle);
    target.set(ValueLayout.ADDRESS, STREAM_RELEASE, RELEASE_STREAM);
  }

  /** The bytes of an {@code ArrowSchema} struct. */
  public static long schemaBytes() {
    return SCHEMA_BYTES;
  }

  /**
   * Fills the consumer-allocated {@code ArrowSchema} at {@code address} with {@code schema}; the
   * consumer releases it.
   *
   * @throws IllegalArgumentException for address zero
   */
  public static void exportSchema(Schema schema, long address) {
    writeSchema(schema, NativeMemory.foreign(address, SCHEMA_BYTES));
  }

  /**
   * Fills the consumer-allocated {@code ArrowArray} {@code target} with {@code batch}'s array; the
   * consumer releases it. Streams export their arrays through {@code get_next}; this entry is for
   * tests of the struct protocol. On failure {@code target} has no release and {@code batch}'s
   * callback has run.
   */
  static void exportArray(Batch batch, MemorySegment target) {
    writeArray(batch, target.asSlice(0, ARRAY_BYTES));
  }

  /** The bytes of export blocks not yet released; for leak checks. */
  public static long liveBlockBytes() {
    return BLOCK_BYTES.get();
  }

  /** The live exported trees and streams; for leak checks. */
  public static int liveHandles() {
    return HANDLES.size();
  }

  /** The callbacks that failed since the process started; never reset. */
  public static long callbackFailures() {
    return CALLBACK_FAILURES.get();
  }

  // ---- stream callbacks ----

  /** One exported stream's producer and its last error text. */
  private static final class StreamState {

    private final Stream stream;

    /** The NUL-terminated text {@code get_last_error} returns until the next call; or null. */
    private Tree lastError;

    StreamState(Stream stream) {
      this.stream = stream;
    }

    synchronized void setError(String message) {
      clearError();
      byte[] text = (message == null ? "" : message).getBytes(StandardCharsets.UTF_8);
      Tree tree = Tree.allocate(text.length + 1L, () -> {});
      MemorySegment.copy(text, 0, tree.segment, ValueLayout.JAVA_BYTE, 0, text.length);
      lastError = tree;
    }

    synchronized void clearError() {
      if (lastError != null) {
        lastError.free();
        lastError = null;
      }
    }

    synchronized MemorySegment error() {
      return lastError == null ? MemorySegment.NULL : lastError.segment;
    }
  }

  private static StreamState stream(MemorySegment pointer) {
    MemorySegment struct = NativeMemory.foreign(pointer, STREAM_BYTES);
    Object state = HANDLES.get(struct.get(LONG, STREAM_PRIVATE));
    if (state instanceof StreamState stream) {
      return stream;
    }
    throw new IllegalStateException("the stream was released or is not an exported stream");
  }

  private static int getSchema(MemorySegment streamPointer, MemorySegment out) {
    StreamState state;
    try {
      state = stream(streamPointer);
    } catch (Throwable failure) {
      recordFailure(failure);
      return EINVAL;
    }
    try {
      state.clearError();
      writeSchema(state.stream.schema(), NativeMemory.foreign(out, SCHEMA_BYTES));
      return 0;
    } catch (Throwable failure) {
      return failed(state, failure);
    }
  }

  private static int getNext(MemorySegment streamPointer, MemorySegment out) {
    StreamState state;
    try {
      state = stream(streamPointer);
    } catch (Throwable failure) {
      recordFailure(failure);
      return EINVAL;
    }
    try {
      state.clearError();
      MemorySegment array = NativeMemory.foreign(out, ARRAY_BYTES);
      Batch batch = state.stream.next();
      if (batch == null) {
        // The end of the stream: a released array.
        array.fill((byte) 0);
        return 0;
      }
      writeArray(batch, array);
      return 0;
    } catch (Throwable failure) {
      return failed(state, failure);
    }
  }

  private static int failed(StreamState state, Throwable failure) {
    if (failure instanceof VirtualMachineError && !(failure instanceof OutOfMemoryError)) {
      recordFailure(failure);
    }
    try {
      state.setError(failure.getMessage() == null ? failure.toString() : failure.getMessage());
    } catch (Throwable unrecorded) {
      recordFailure(unrecorded);
    }
    return failure instanceof OutOfMemoryError ? ENOMEM : EIO;
  }

  private static MemorySegment getLastError(MemorySegment streamPointer) {
    try {
      return stream(streamPointer).error();
    } catch (Throwable failure) {
      recordFailure(failure);
      return MemorySegment.NULL;
    }
  }

  private static void releaseStream(MemorySegment streamPointer) {
    try {
      MemorySegment struct = NativeMemory.foreign(streamPointer, STREAM_BYTES);
      if (struct.get(ValueLayout.ADDRESS, STREAM_RELEASE).equals(MemorySegment.NULL)) {
        return;
      }
      Object state = HANDLES.remove(struct.get(LONG, STREAM_PRIVATE));
      struct.set(ValueLayout.ADDRESS, STREAM_RELEASE, MemorySegment.NULL);
      if (state instanceof StreamState stream) {
        stream.clearError();
        stream.stream.release();
      } else {
        recordFailure(new IllegalStateException("released an unknown stream"));
      }
    } catch (Throwable failure) {
      recordFailure(failure);
    }
  }

  // ---- trees: one block and a struct count per exported schema or array ----

  /** One native block and the structs of one exported tree that are not released yet. */
  private static final class Tree {

    private final NativeMemory.Block block;
    private final MemorySegment segment;
    private final AtomicInteger liveStructs = new AtomicInteger();
    private final Runnable released;
    private final AtomicBoolean freed = new AtomicBoolean();

    private Tree(NativeMemory.Block block, MemorySegment segment, Runnable released) {
      this.block = block;
      this.segment = segment;
      this.released = released;
    }

    /** A zeroed block of {@code bytes}, accounted until {@link #free()}. */
    static Tree allocate(long bytes, Runnable released) {
      NativeMemory.Block block = NativeMemory.allocate(Math.max(8, bytes));
      MemorySegment segment = block.segment(0, block.capacity(), Arena.global());
      segment.fill((byte) 0);
      BLOCK_BYTES.addAndGet(block.capacity());
      return new Tree(block, segment, released);
    }

    /** The absolute address of byte {@code offset} of the block, for a pointer field. */
    long address(long offset) {
      return block.addressOf(offset);
    }

    void free() {
      if (freed.compareAndSet(false, true)) {
        BLOCK_BYTES.addAndGet(-block.capacity());
        block.release();
      }
    }

    /** One struct of the tree was released; the last frees the block and runs the callback. */
    void structReleased(long handle) {
      if (liveStructs.decrementAndGet() != 0) {
        return;
      }
      HANDLES.remove(handle);
      try {
        free();
      } finally {
        released.run();
      }
    }
  }

  /** Bump layout of a tree's block, computed before any byte is written. */
  private static final class Layout {
    long bytes;

    long take(long size) {
      long at = bytes;
      bytes = (bytes + size + 7) & ~7L;
      return at;
    }
  }

  // ---- schema ----

  private static void writeSchema(Schema root, MemorySegment out) {
    // The consumer's struct may hold anything; every field this class does not set must be zero.
    out.fill((byte) 0);
    Layout layout = new Layout();
    measureSchema(root, layout, true);
    Tree tree = Tree.allocate(layout.bytes, () -> {});
    long handle = NEXT_HANDLE.incrementAndGet();
    try {
      tree.liveStructs.set(countSchema(root));
      HANDLES.put(handle, tree);
      long[] next = {0};
      fillSchema(root, out, tree, next, handle);
    } catch (Throwable failure) {
      HANDLES.remove(handle);
      tree.free();
      out.set(ValueLayout.ADDRESS, SCHEMA_RELEASE, MemorySegment.NULL);
      throw failure;
    }
  }

  private static int countSchema(Schema node) {
    int count = 1;
    for (Schema child : node.children()) {
      count += countSchema(child);
    }
    return count;
  }

  private static void measureSchema(Schema node, Layout layout, boolean root) {
    if (!root) {
      layout.take(SCHEMA_BYTES);
    }
    layout.take(8L * node.children().size());
    layout.take(utf8Length(node.format()) + 1L);
    layout.take(utf8Length(node.name()) + 1L);
    if (!node.metadata().isEmpty()) {
      layout.take(metadataBytes(node.metadata()));
    }
    for (Schema child : node.children()) {
      measureSchema(child, layout, false);
    }
  }

  /**
   * Writes {@code node} into {@code struct} and its children after it, in the same order {@link
   * #measureSchema} took their space; {@code next[0]} is the next free offset of the block.
   */
  private static void fillSchema(
      Schema node, MemorySegment struct, Tree tree, long[] next, long handle) {
    int childCount = node.children().size();
    long childPointers = next[0];
    next[0] = align8(next[0] + 8L * childCount);
    long format = writeString(tree, next, node.format());
    long name = writeString(tree, next, node.name());
    long metadata = 0;
    if (!node.metadata().isEmpty()) {
      metadata = next[0];
      long size = writeMetadata(tree.segment, metadata, node.metadata());
      next[0] = align8(next[0] + size);
    }
    struct.set(LONG, SCHEMA_FORMAT, tree.address(format));
    struct.set(LONG, SCHEMA_NAME, tree.address(name));
    struct.set(LONG, SCHEMA_METADATA, metadata == 0 ? 0 : tree.address(metadata));
    struct.set(LONG, SCHEMA_FLAGS, node.nullable() ? FLAG_NULLABLE : 0);
    struct.set(LONG, SCHEMA_CHILD_COUNT, childCount);
    struct.set(LONG, SCHEMA_CHILDREN, childCount == 0 ? 0 : tree.address(childPointers));
    struct.set(LONG, SCHEMA_PRIVATE, handle);
    for (int c = 0; c < childCount; c++) {
      long child = next[0];
      next[0] = align8(next[0] + SCHEMA_BYTES);
      tree.segment.set(LONG, childPointers + 8L * c, tree.address(child));
      fillSchema(
          node.children().get(c), tree.segment.asSlice(child, SCHEMA_BYTES), tree, next, handle);
    }
    // Set last, so a struct is released only once it is complete.
    struct.set(ValueLayout.ADDRESS, SCHEMA_RELEASE, RELEASE_SCHEMA);
  }

  private static void releaseSchema(MemorySegment pointer) {
    try {
      releaseStruct(
          NativeMemory.foreign(pointer, SCHEMA_BYTES),
          SCHEMA_BYTES,
          SCHEMA_CHILD_COUNT,
          SCHEMA_CHILDREN,
          SCHEMA_RELEASE,
          SCHEMA_PRIVATE);
    } catch (Throwable failure) {
      recordFailure(failure);
    }
  }

  // ---- array ----

  private static void writeArray(Batch batch, MemorySegment out) {
    out.fill((byte) 0);
    Layout layout = new Layout();
    measureArray(batch.array(), layout, true);
    Tree tree;
    try {
      tree = Tree.allocate(layout.bytes, batch.released());
    } catch (Throwable failure) {
      batch.released().run();
      throw failure;
    }
    long handle = NEXT_HANDLE.incrementAndGet();
    try {
      tree.liveStructs.set(countArray(batch.array()));
      long[] next = {0};
      fillArray(batch.array(), out, tree, next, handle);
      HANDLES.put(handle, tree);
    } catch (Throwable failure) {
      HANDLES.remove(handle);
      out.set(ValueLayout.ADDRESS, ARRAY_RELEASE, MemorySegment.NULL);
      try {
        tree.free();
      } finally {
        batch.released().run();
      }
      throw failure;
    }
  }

  private static int countArray(Array node) {
    int count = 1;
    for (Array child : node.children()) {
      count += countArray(child);
    }
    return count;
  }

  private static void measureArray(Array node, Layout layout, boolean root) {
    if (!root) {
      layout.take(ARRAY_BYTES);
    }
    layout.take(8L * node.buffers().size());
    layout.take(8L * node.children().size());
    for (Array child : node.children()) {
      measureArray(child, layout, false);
    }
  }

  private static void fillArray(
      Array node, MemorySegment struct, Tree tree, long[] next, long handle) {
    int bufferCount = node.buffers().size();
    int childCount = node.children().size();
    long bufferPointers = next[0];
    next[0] = align8(next[0] + 8L * bufferCount);
    long childPointers = next[0];
    next[0] = align8(next[0] + 8L * childCount);
    for (int b = 0; b < bufferCount; b++) {
      Buffer buffer = node.buffers().get(b);
      long pointer =
          buffer.retain() == null
              ? 0
              : buffer.retain().exportAddress(buffer.offset(), buffer.length());
      tree.segment.set(LONG, bufferPointers + 8L * b, pointer);
    }
    struct.set(LONG, ARRAY_LENGTH, node.length());
    struct.set(LONG, ARRAY_NULL_COUNT, node.nullCount());
    struct.set(LONG, ARRAY_BUFFER_COUNT, bufferCount);
    struct.set(LONG, ARRAY_CHILD_COUNT, childCount);
    struct.set(LONG, ARRAY_BUFFERS, bufferCount == 0 ? 0 : tree.address(bufferPointers));
    struct.set(LONG, ARRAY_CHILDREN, childCount == 0 ? 0 : tree.address(childPointers));
    struct.set(LONG, ARRAY_PRIVATE, handle);
    for (int c = 0; c < childCount; c++) {
      long child = next[0];
      next[0] = align8(next[0] + ARRAY_BYTES);
      tree.segment.set(LONG, childPointers + 8L * c, tree.address(child));
      fillArray(
          node.children().get(c), tree.segment.asSlice(child, ARRAY_BYTES), tree, next, handle);
    }
    struct.set(ValueLayout.ADDRESS, ARRAY_RELEASE, RELEASE_ARRAY);
  }

  private static void releaseArray(MemorySegment pointer) {
    try {
      releaseStruct(
          NativeMemory.foreign(pointer, ARRAY_BYTES),
          ARRAY_BYTES,
          ARRAY_CHILD_COUNT,
          ARRAY_CHILDREN,
          ARRAY_RELEASE,
          ARRAY_PRIVATE);
    } catch (Throwable failure) {
      recordFailure(failure);
    }
  }

  // ---- shared release ----

  /**
   * Releases {@code struct}: its children still in place first, then itself; the struct's {@code
   * release} is cleared and its tree counts it once.
   */
  private static void releaseStruct(
      MemorySegment struct,
      long structBytes,
      long childCountField,
      long childrenField,
      long releaseField,
      long privateField) {
    if (struct.get(ValueLayout.ADDRESS, releaseField).equals(MemorySegment.NULL)) {
      return;
    }
    long handle = struct.get(LONG, privateField);
    Object found = HANDLES.get(handle);
    if (!(found instanceof Tree tree)) {
      struct.set(ValueLayout.ADDRESS, releaseField, MemorySegment.NULL);
      throw new IllegalStateException("released a struct of an unknown export");
    }
    long childCount = struct.get(LONG, childCountField);
    if (childCount > 0) {
      MemorySegment pointers =
          NativeMemory.foreign(struct.get(LONG, childrenField), 8L * childCount);
      for (long c = 0; c < childCount; c++) {
        long child = pointers.get(LONG, 8L * c);
        if (child != 0) {
          releaseStruct(
              NativeMemory.foreign(child, structBytes),
              structBytes,
              childCountField,
              childrenField,
              releaseField,
              privateField);
        }
      }
    }
    struct.set(ValueLayout.ADDRESS, releaseField, MemorySegment.NULL);
    tree.structReleased(handle);
  }

  // ---- strings and metadata ----

  private static long writeString(Tree tree, long[] next, String text) {
    long at = next[0];
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    MemorySegment.copy(bytes, 0, tree.segment, ValueLayout.JAVA_BYTE, at, bytes.length);
    // The block is zeroed, so the terminator is already there.
    next[0] = align8(at + bytes.length + 1L);
    return at;
  }

  private static long utf8Length(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }

  /** The C Data metadata encoding: an int32 count, then int32-length-prefixed keys and values. */
  private static long metadataBytes(Map<String, String> metadata) {
    long bytes = 4;
    for (Map.Entry<String, String> entry : metadata.entrySet()) {
      bytes += 8 + utf8Length(entry.getKey()) + utf8Length(entry.getValue());
    }
    return bytes;
  }

  private static long writeMetadata(MemorySegment block, long at, Map<String, String> metadata) {
    long position = at;
    block.set(NATIVE_INT, position, metadata.size());
    position += 4;
    for (Map.Entry<String, String> entry : new TreeMap<>(metadata).entrySet()) {
      position = writePrefixed(block, position, entry.getKey());
      position = writePrefixed(block, position, entry.getValue());
    }
    return position - at;
  }

  private static long writePrefixed(MemorySegment block, long at, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    block.set(NATIVE_INT, at, bytes.length);
    MemorySegment.copy(bytes, 0, block, ValueLayout.JAVA_BYTE, at + 4, bytes.length);
    return at + 4 + bytes.length;
  }

  private static long align8(long offset) {
    return (offset + 7) & ~7L;
  }

  private static void recordFailure(Throwable failure) {
    CALLBACK_FAILURES.incrementAndGet();
    if (FAILURE_LOGGED.compareAndSet(false, true)) {
      try {
        LOGGER.log(System.Logger.Level.WARNING, "an Arrow C Data callback failed", failure);
      } catch (Throwable ignored) {
        // Logging must not unwind into native code either.
      }
    }
  }
}
