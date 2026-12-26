package io.github.semyonsinchenko.ladybug4j.common.testing;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.ForeignAllocation;

/**
 * Arrow Java buffers over engine memory, for tests that check the engine's layouts with Arrow Java:
 * a range of a publication retain's buffer wrapped as a foreign allocation that Arrow accounts and
 * reference-counts but never frees. The test keeps the retain open until every view is released.
 */
public final class ArrowForeignViews {

  private ArrowForeignViews() {}

  /**
   * A view of {@code [offset, offset + length)} of {@code retain}'s buffer; {@code onRelease} runs
   * once when the view's last Arrow reference drops, and never if this method throws.
   *
   * @throws IndexOutOfBoundsException if the range is not inside the buffer
   * @throws IllegalStateException if the retain has closed
   */
  public static ArrowBuf view(
      PublicationRetain retain,
      BufferAllocator allocator,
      long offset,
      long length,
      Runnable onRelease) {
    if (allocator == null || onRelease == null) {
      throw new IllegalArgumentException("allocator and onRelease are required");
    }
    long capacity = retain.buffer().capacity();
    if (offset < 0 || length < 0 || offset > capacity - length) {
      throw new IndexOutOfBoundsException(
          "view [" + offset + ", +" + length + ") out of bounds for " + capacity + " bytes");
    }
    // Fails for a closed retain.
    retain.readBytes(offset, new byte[0]);
    long start = capacity == 0 ? 0 : retain.addressForDiagnostics() + offset;
    View view = new View(length, start, onRelease);
    ArrowBuf wrapped = allocator.wrapForeignAllocation(view);
    view.published = true;
    return wrapped;
  }

  /**
   * A view of exactly {@code member}'s range through {@code retain}, a publication retain of the
   * member's group owner.
   *
   * @throws IllegalArgumentException if {@code retain} belongs to another allocation
   */
  public static ArrowBuf view(
      MemoryOwner.Member member,
      PublicationRetain retain,
      BufferAllocator allocator,
      Runnable onRelease) {
    if (retain.allocationId() != member.owner().allocationId()) {
      throw new IllegalArgumentException(
          "publication retain of allocation "
              + retain.allocationId()
              + " is not a retain on group allocation "
              + member.owner().allocationId());
    }
    return view(retain, allocator, member.offset(), member.bytes(), onRelease);
  }

  /** A borrowed range whose release only signals its owner. */
  private static final class View extends ForeignAllocation {

    private final Runnable onRelease;
    private volatile boolean published;

    View(long size, long start, Runnable onRelease) {
      super(size, start);
      this.onRelease = onRelease;
    }

    @Override
    protected void release0() {
      if (published) {
        onRelease.run();
      }
    }
  }
}
