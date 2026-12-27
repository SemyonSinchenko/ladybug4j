package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * The recursive publication boundary of a canonical vector tree: {@link #retain} retains every
 * buffer of every node through the sanctioned {@link PublicationRetain} channel, without copying,
 * and describes them in Arrow schema preorder (a parent before its children, children in order)
 * with each node's buffers in Arrow C Data order:
 *
 * <ul>
 *   <li>fixed width and Boolean: validity, values (Booleans bit-packed);
 *   <li>UTF-8: validity, int32 offsets, data;
 *   <li>internal ID: validity, table IDs, ID offsets (two uint64 arrays; the consumer maps them);
 *   <li>list: validity, int32 offsets; fixed-size list and struct: validity;
 *   <li>dense union: int8 type IDs, int32 offsets, with no validity slot: engine nullness stays an
 *       execution detail, and a null row references a null member-zero value;
 * </ul>
 *
 * <p>Before any retain, the whole tree is validated as a read view: list offsets nonnegative,
 * monotonic and inside their child's published rows, every union row naming a declared member at an
 * offset inside it, and every non-null union row increasing within its member. A malformed tree
 * fails deterministically with nothing retained. A validity slot of a non-nullable node has no
 * retain. Every range is bounded by the node's published row count: validity and Boolean bits,
 * {@code (count + 1)} offsets, and UTF-8 data up to the terminal offset. Only canonical storage
 * publishes: every node must start at base zero, so a slice or selection must have been gathered
 * into result storage first; export never repairs one. Validity tails above each nullable node's
 * count are cleared before the retains.
 *
 * <p>Ownership: on any failure every retain taken so far closes and the failure propagates, so no
 * partial publication escapes. On success the instance owns every retain until {@link #close()} or
 * until {@link #transferRetains()} hands them to a consumer that closes each exactly once.
 *
 * <p>Lifetime: a publication-boundary object ({@code BATCH_LOCAL}); it allocates metadata
 * proportional to the schema, never to rows.
 */
public final class NestedPublication implements AutoCloseable {

  /** One published node: its layout, row count, null count, and buffer slots. */
  public record Node(VectorLayout layout, long length, long nullCount, List<Buffer> buffers) {}

  /**
   * One published buffer slot: a retain (null for an absent validity buffer) and the bounded byte
   * range {@code [offset, offset + length)} of its retained allocation.
   */
  public record Buffer(PublicationRetain retain, long offset, long length) {}

  private final List<Node> nodes;
  private boolean closed;
  private boolean transferred;

  private NestedPublication(List<Node> nodes) {
    this.nodes = nodes;
  }

  /**
   * Retains the whole tree of {@code root} for publication. Fails before any retain when a node is
   * not at base zero or a range exceeds its storage, and closes every retain taken when a later
   * retain fails.
   */
  public static NestedPublication retain(ValueVector root) {
    List<ValueVector> order = new ArrayList<>();
    preorder(root, order);
    for (ValueVector vector : order) {
      if (vector.base() != 0) {
        throw new IllegalArgumentException(
            "publication needs canonical storage at base zero; gather slices into result storage"
                + " first");
      }
    }
    // Every list offset and union row of the published windows is validated against the child
    // ranges before the first retain: export never hands a consumer an out-of-range offset.
    root.view();
    root.clearPublicationTails();
    List<Node> nodes = new ArrayList<>(order.size());
    List<PublicationRetain> taken = new ArrayList<>();
    try {
      for (ValueVector vector : order) {
        nodes.add(node(vector, taken));
      }
    } catch (RuntimeException | Error failure) {
      for (int i = taken.size() - 1; i >= 0; i--) {
        try {
          taken.get(i).close();
        } catch (RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
      }
      throw failure;
    }
    return new NestedPublication(List.copyOf(nodes));
  }

  private static void preorder(ValueVector vector, List<ValueVector> order) {
    order.add(vector);
    for (int i = 0; i < vector.childCount(); i++) {
      preorder(vector.child(i), order);
    }
  }

  private static Node node(ValueVector vector, List<PublicationRetain> taken) {
    VectorLayout layout = vector.layout();
    long count = vector.count();
    long bitBytes = (count + 7) >>> 3;
    List<Buffer> buffers = new ArrayList<>(3);
    long nullCount = 0;
    if (layout.form() != VectorLayout.Form.DENSE_UNION) {
      if (layout.nullable()) {
        MemorySegment validity = vector.validitySegment();
        nullCount = count - Validity.countSetBits(validity, 0, count);
        buffers.add(buffer(vector.validityBufferForPublication(), bitBytes, taken));
      } else {
        buffers.add(new Buffer(null, 0, 0));
      }
    }
    switch (layout.form()) {
      case FIXED_WIDTH ->
          buffers.add(
              buffer(
                  vector.valueBufferForPublication(),
                  MemorySizes.checkedMultiply(count, layout.byteWidth()),
                  taken));
      case BOOLEAN -> buffers.add(buffer(vector.valueBufferForPublication(), bitBytes, taken));
      case UTF8 -> {
        long terminal =
            count == 0
                ? 0
                : vector.offsetData().get(NativeLayouts.LE_INT, count << 2) & 0xFFFFFFFFL;
        buffers.add(buffer(vector.offsetBufferForPublication(), (count + 1) << 2, taken));
        buffers.add(buffer(vector.valueBufferForPublication(), terminal, taken));
      }
      case INTERNAL_ID -> {
        buffers.add(buffer(vector.tableIdBufferForPublication(), count << 3, taken));
        buffers.add(buffer(vector.idOffsetBufferForPublication(), count << 3, taken));
      }
      case LIST ->
          buffers.add(buffer(vector.offsetBufferForPublication(), (count + 1) << 2, taken));
      case FIXED_LIST, STRUCT -> {}
      case DENSE_UNION -> {
        buffers.add(buffer(vector.valueBufferForPublication(), count, taken));
        buffers.add(buffer(vector.offsetBufferForPublication(), count << 2, taken));
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
    return new Node(layout, count, nullCount, List.copyOf(buffers));
  }

  private static Buffer buffer(
      MemoryOwner.Member member, long length, List<PublicationRetain> taken) {
    if (length > member.bytes()) {
      throw new IllegalStateException(
          "published range of " + length + " bytes exceeds its buffer of " + member.bytes());
    }
    PublicationRetain retain = member.owner().retainForPublication();
    taken.add(retain);
    return new Buffer(retain, member.offset(), length);
  }

  /** The published nodes in Arrow schema preorder. */
  public List<Node> nodes() {
    ensureOwned();
    return nodes;
  }

  /**
   * Hands every retain to the caller, who closes each exactly once; {@link #close()} then releases
   * nothing.
   */
  public List<PublicationRetain> transferRetains() {
    ensureOwned();
    transferred = true;
    List<PublicationRetain> retains = new ArrayList<>();
    for (Node node : nodes) {
      for (Buffer buffer : node.buffers()) {
        if (buffer.retain() != null) {
          retains.add(buffer.retain());
        }
      }
    }
    return retains;
  }

  /** Releases every retain still owned, exactly once; idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    if (transferred) {
      return;
    }
    RuntimeException failure = null;
    for (Node node : nodes) {
      for (Buffer buffer : node.buffers()) {
        if (buffer.retain() == null) {
          continue;
        }
        try {
          buffer.retain().close();
        } catch (RuntimeException closeFailure) {
          if (failure == null) {
            failure = closeFailure;
          } else {
            failure.addSuppressed(closeFailure);
          }
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private void ensureOwned() {
    if (closed || transferred) {
      throw new IllegalStateException("nested publication is closed or transferred");
    }
  }
}
