package io.github.semyonsinchenko.ladybug4j.function.string;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;

/** One immutable UTF-8 literal encoding suitable for a typed generated-code constant slot. */
public final class Utf8Constant {
  private final byte[] bytes;
  private final MemorySegment segment;
  private final StringEncodingFact encodingFact;
  private final long nativeHash;

  Utf8Constant(String literal) {
    bytes = literal.getBytes(StandardCharsets.UTF_8);
    MemorySegment mutable = MemorySegment.ofArray(bytes);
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
