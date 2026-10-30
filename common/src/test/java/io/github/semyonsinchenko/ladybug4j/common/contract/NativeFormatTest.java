package io.github.semyonsinchenko.ladybug4j.common.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.ByteOrderKind;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CodecSupport;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexKeyType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.MaskPolarity;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Pins the native format table against Ladybug {@code v0.21.1} (citations in {@code
 * fixtures/native-v47/provenance/contract-format-and-limits-native-facts.md}) and the codec support
 * assignment against the archived changes.
 */
class NativeFormatTest {

  private static final Path CHANGES = Path.of("../openspec/changes");

  @Test
  void formatConstantsMatchTheTag() {
    assertEquals("v0.21.1", NativeFormat.NATIVE_TAG);
    assertEquals(47L, NativeFormat.STORAGE_VERSION);
    assertEquals(2, NativeFormat.HEADER_FORMAT_VERSION);
    assertEquals("LBUG", NativeFormat.MAGIC);
    assertEquals(1 << 12, NativeFormat.PAGE_SIZE);
    assertEquals(1 << 17, NativeFormat.NODE_GROUP_SIZE);
    assertEquals(
        Math.min(2048, NativeFormat.NODE_GROUP_SIZE), NativeFormat.CHUNKED_NODE_GROUP_CAPACITY);
    assertEquals(0xFFFFFFFF, NativeFormat.INVALID_PAGE_IDX);
    assertEquals(0xFFFFFFFFFFFFFFFFL, NativeFormat.INVALID_ID);
  }

  @Test
  void platformByteOrderAndPolarity() {
    assertEquals("Linux", NativeFormat.OPERATING_SYSTEM);
    assertEquals("x86_64", NativeFormat.ARCHITECTURE);
    assertEquals(8, NativeFormat.POINTER_BYTES);
    assertEquals(ByteOrderKind.LITTLE_ENDIAN, NativeFormat.BYTE_ORDER);
    assertEquals(MaskPolarity.SET_MEANS_NULL, NativeFormat.NATIVE_NULL_MASK);
    assertEquals(MaskPolarity.SET_MEANS_VALID, NativeFormat.ARROW_VALIDITY);
    assertEquals(8, NativeFormat.BITMAP_WORD_BYTES);
    assertEquals(1, NativeFormat.VALUE_ALIGNMENT);
    for (Types.PhysicalTypeId id : Types.PhysicalTypeId.values()) {
      assertEquals(NativeFormat.VALUE_ALIGNMENT, id.alignment(), id.name());
    }
  }

  @Test
  void hashConstantsMatchTheTag() {
    assertEquals(0xFFFFFFFFFFFFFFFFL, NativeFormat.HASH_NULL);
    assertEquals(0xd6e8feb86659fd93L, NativeFormat.MURMUR64_MULTIPLIER);
    assertEquals(0xbf58476d1ce4e5b9L, NativeFormat.HASH_COMBINE_MULTIPLIER);
  }

  @Test
  void codecRowsMatchTheTag() {
    Object[][] rows = {
      {"UNCOMPRESSED", 0, CodecSupport.DECODED, "07"},
      {"INTEGER_BITPACKING", 1, CodecSupport.DECODED, "07"},
      {"BOOLEAN_BITPACKING", 2, CodecSupport.DECODED, "07"},
      {"CONSTANT", 3, CodecSupport.DECODED, "07"},
      {"ALP", 4, CodecSupport.METADATA_ONLY, "06"},
    };
    assertEquals(rows.length, CompressionType.values().length);
    for (int i = 0; i < rows.length; i++) {
      CompressionType row = CompressionType.values()[i];
      assertEquals(rows[i][0], row.name());
      assertEquals(rows[i][1], row.nativeCode(), row.name());
      assertEquals(rows[i][2], row.support(), row.name());
      assertEquals(rows[i][3], row.since(), row.name());
    }
    assertEquals(SupportStatus.IMPLEMENTED, CodecSupport.DECODED.status());
    assertEquals(SupportStatus.PLACEHOLDER, CodecSupport.METADATA_ONLY.status());
    for (CodecSupport support : CodecSupport.values()) {
      assertFalse(support.scope().isBlank(), support.name());
    }
  }

  @Test
  void indexRowsMatchTheTag() {
    assertEquals(List.of(IndexType.HASH, IndexType.ART), Arrays.asList(IndexType.values()));
    assertEquals("HASH", IndexType.HASH.typeName());
    assertEquals(8, IndexType.HASH.storageInfoBytes());
    assertEquals(CapabilityLevel.F2_HASH, IndexType.HASH.capability());
    assertEquals("ART", IndexType.ART.typeName());
    assertEquals(16, IndexType.ART.storageInfoBytes());
    assertEquals(CapabilityLevel.F2_ART, IndexType.ART.capability());

    assertEquals(2, IndexConstraintType.values().length);
    assertEquals(0, IndexConstraintType.PRIMARY.nativeCode());
    assertEquals(1, IndexConstraintType.SECONDARY_NON_UNIQUE.nativeCode());
    assertEquals(2, IndexDefinitionType.values().length);
    assertEquals(0, IndexDefinitionType.BUILTIN.nativeCode());
    assertEquals(1, IndexDefinitionType.EXTENSION.nativeCode());

    assertEquals(3, IndexKeyType.values().length);
    assertEquals(LogicalTypeId.INT64, IndexKeyType.INT64.logicalType());
    assertEquals(LogicalTypeId.DATE, IndexKeyType.DATE.logicalType());
    assertEquals(LogicalTypeId.STRING, IndexKeyType.STRING.logicalType());
  }

  @Test
  void capabilityLevelsArePublishedUnchanged() {
    List<String> names = new ArrayList<>();
    for (CapabilityLevel level : CapabilityLevel.values()) {
      names.add(level.publishedName());
    }
    assertEquals(List.of("F0", "W0", "F1", "I0", "F2-HASH", "F2-ART", "Q1", "A0"), names);
  }

  @Test
  void codecProvenanceNamesExactlyOneChangeDirectory() throws IOException {
    List<String> directories = new ArrayList<>();
    try (Stream<Path> archived = Files.list(CHANGES.resolve("archive"));
        Stream<Path> active = Files.list(CHANGES)) {
      archived.filter(Files::isDirectory).forEach(p -> directories.add(p.getFileName() + ""));
      active.filter(Files::isDirectory).forEach(p -> directories.add(p.getFileName() + ""));
    }
    for (CompressionType row : CompressionType.values()) {
      String pattern = "(\\d{4}-\\d{2}-\\d{2}-)?" + row.since().replace('.', '-') + "-[a-z].*";
      long matches = directories.stream().filter(name -> name.matches(pattern)).count();
      assertEquals(1, matches, row.name() + " since " + row.since());
    }
  }
}
