package io.github.semyonsinchenko.ladybug4j.function.string;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;

/** One immutable UTF-8 literal encoding suitable for a typed generated-code constant slot. */
public final class Utf8Constant {
  private final byte[] bytes;
  private final StringEncodingFact encodingFact;
  private final long nativeHash;

  Utf8Constant(String literal) {
    bytes = literal.getBytes(StandardCharsets.UTF_8);
    MemorySegment segment = MemorySegment.ofArray(bytes);
    encodingFact = AsciiVectorKernels.confirmEncoding(segment, 0, bytes.length);
    nativeHash = StringKernels.hash(segment, 0, bytes.length, null);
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
    return MemorySegment.ofArray(bytes).asReadOnly();
  }

  public byte[] copyBytes() {
    return bytes.clone();
  }
}
