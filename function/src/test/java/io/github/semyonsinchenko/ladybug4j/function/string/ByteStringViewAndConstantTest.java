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
    try (Utf8ConstantPool pool = new Utf8ConstantPool()) {
      Utf8Constant ascii = pool.encode("a");
      assertSame(ascii, pool.encode("a"));
      assertEquals(0x644e1443522bb8d4L, ascii.nativeHash());
      assertEquals(0xdc2cf837ca89d8edL, pool.encode("é").nativeHash());
      assertEquals(0L, pool.encode("").nativeHash());
      assertSame(ascii.bytes(), ascii.bytes());
      assertEquals(StringEncodingFact.ASCII, ascii.encodingFact());
      assertEquals(StringEncodingFact.VALID_UTF8_NON_ASCII, pool.encode("é").encodingFact());
      byte[] copy = ascii.copyBytes();
      copy[0] = 'z';
      assertArrayEquals(new byte[] {'a'}, ascii.copyBytes());
    }
  }

  @Test
  void closedConstantPoolRejectsFurtherEncoding() {
    Utf8ConstantPool pool = new Utf8ConstantPool();
    pool.encode("a");
    pool.close();
    assertThrows(IllegalStateException.class, () -> pool.encode("a"));
  }

  @Test
  void nonNullByteLengthAndNotEqualsMatchNativeByteOracleCases() {
    byte[] bytes = "asciicafé".getBytes(StandardCharsets.UTF_8);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
        MemoryScope scope = MemoryScope.create("native-string-scalars", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1024, new MemoryMetrics());
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, bytes.length, MemoryPurpose.DATA, governor, scope);
      try (BufferLease authority = owner.lease()) {
        MemorySegment.copy(MemorySegment.ofArray(bytes), 0, authority.segment(), 0, bytes.length);
        try (ByteStringView empty =
                ByteStringView.retain(authority, 0, 0, StringEncodingFact.ASCII);
            ByteStringView ascii =
                ByteStringView.retain(authority, 0, 5, StringEncodingFact.ASCII);
            ByteStringView sameAscii =
                ByteStringView.retain(authority, 0, 5, StringEncodingFact.ASCII);
            ByteStringView cafe =
                ByteStringView.retain(
                    authority, 5, bytes.length - 5, StringEncodingFact.VALID_UTF8_NON_ASCII)) {
          assertEquals(0, StringKernels.byteLength(empty));
          assertEquals(5, StringKernels.byteLength(ascii));
          assertEquals(5, StringKernels.byteLength(cafe), "native length counts UTF-8 bytes");
          assertFalse(StringKernels.notEquals(ascii, sameAscii));
          assertTrue(StringKernels.notEquals(ascii, cafe));
          assertFalse(StringKernels.notEquals(false, ascii, false, sameAscii));
          assertTrue(StringKernels.notEquals(false, ascii, false, cafe));
        }
      }
      owner.close();
    }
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
