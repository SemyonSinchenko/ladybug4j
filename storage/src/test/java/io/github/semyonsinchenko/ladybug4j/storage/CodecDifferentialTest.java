package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The segment-to-segment production codecs agree with the retained {@link ReferenceCodecs} oracle
 * on every node-scan and CSR fixture segment and on a seeded corpus of every integer bit width,
 * signed and frame-of-reference statistics, chunk-straddling runs, and page-end runs.
 */
class CodecDifferentialTest {

  private static final int PAGE = NativeFormat.PAGE_SIZE;

  /** One decodable segment body: its metadata, value count, physical width, and signedness. */
  private record Body(
      StorageMetadata.ColumnChunkMetadata metadata,
      long numValues,
      int width,
      boolean signed,
      String where) {}

  @Test
  void everyNodeScanFixtureSegmentDecodesLikeTheReference() {
    int bodies = 0;
    String[][] tables = {
      {"scan-db", "person"},
      {"scan-db", "tag"},
      {"scan-deletes-db", "dl"},
      {"scan-multi-group-db", "big"}
    };
    for (String[] spec : tables) {
      try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(spec[0], spec[1]);
          Arena arena = Arena.ofConfined()) {
        NodeTable table = opened.table();
        for (int columnId = 0; columnId < table.columnCount(); columnId++) {
          for (StorageMetadata.ColumnChunkData segment :
              ReferenceDecoder.segments(table, columnId)) {
            for (Body body : bodies(segment, spec[0] + "." + spec[1] + " column " + columnId)) {
              compareBody(opened.file(), arena, body);
              bodies++;
            }
          }
        }
      }
    }
    assertTrue(bodies > 20, "fixture corpus covered " + bodies + " segment bodies");
  }

  @Test
  void everyCsrFixtureSegmentDecodesLikeTheReference() {
    int bodies = 0;
    try (CsrFixtures.Opened opened = CsrFixtures.open("csr-scan-db", "knows");
        Arena arena = Arena.ofConfined()) {
      RelTable table = opened.table();
      for (RelDirection direction : table.storedDirections()) {
        RelTableData data = table.directionData(direction);
        for (CsrGroup group : data.groups()) {
          List<StorageMetadata.ColumnChunk> chunks = new ArrayList<>(group.chunks());
          chunks.add(group.offsetChunk());
          chunks.add(group.lengthChunk());
          for (StorageMetadata.ColumnChunk chunk : chunks) {
            if (chunk == null) {
              continue;
            }
            for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
              for (Body body :
                  bodies(segment, "knows " + direction + " " + chunk.sourceLocation())) {
                compareBody(opened.file(), arena, body);
                bodies++;
              }
            }
          }
        }
      }
    }
    assertTrue(bodies > 4, "CSR corpus covered " + bodies + " segment bodies");
  }

  /** The value, null, and dictionary sub-chunk bodies of one segment record. */
  private static List<Body> bodies(StorageMetadata.ColumnChunkData segment, String where) {
    List<Body> out = new ArrayList<>();
    int physical = segment.dataType().physicalCode();
    if (physical != PhysicalTypeId.STRING.nativeCode()) {
      out.add(
          new Body(
              segment.metadata(),
              segment.numValues(),
              width(segment.dataType()),
              signed(segment.dataType()),
              where));
    }
    if (segment.nullData() != null) {
      out.add(new Body(segment.nullData(), segment.numValues(), 1, false, where + " nulls"));
    }
    if (segment.stringData() != null) {
      StorageMetadata.StringChunkData strings = segment.stringData();
      for (StorageMetadata.ColumnChunkData sub :
          List.of(strings.indexChunk(), strings.dictionaryOffsetChunk())) {
        out.add(
            new Body(
                sub.metadata(),
                sub.numValues(),
                width(sub.dataType()),
                signed(sub.dataType()),
                where + " dictionary"));
      }
    }
    return out;
  }

  private static int width(LogicalTypeFrame type) {
    return switch (LogicalTypeUtils.physicalByCode(type.physicalCode())) {
      case INT64, UINT64, DOUBLE, INTERNAL_ID -> 8;
      case INT32, UINT32, FLOAT -> 4;
      case INT16, UINT16 -> 2;
      default -> 1;
    };
  }

  private static boolean signed(LogicalTypeFrame type) {
    return switch (LogicalTypeUtils.physicalByCode(type.physicalCode())) {
      case INT64, INT32, INT16, INT8, DOUBLE, FLOAT -> true;
      default -> false;
    };
  }

  /** Decodes a whole fixture body page by page with both codecs and compares every value. */
  private static void compareBody(PageFile file, Arena arena, Body body) {
    int code = body.metadata().compression().compressionCode();
    Codec codec = Codec.open(code, body.width(), body.signed(), body.metadata(), body.where());
    long[] expected = new long[Math.toIntExact(body.numValues())];
    ReferenceDecoder.decode(
        file, body.metadata(), body.numValues(), body.width(), body.signed(), expected, 0);
    long valuesPerPage = codec.numValuesPerPage(PAGE);
    MemorySegment dst = arena.allocate(Math.max(8, (long) expected.length * body.width()));
    MemorySegment page = arena.allocate(PAGE);
    if (valuesPerPage == Long.MAX_VALUE) {
      codec.decode(null, 0, expected.length, dst, 0, body.width());
    } else {
      long position = 0;
      while (position < expected.length) {
        int offsetInPage = (int) (position % valuesPerPage);
        int inPage = (int) Math.min(valuesPerPage - offsetInPage, expected.length - position);
        int pageIdx = body.metadata().pageRange().startPageIdx() + (int) (position / valuesPerPage);
        try (PageFile.Lease lease = file.leasePage(pageIdx)) {
          MemorySegment.copy(MemorySegment.ofArray(lease.readPage(0)), 0, page, 0, PAGE);
        }
        codec.decode(page, offsetInPage, inPage, dst, position * body.width(), body.width());
        assertEquals(
            narrow(expected[(int) position], body.width()),
            codec.decodeOne(page, offsetInPage),
            body.where() + " decodeOne");
        // The page's last value is where a bit-packed word load would leave the page.
        int last = offsetInPage + inPage - 1;
        assertEquals(
            narrow(expected[(int) position + inPage - 1], body.width()),
            codec.decodeOne(page, last),
            body.where() + " decodeOne at " + last);
        position += inPage;
      }
    }
    for (int i = 0; i < expected.length; i++) {
      assertEquals(
          narrow(expected[i], body.width()),
          Codecs.loadUnsigned(dst, (long) i * body.width(), body.width()),
          body.where() + " value " + i);
    }
  }

  private static long narrow(long value, int width) {
    return width == 8 ? value : value & ((1L << (width * 8)) - 1);
  }

  private static StorageMetadata.ColumnChunkMetadata stats(long min, long max) {
    return new StorageMetadata.ColumnChunkMetadata(
        new PageRange(0, 1),
        1,
        new StorageMetadata.CompressionMetadata(
            new Int128(min, min < 0 ? -1 : 0),
            new Int128(max, max < 0 ? -1 : 0),
            CompressionType.INTEGER_BITPACKING.nativeCode(),
            null,
            List.of(),
            "seeded"),
        "seeded");
  }

  /** Statistics pairs whose derived packing covers every width, sign handling, and FOR case. */
  private static List<long[]> seededStatistics() {
    List<long[]> out = new ArrayList<>();
    for (int width = 1; width < 64; width++) {
      out.add(new long[] {0, (1L << width) - 1});
    }
    out.add(new long[] {0, -1L});
    for (int k = 0; k <= 62; k++) {
      out.add(new long[] {-(1L << k), 0});
      out.add(new long[] {-(1L << k), (1L << k) - 1});
    }
    for (int k = 1; k < 40; k++) {
      out.add(new long[] {1L << 40, (1L << 40) + (1L << k) - 1});
      out.add(new long[] {-(1L << 40) - (1L << k) + 1, -(1L << 40)});
    }
    // The negative frame-of-reference branch is reachable only when both bounds are equal.
    out.add(new long[] {-(1L << 40), -(1L << 40)});
    out.add(new long[] {-7, -7});
    return out;
  }

  @Test
  void seededBitpackingCorpusCoversEveryWidthSignAndFrameOfReference() {
    Random random = new Random(160_016L);
    BitSet unsignedWidths = new BitSet();
    BitSet signedWidths = new BitSet();
    boolean sawPositiveOffset = false;
    boolean sawNegativeOffset = false;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment page = arena.allocate(PAGE);
      MemorySegment dst = arena.allocate(((long) PAGE * 8 + 8) * 8);
      byte[] bytes = new byte[PAGE];
      for (long[] pair : seededStatistics()) {
        for (int valueWidth : new int[] {8, 4, 2, 1}) {
          boolean signed = pair[0] < 0 || random.nextBoolean();
          Codecs.CodecBitpackInfo info =
              Codecs.bitpackInfo(
                  stats(pair[0], pair[1]).compression().min(),
                  stats(pair[0], pair[1]).compression().max(),
                  signed);
          int maxWidth = valueWidth * 8 + (signed ? 1 : 0);
          if (info.bitWidth() == 0 || info.bitWidth() > Math.min(64, maxWidth)) {
            continue;
          }
          (info.hasNegative() ? signedWidths : unsignedWidths).set(info.bitWidth());
          sawPositiveOffset |= info.offset() > 0;
          sawNegativeOffset |= info.offset() < 0;
          random.nextBytes(bytes);
          MemorySegment.copy(MemorySegment.ofArray(bytes), 0, page, 0, PAGE);
          StorageMetadata.ColumnChunkMetadata metadata = stats(pair[0], pair[1]);
          Codec codec =
              Codec.open(
                  CompressionType.INTEGER_BITPACKING.nativeCode(),
                  valueWidth,
                  signed,
                  metadata,
                  "seeded");
          ReferenceCodecs.ReferenceCodec reference =
              ReferenceCodecs.open(
                  CompressionType.INTEGER_BITPACKING.nativeCode(),
                  valueWidth,
                  signed,
                  metadata,
                  "seeded");
          int valuesPerPage = (int) codec.numValuesPerPage(PAGE);
          int[][] runs = {
            {0, valuesPerPage},
            {30, Math.min(5, valuesPerPage - 30)},
            {valuesPerPage - 3, 3},
            {valuesPerPage - 1, 1},
            {random.nextInt(valuesPerPage), 0},
          };
          int randomStart = random.nextInt(valuesPerPage);
          runs[4][0] = randomStart;
          runs[4][1] = 1 + random.nextInt(valuesPerPage - randomStart);
          for (int[] run : runs) {
            if (run[0] < 0 || run[1] <= 0) {
              continue;
            }
            compareRun(codec, reference, page, bytes, run[0], run[1], dst, valueWidth);
            if (valueWidth < 8) {
              compareWidened(
                  codec, reference, bytes, page, run[0], run[1], dst, valueWidth, signed);
            }
          }
          assertThrows(
              FormatException.class,
              () -> codec.decode(page, valuesPerPage - 1, 2, dst, 0, valueWidth),
              "a run past the page end is rejected");
        }
      }
    }
    for (int width = 1; width <= 64; width++) {
      assertTrue(unsignedWidths.get(width), "unsigned width " + width + " covered");
    }
    for (int width = 2; width <= 64; width++) {
      assertTrue(signedWidths.get(width), "signed width " + width + " covered");
    }
    assertTrue(sawPositiveOffset && sawNegativeOffset, "both frame-of-reference signs covered");
  }

  private static void compareRun(
      Codec codec,
      ReferenceCodecs.ReferenceCodec reference,
      MemorySegment page,
      byte[] bytes,
      int offsetInPage,
      int count,
      MemorySegment dst,
      int width) {
    long[] expected = new long[count];
    reference.decodePage(bytes, offsetInPage, count, expected, 0);
    for (UnpackScratch scratch : new UnpackScratch[] {null, new UnpackScratch()}) {
      codec.decode(page, offsetInPage, count, dst, 3L * width, width, scratch);
      for (int i = 0; i < count; i++) {
        assertEquals(
            narrow(expected[i], width),
            Codecs.loadUnsigned(dst, (long) (i + 3) * width, width),
            "run at "
                + offsetInPage
                + " value "
                + i
                + " width "
                + width
                + " staged "
                + (scratch != null));
      }
    }
    assertEquals(narrow(expected[0], width), narrow(codec.decodeOne(page, offsetInPage), width));
  }

  /**
   * Decoding into eight-byte scratch slots (dictionary indexes, CSR headers) yields the stored-type
   * value extended by its signedness, the reference's value narrowed to the stored width.
   */
  private static void compareWidened(
      Codec codec,
      ReferenceCodecs.ReferenceCodec reference,
      byte[] bytes,
      MemorySegment page,
      int offsetInPage,
      int count,
      MemorySegment dst,
      int width,
      boolean signed) {
    long[] expected = new long[count];
    reference.decodePage(bytes, offsetInPage, count, expected, 0);
    int shift = 64 - width * 8;
    for (UnpackScratch scratch : new UnpackScratch[] {null, new UnpackScratch()}) {
      codec.decode(page, offsetInPage, count, dst, 0, 8, scratch);
      for (int i = 0; i < count; i++) {
        long extended = signed ? (expected[i] << shift) >> shift : (expected[i] << shift) >>> shift;
        assertEquals(
            extended,
            dst.get(NativeLayouts.LE_LONG, (long) i * 8),
            "widened run at "
                + offsetInPage
                + " value "
                + i
                + " width "
                + width
                + " staged "
                + (scratch != null));
      }
    }
    long one = signed ? (expected[0] << shift) >> shift : (expected[0] << shift) >>> shift;
    assertEquals(one, codec.decodeOne(page, offsetInPage));
  }

  @Test
  void seededUncompressedConstantAndBooleanCorpusMatchesTheReference() {
    Random random = new Random(1616L);
    byte[] bytes = new byte[PAGE];
    random.nextBytes(bytes);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment page = arena.allocate(PAGE);
      MemorySegment.copy(MemorySegment.ofArray(bytes), 0, page, 0, PAGE);
      MemorySegment dst = arena.allocate((long) PAGE * 8 * 8);
      for (int width : new int[] {1, 2, 4, 8}) {
        StorageMetadata.ColumnChunkMetadata metadata = stats(-5, 77);
        Codec codec =
            Codec.open(CompressionType.UNCOMPRESSED.nativeCode(), width, true, metadata, "seeded");
        ReferenceCodecs.ReferenceCodec reference =
            ReferenceCodecs.open(
                CompressionType.UNCOMPRESSED.nativeCode(), width, true, metadata, "seeded");
        int valuesPerPage = PAGE / width;
        int start = random.nextInt(valuesPerPage);
        int count = 1 + random.nextInt(valuesPerPage - start);
        long[] expected = new long[count];
        reference.decodePage(bytes, start, count, expected, 0);
        for (int dstWidth : new int[] {width, 8}) {
          codec.decode(page, start, count, dst, 0, dstWidth);
          for (int i = 0; i < count; i++) {
            assertEquals(
                narrow(expected[i], dstWidth),
                Codecs.loadUnsigned(dst, (long) i * dstWidth, dstWidth),
                "uncompressed width " + width + " into " + dstWidth);
          }
        }
        Codec constant =
            Codec.open(CompressionType.CONSTANT.nativeCode(), width, true, metadata, "seeded");
        long[] filled = new long[9];
        ReferenceCodecs.open(CompressionType.CONSTANT.nativeCode(), width, true, metadata, "seeded")
            .decodePage(null, 0, 9, filled, 0);
        constant.decode(null, 0, 9, dst, 0, width);
        for (int i = 0; i < 9; i++) {
          assertEquals(narrow(filled[i], width), Codecs.loadUnsigned(dst, (long) i * width, width));
        }
      }
      Codec bits =
          Codec.open(
              CompressionType.BOOLEAN_BITPACKING.nativeCode(), 1, false, stats(0, 1), "seeded");
      ReferenceCodecs.ReferenceCodec referenceBits =
          ReferenceCodecs.open(
              CompressionType.BOOLEAN_BITPACKING.nativeCode(), 1, false, stats(0, 1), "seeded");
      for (int trial = 0; trial < 50; trial++) {
        int start = random.nextInt(PAGE * 8);
        int count = 1 + random.nextInt(PAGE * 8 - start);
        long[] expected = new long[count];
        referenceBits.decodePage(bytes, start, count, expected, 0);
        long dstBit = random.nextInt(130);
        dst.fill((byte) 0x5A);
        bits.decodeBits(page, start, count, dst, dstBit, false);
        boolean anyNull = bits.decodeBits(page, start, count, dst, dstBit + count + 7, true);
        boolean expectedNull = false;
        for (int i = 0; i < count; i++) {
          assertEquals(expected[i] != 0, Validity.isValid(dst, dstBit + i));
          assertEquals(expected[i] == 0, Validity.isValid(dst, dstBit + count + 7 + i));
          expectedNull |= expected[i] != 0;
        }
        assertEquals(expectedNull, anyNull);
        bits.decode(page, start, Math.min(count, 64), dst, 0, 1);
        for (int i = 0; i < Math.min(count, 64); i++) {
          assertEquals(expected[i], Codecs.loadUnsigned(dst, i, 1));
        }
      }
    }
  }
}
