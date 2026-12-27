package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Version-49 type frames over synthetic bytes, encoded as native {@code LogicalType::serialize}
 * writes them: {@code u8} logical, {@code u8} physical, {@code u8} category, then the extra info.
 */
class CatalogTypeFrameTest {

  private static final String ENTRY = "Person";

  @TempDir Path tempDir;

  /** A little-endian native serializer for synthetic frames. */
  private static final class Frame {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    Frame u8(int value) {
      bytes.write(value);
      return this;
    }

    Frame u32(long value) {
      for (int i = 0; i < 4; i++) {
        bytes.write((int) (value >>> (8 * i)));
      }
      return this;
    }

    Frame u64(long value) {
      for (int i = 0; i < 8; i++) {
        bytes.write((int) (value >>> (8 * i)));
      }
      return this;
    }

    Frame string(String value) {
      byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
      u64(utf8.length);
      bytes.writeBytes(utf8);
      return this;
    }

    Frame header(LogicalTypeId id, PhysicalTypeId physical) {
      return u8(id.nativeCode()).u8(physical.nativeCode()).u8(0);
    }

    /** Native {@code LogicalType::serialize}. */
    Frame type(LogicalType type) {
      header(type.id(), type.physicalType());
      switch (type.extraTypeInfo()) {
        case LogicalType.None none -> {}
        case LogicalType.DecimalTypeInfo decimal -> u32(decimal.precision()).u32(decimal.scale());
        case LogicalType.ListTypeInfo list -> type(list.child());
        case LogicalType.ArrayTypeInfo array -> type(array.child()).u64(array.numElements());
        case LogicalType.StructTypeInfo struct -> {
          u64(struct.fields().size());
          for (StructField field : struct.fields()) {
            string(field.name()).type(field.type());
          }
        }
      }
      return this;
    }

    byte[] toBytes() {
      return bytes.toByteArray();
    }
  }

  private <T> T withReader(byte[] frame, java.util.function.Function<PageRangeReader, T> read)
      throws IOException {
    byte[] page = new byte[NativeFormat.PAGE_SIZE * 2];
    System.arraycopy(frame, 0, page, 0, frame.length);
    Path path = Files.createTempFile(tempDir, "frame", ".bin");
    Files.write(path, page);
    try (PageFile file = PageFile.open(path);
        PageRangeReader reader = PageRangeReader.open(file, new PageRange(0, 2))) {
      return read.apply(reader);
    }
  }

  private LogicalTypeFrame decode(byte[] frame) throws IOException {
    return withReader(frame, reader -> CatalogReader.readLogicalType(reader, ENTRY));
  }

  private FormatException rejected(Consumer<Frame> build) throws IOException {
    Frame frame = new Frame();
    build.accept(frame);
    byte[] bytes = frame.toBytes();
    FormatException failure = assertThrows(FormatException.class, () -> decode(bytes));
    assertTrue(failure.getMessage().contains("entry " + ENTRY), failure.getMessage());
    assertTrue(failure.getMessage().contains("type frame bytes [0, "), failure.getMessage());
    return failure;
  }

  private static StructField field(String name, LogicalType type) {
    return new StructField(name, type);
  }

  @Test
  void everyExtraInfoShapeRoundTrips() throws IOException {
    LogicalType int64List = LogicalType.list(LogicalType.INT64);
    List<LogicalType> types =
        List.of(
            LogicalType.INT64,
            LogicalType.decimal(4, 1),
            LogicalType.decimal(18, 3),
            LogicalType.decimal(38, 10),
            int64List,
            LogicalType.array(LogicalType.STRING, 3),
            LogicalType.struct(
                List.of(field("a", LogicalType.INT64), field("b", LogicalType.STRING))),
            LogicalType.map(LogicalType.STRING, LogicalType.INT64),
            LogicalType.union(
                List.of(field("x", LogicalType.INT64), field("y", LogicalType.STRING))),
            LogicalType.list(LogicalType.struct(List.of(field("a", int64List)))),
            LogicalType.struct(List.of(field("ü", LogicalType.array(int64List, 2)))));
    for (LogicalType type : types) {
      byte[] bytes = new Frame().type(type).toBytes();
      LogicalTypeFrame frame = decode(bytes);
      assertEquals(type, frame.type(), type.toString());
      assertEquals(type.toString(), frame.type().toString());
      assertEquals(type.id().nativeCode(), frame.logicalCode());
      assertEquals(type.physicalType().nativeCode(), frame.physicalCode());
      int consumed =
          withReader(
              bytes,
              reader -> {
                CatalogReader.readLogicalType(reader, ENTRY);
                return (int) reader.position();
              });
      assertEquals(bytes.length, consumed, "the decoder consumes exactly the frame");
    }
    assertEquals(
        "STRUCT(a INT64[])[]", decode(new Frame().type(types.get(9)).toBytes()).type().toString());
  }

  @Test
  void oversizedFieldCountIsRejectedBeforeDecoding() throws IOException {
    FormatException failure =
        rejected(frame -> frame.header(LogicalTypeId.STRUCT, PhysicalTypeId.STRUCT).u64(1_000));
    assertTrue(failure.getMessage().contains("truncated"), failure.getMessage());
  }

