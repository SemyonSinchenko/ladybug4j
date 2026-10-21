package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.memory.*;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;

class ByteStringViewAndConstantTest {
  @Test
  void retainedInteriorAndEmptyViewsStayBoundedAndCloseDeterministically() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("views", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1024, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 16, MemoryPurpose.DATA, governor, scope);
      try (BufferLease authority = owner.lease()) {
        MemorySegment bytes = authority.segment();
        MemorySegment.copy(
            MemorySegment.ofArray("xxhelloyy".getBytes(StandardCharsets.UTF_8)), 0, bytes, 0, 9);
        ByteStringView view = ByteStringView.retain(authority, 2, 5, StringEncodingFact.ASCII);
        ByteStringView empty = ByteStringView.retain(authority, 9, 0, StringEncodingFact.ASCII);
        assertEquals(
            "hello",
            new String(view.bytes().toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8));
        assertEquals(0, empty.bytes().byteSize());
        authority.close();
        assertEquals(5, view.bytes().byteSize());
        view.close();
        assertThrows(IllegalStateException.class, view::bytes);
        empty.close();
      }
      owner.close();
    }
  }

  @Test
  void constantsAreInternedAndHashesMatchCapturedNativeOracle() {
    Utf8Constant ascii = Utf8ConstantPool.encode("a");
    assertSame(ascii, Utf8ConstantPool.encode("a"));
    assertEquals(0x644e1443522bb8d4L, ascii.nativeHash());
    assertEquals(0xdc2cf837ca89d8edL, Utf8ConstantPool.encode("é").nativeHash());
    assertEquals(0L, Utf8ConstantPool.encode("").nativeHash());
    assertEquals(StringEncodingFact.ASCII, ascii.encodingFact());
    assertEquals(
        StringEncodingFact.VALID_UTF8_NON_ASCII, Utf8ConstantPool.encode("é").encodingFact());
    byte[] copy = ascii.copyBytes();
    copy[0] = 'z';
    assertArrayEquals(new byte[] {'a'}, ascii.copyBytes());
  }

  @Test
  void unknownNeverPermitsAsciiFastPathAndHighBitTailIsDetected() {
    int lanes = AsciiVectorKernels.SPECIES.length();
    byte[] bytes = new byte[lanes + 3];
    java.util.Arrays.fill(bytes, (byte) 'a');
    assertEquals(
        StringEncodingFact.ASCII,
        AsciiVectorKernels.confirmEncoding(MemorySegment.ofArray(bytes), 0, bytes.length));
    bytes[bytes.length - 1] = (byte) 0x80;
    assertEquals(
        StringEncodingFact.VALID_UTF8_NON_ASCII,
        AsciiVectorKernels.confirmEncoding(MemorySegment.ofArray(bytes), 0, bytes.length));
    assertFalse(StringEncodingFact.UNKNOWN.permitsAsciiFastPath());
  }

  @Test
  void nullOperandsReadNoBytesEvenWhenViewIsAbsent() {
    assertEquals(0, StringKernels.byteLength(true, null));
    assertNull(StringKernels.equals(true, null, false, null));
    assertNull(StringKernels.notEquals(false, null, true, null));
    assertNull(StringKernels.contains(true, null, false, null));
  }
}
