package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.util.ArrayList;
import java.util.List;

/**
 * Decodes whole column chunks of a fixture file through {@link ReferenceCodecs}, reading every page
 * into a fresh array exactly like the original scan path. Test-only oracle plumbing.
 */
final class ReferenceDecoder {

  private ReferenceDecoder() {}

  /** Every segment's values in value order, zero- or sign-handled as the reference codec does. */
  static long[] values(
      PageFile file, StorageMetadata.ColumnChunk chunk, int width, boolean signed) {
    long total = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      total += segment.numValues();
    }
    long[] out = new long[Math.toIntExact(total)];
    int filled = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      decode(file, segment.metadata(), segment.numValues(), width, signed, out, filled);
      filled += (int) segment.numValues();
    }
    return out;
  }

  /** Every segment's null markers (1 = null); all zero when a segment carries no null chunk. */
  static long[] nulls(PageFile file, StorageMetadata.ColumnChunk chunk) {
    long total = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      total += segment.numValues();
    }
    long[] out = new long[Math.toIntExact(total)];
    int filled = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      if (segment.nullData() != null) {
        decode(file, segment.nullData(), segment.numValues(), 1, false, out, filled);
      }
      filled += (int) segment.numValues();
    }
    return out;
  }

  /** Decodes one segment body of {@code count} values into {@code dst[dstOffset..]}. */
  static void decode(
      PageFile file,
      StorageMetadata.ColumnChunkMetadata metadata,
      long count,
      int width,
      boolean signed,
      long[] dst,
      int dstOffset) {
    ReferenceCodecs.ReferenceCodec codec =
        ReferenceCodecs.open(
            metadata.compression().compressionCode(),
            width,
            signed,
            metadata,
            metadata.sourceLocation());
    long valuesPerPage = codec.numValuesPerPage(NativeFormat.PAGE_SIZE);
    if (valuesPerPage == Long.MAX_VALUE) {
      codec.decodePage(null, 0, (int) count, dst, dstOffset);
      return;
    }
    long position = 0;
    while (position < count) {
      int offsetInPage = (int) (position % valuesPerPage);
      int inPage = (int) Math.min(valuesPerPage - offsetInPage, count - position);
      int pageIdx = metadata.pageRange().startPageIdx() + (int) (position / valuesPerPage);
      byte[] page;
      try (PageFile.Lease lease = file.leasePage(pageIdx)) {
        page = lease.readPage(0);
      }
      codec.decodePage(page, offsetInPage, inPage, dst, dstOffset + (int) position);
      position += inPage;
    }
  }

  /** Every non-string segment record of every chunked group of {@code table}, column by column. */
  static List<StorageMetadata.ColumnChunkData> segments(NodeTable table, int columnId) {
    List<StorageMetadata.ColumnChunkData> out = new ArrayList<>();
    for (NodeGroup group : table.nodeGroups().groups()) {
      for (ChunkedNodeGroup chunked : group.chunkedGroups()) {
        out.addAll(chunked.chunks().get(columnId).segments());
      }
    }
    return out;
  }

  /** The concatenated chunks of one column across every node group in order. */
  static List<StorageMetadata.ColumnChunk> chunks(NodeTable table, int columnId) {
    List<StorageMetadata.ColumnChunk> out = new ArrayList<>();
    for (NodeGroup group : table.nodeGroups().groups()) {
      for (ChunkedNodeGroup chunked : group.chunkedGroups()) {
        out.add(chunked.chunks().get(columnId));
      }
    }
    return out;
  }
}