  @Test
  void fieldCountWithTheHighBitSetIsRejected() throws IOException {
    // A u64 with its high bit set is negative as a long; a signed bound check let it through.
    for (long count : new long[] {0xFFFFFFFF00000000L, -1L}) {
      FormatException failure =
          rejected(frame -> frame.header(LogicalTypeId.STRUCT, PhysicalTypeId.STRUCT).u64(count));
      assertTrue(
          failure.getMessage().contains("exceeds the configured maximum"), failure.getMessage());
    }
  }

  @Test
  void oversizedNameLengthIsRejected() throws IOException {
    rejected(
        frame -> frame.header(LogicalTypeId.STRUCT, PhysicalTypeId.STRUCT).u64(1).u64(1_000_000));
  }

  @Test
  void nameLengthWithTheHighBitSetIsRejected() throws IOException {
    FormatException failure =
        rejected(
            frame -> frame.header(LogicalTypeId.STRUCT, PhysicalTypeId.STRUCT).u64(1).u64(-1L));
    assertTrue(
        failure.getMessage().contains("exceeds the configured maximum"), failure.getMessage());
  }

  @Test
  void nestingDeeperThanTheFixedDepthIsRejected() throws IOException {
    LogicalType deepest = LogicalType.INT64;
    for (int level = 1; level < CatalogReader.MAX_TYPE_NESTING_DEPTH; level++) {
      deepest = LogicalType.list(deepest);
    }
    assertEquals(deepest, decode(new Frame().type(deepest).toBytes()).type(), "32 levels decode");
    LogicalType tooDeep = LogicalType.list(deepest);
    FormatException failure = rejected(frame -> frame.type(tooDeep));
    assertTrue(failure.getMessage().contains("deeper than 32"), failure.getMessage());
  }

  @Test
  void malformedMapChildIsRejected() throws IOException {
    rejected(
        frame ->
            frame
                .header(LogicalTypeId.MAP, PhysicalTypeId.LIST)
                .type(
                    LogicalType.struct(
                        List.of(field("K", LogicalType.STRING), field("V", LogicalType.INT64)))));
    rejected(frame -> frame.header(LogicalTypeId.MAP, PhysicalTypeId.LIST).type(LogicalType.INT64));
  }

  @Test
  void unionWithoutItsTagFieldIsRejected() throws IOException {
    rejected(
        frame ->
            frame
                .header(LogicalTypeId.UNION, PhysicalTypeId.STRUCT)
                .u64(1)
                .string("x")
                .type(LogicalType.INT64));
  }

  @Test
  void zeroArraySizeIsRejected() throws IOException {
    FormatException failure =
        rejected(
            frame ->
                frame
                    .header(LogicalTypeId.ARRAY, PhysicalTypeId.ARRAY)
                    .type(LogicalType.INT64)
                    .u64(0));
    assertTrue(failure.getMessage().contains("ARRAY declares 0 elements"), failure.getMessage());
    rejected(
        frame ->
            frame
                .header(LogicalTypeId.ARRAY, PhysicalTypeId.ARRAY)
                .type(LogicalType.INT64)
                .u64(Long.MIN_VALUE));
  }

  @Test
  void physicalCodeMismatchIsRejected() throws IOException {
    FormatException scalar =
        rejected(frame -> frame.header(LogicalTypeId.INT64, PhysicalTypeId.INT32));
    assertTrue(scalar.getMessage().contains("pairs logical type code 23"), scalar.getMessage());
    FormatException decimal =
        rejected(frame -> frame.header(LogicalTypeId.DECIMAL, PhysicalTypeId.INT32).u32(18).u32(3));
    assertTrue(decimal.getMessage().contains("writes physical type"), decimal.getMessage());
    rejected(
        frame ->
            frame.header(LogicalTypeId.LIST, PhysicalTypeId.ARRAY).type(LogicalType.INT64).u64(2));
  }

  @Test
  void invalidDecimalIsRejected() throws IOException {
    rejected(frame -> frame.header(LogicalTypeId.DECIMAL, PhysicalTypeId.INT128).u32(39).u32(0));
    rejected(frame -> frame.header(LogicalTypeId.DECIMAL, PhysicalTypeId.INT16).u32(3).u32(4));
  }

  @Test
  void userDefinedFramesStillRejectWithTheExtensionDiagnostic() throws IOException {
    byte[] bytes =
        new Frame()
            .u8(LogicalTypeId.INT64.nativeCode())
            .u8(PhysicalTypeId.INT64.nativeCode())
            .u8(1)
            .string("myType")
            .toBytes();
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> decode(bytes));
    assertTrue(failure.getMessage().contains("in entry " + ENTRY), failure.getMessage());
    assertTrue(failure.getMessage().contains("frame bytes [0, "), failure.getMessage());
    byte[] nested =
        new Frame()
            .header(LogicalTypeId.LIST, PhysicalTypeId.LIST)
            .u8(LogicalTypeId.INT64.nativeCode())
            .u8(PhysicalTypeId.INT64.nativeCode())
            .u8(1)
            .toBytes();
    assertThrows(UnsupportedFeatureException.class, () -> decode(nested));
  }
}
