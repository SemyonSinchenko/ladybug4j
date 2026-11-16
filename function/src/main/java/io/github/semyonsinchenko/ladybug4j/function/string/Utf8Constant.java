package io.github.semyonsinchenko.ladybug4j.function.string;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;

/**
 * One immutable UTF-8 literal encoding suitable for a typed generated-code constant slot.
 *
 * <p>The bytes are held off-heap (change 132), so the string kernels that compare column values
 * with a literal see one segment implementation at each call site, never a heap segment beside the
 * native column data; a mixed site profiles bimorphic and deoptimizes. The literal is plan-sized,
 * not data-sized, and its arena is released by the garbage collector with the plan.
 */
public final class Utf8Constant {
  private final byte[] bytes;
  private final MemorySegment segment;
  private final StringEncodingFact encodingFact;
  private final long nativeHash;

  Utf8Constant(String literal) {
    bytes = literal.getBytes(StandardCharsets.UTF_8);
    MemorySegment mutable = Arena.ofAuto().allocate(bytes.length);
    MemorySegment.copy(MemorySegment.ofArray(bytes), 0, mutable, 0, bytes.length);
    encodingFact = AsciiVectorKernels.confirmEncoding(mutable, 0, bytes.length);
    nativeHash = StringKernels.hash(mutable, 0, bytes.length, null);
    segment = mutable.asReadOnly();
  }

  public int length() {
    return bytes.length;
  }

  public StringEncodingFact encodingFact() {
    return encodingFact;
  }

  public long nativeHash() {
    return nativeHash;
  }

  public MemorySegment bytes() {
    return segment;
  }

  public byte[] copyBytes() {
    return bytes.clone();
  }
}
