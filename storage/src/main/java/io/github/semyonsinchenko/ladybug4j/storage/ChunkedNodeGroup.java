package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.ChunkedGroupBody;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.ColumnChunk;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.model.StringRangePredicate;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * One checkpointed chunked group: a node group's row window of at most {@value
 * NativeFormat#CHUNKED_NODE_GROUP_CAPACITY} rows, carrying per-column chunks and committed
 * visibility, mirroring native {@code ChunkedNodeGroup::scan}.
 *
 * <p>The morsel order mirrors the native responsibility chain: the chunk-level zone-map check on
 * merged statistics can skip the morsel before any page read; committed visibility builds the
 * anchor selection; segment-level zone-map checks drop provably-irrelevant row ranges; the caller's
 * semi-mask intersection runs before decode; and only surviving rows decode columns. Output morsels
 * are dense: vectors hold exactly the surviving rows in ascending original order, and the
 * internal-ID vector carries the original node offsets.
 *
 * <p>Lifetime: derived metadata of one open table ({@code EXECUTION_GLOBAL}); the chunked group
 * owns no buffers or leases.
 */
public final class ChunkedNodeGroup {

  private final long startRowIdx;
  private final long numRows;
  private final List<ColumnChunk> chunks;

  /** The shared decoded segments of this group's flat column chunks. */
  private final SegmentCache segments;

  private final CommittedVisibility visibility;

  private ChunkedNodeGroup(
      long startRowIdx, long numRows, List<ColumnChunk> chunks, CommittedVisibility visibility) {
    this.startRowIdx = startRowIdx;
    this.numRows = numRows;
    this.chunks = chunks;
    this.segments = new SegmentCache(chunks.size());
    this.visibility = visibility;
  }

  /** The first row of this chunked group inside its node group. */
  long startRowIdx() {
    return startRowIdx;
  }

  /** The declared row count of this chunked group. */
  long numRows() {
    return numRows;
  }

  /** The committed visibility of this chunked group. */
  CommittedVisibility visibility() {
    return visibility;
  }

  /** Whether the chunked-group-local row is inside this group and committed-visible. */
  boolean isVisible(long rowInChunk) {
    return rowInChunk >= 0 && rowInChunk < numRows && visibility.isVisible(rowInChunk);
  }

  /** The per-column chunks in column-id order, for opening projected columns. */
  List<ColumnChunk> chunks() {
    return chunks;
  }

  /**
   * Validates and builds one checkpointed chunked group from decoded metadata. Validates the body
   * geometry (chunk count, segment sums, page ranges, start row index) without touching pages.
   * {@code filePageCount} bounds every declared page range; {@code columnCount} is the node table's
   * stored column count.
   */
  static ChunkedNodeGroup open(
      String tableName,
      ChunkedGroupBody body,
      int columnCount,
      long filePageCount,
      long nodeGroupIndex) {
    String location = "node group " + nodeGroupIndex;
    long startRowIdx = body.startRowIdx();
    if (startRowIdx < 0 || startRowIdx >= NativeFormat.NODE_GROUP_SIZE) {
      throw new FormatException(
          tableName
              + " "
              + location
              + ": chunked-group start row index "
              + startRowIdx
              + " leaves the node group");
    }
    if (body.chunks().size() != columnCount) {
      throw new FormatException(
          tableName
              + " "
              + location
              + ": chunked group carries "
              + body.chunks().size()
              + " column chunks but the table stores "
              + columnCount);
    }
    Long numRows = null;
    for (int columnId = 0; columnId < body.chunks().size(); columnId++) {
      ColumnChunk chunk = body.chunks().get(columnId);
      if (chunk.segments().isEmpty()) {
        throw new FormatException(
            tableName + " " + location + " column " + columnId + ": chunk carries no segments");
      }
      long sum = 0;
      for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
        sum += segment.numValues();
        validateSegment(tableName, location, columnId, segment, filePageCount);
      }
      if (numRows == null) {
        numRows = sum;
      } else if (numRows != sum) {
        throw new FormatException(
            tableName
                + " "
                + location
                + " column "
                + columnId
                + ": segments cover "
                + sum
                + " values but earlier columns declare "
                + numRows);
      }
    }
    if (numRows > NativeFormat.NODE_GROUP_SIZE - startRowIdx) {
      // v0.22.1 checkpoints merge each node group into one chunked group holding all its rows,
      // split into segments; only corruption can pass the node-group size.
      throw new FormatException(
          tableName
              + " "
              + location
              + ": chunked group holds "
              + numRows
              + " rows from row "
              + startRowIdx
              + ", past the node-group size "
              + NativeFormat.NODE_GROUP_SIZE);
    }
    CommittedVisibility visibility = CommittedVisibility.from(body.versions());
    return new ChunkedNodeGroup(startRowIdx, numRows, body.chunks(), visibility);
  }

  static void validateSegment(
      String tableName,
      String location,
      int columnId,
      StorageMetadata.ColumnChunkData segment,
      long filePageCount) {
    validateChunk(tableName + " " + location + " column " + columnId, segment, filePageCount);
  }

  /**
   * Validates one chunk and, for nested physical types, its child chunks recursively. {@code where}
   * names the column and the child path, such as {@code "T node group 0 column 3 list data"}. The
   * recursion depth is bounded by the type nesting the catalog decoder already capped.
   */
  private static void validateChunk(
      String where, StorageMetadata.ColumnChunkData segment, long filePageCount) {
    // Resolve every segment codec eagerly so unsupported or corrupt codec declarations fail at
    // open, before any page read or row publication.
    int compressionCode = segment.metadata().compression().compressionCode();
    if (segment.dataType().physicalCode() != PhysicalTypeId.STRING.nativeCode()
        && segment.dataType().physicalCode() != PhysicalTypeId.JSON.nativeCode()) {
      Codec.requireKnown(compressionCode, segment.sourceLocation());
    }
    if (segment.nullData() != null) {
      Codec.requireKnown(
          segment.nullData().compression().compressionCode(), segment.sourceLocation());
    }
    StorageMetadata.StringChunkData strings = segment.stringData();
    if (strings != null) {
      StorageMetadata.ColumnChunkData[] subs = {
        strings.indexChunk(), strings.dictionaryOffsetChunk(), strings.dictionaryDataChunk()
      };
      for (StorageMetadata.ColumnChunkData sub : subs) {
        Codec.requireKnown(sub.metadata().compression().compressionCode(), sub.sourceLocation());
      }
    }
    PageRange range = segment.metadata().pageRange();
    int physical = segment.dataType().physicalCode();
    if (physical == PhysicalTypeId.STRING.nativeCode()
        || physical == PhysicalTypeId.JSON.nativeCode()) {
      // String/JSON bodies store zero-width values; the dictionary sub-chunks carry the bytes.
      if (!range.isAbsent()) {
        throw new FormatException(where + ": string body must occupy zero pages, got " + range);
      }
      validateNullRange(where, segment, filePageCount);
      return;
    }
    if (physical == PhysicalTypeId.LIST.nativeCode()
        || physical == PhysicalTypeId.ARRAY.nativeCode()
        || physical == PhysicalTypeId.STRUCT.nativeCode()) {
      // Native getDataTypeSizeInChunk is zero for nested types: the parent chunk stores only its
      // null mask, and the child chunks carry the values.
      if (!range.isAbsent()) {
        throw new FormatException(where + ": nested body must occupy zero pages, got " + range);
      }
      validateNullRange(where, segment, filePageCount);
      validateNestedChildren(where, segment, filePageCount);
      return;
    }
    boolean constant =
        segment.metadata().compression().compressionCode() == CompressionType.CONSTANT.nativeCode();
    // A constant INTERVAL segment holding values or pages is refused when a scan opens the column,
    // with the stable unsupported-feature diagnostic (Codecs.openInterval).
    boolean refusedAtScan = constant && physical == PhysicalTypeId.INTERVAL.nativeCode();
    if (constant && !refusedAtScan) {
      if (!range.isAbsent()) {
        throw new FormatException(
            where + ": constant segment must occupy zero pages, got " + range);
      }
    } else if (!constant
        && (range.isAbsent() || range.numPages() == 0)
        && segment.numValues() != 0) {
      throw new FormatException(where + ": non-constant segment declares no pages");
    } else if (!range.isAbsent() && range.endPageExclusive() > filePageCount) {
      throw new FormatException(
          where + ": page range " + range + " leaves the file's " + filePageCount + " pages");
    }
    validateNullRange(where, segment, filePageCount);
  }

  /**
   * Checks the child chunks of a nested chunk against its decoded type, following native {@code
   * ListChunkData} and {@code StructChunkData}: the size ({@code UINT32}) and offset ({@code
   * UINT64}) chunks and every struct field chunk hold one value per parent row, while the list data
   * chunk holds the elements, so its length is independent of the row count.
   */
  private static void validateNestedChildren(
      String where, StorageMetadata.ColumnChunkData segment, long filePageCount) {
    switch (segment.dataType().type().extraTypeInfo()) {
      case LogicalType.ListTypeInfo list ->
          validateListChildren(where, segment, list.child(), filePageCount);
      case LogicalType.ArrayTypeInfo array ->
          validateListChildren(where, segment, array.child(), filePageCount);
      case LogicalType.StructTypeInfo struct ->
          validateStructChildren(where, segment, struct.fields(), filePageCount);
      case LogicalType.None _, LogicalType.DecimalTypeInfo _ ->
          throw new FormatException(
              where + ": nested chunk of type " + segment.dataType().type() + " has no children");
    }
  }

  private static void validateListChildren(
      String where,
      StorageMetadata.ColumnChunkData segment,
      LogicalType elementType,
      long filePageCount) {
    StorageMetadata.ListChunkData children = segment.listData();
    if (children == null) {
      throw new FormatException(where + ": list chunk carries no child chunks");
    }
    requireRowAligned(where + " list size", children.sizeChunk(), LogicalTypeId.UINT32, segment);
    requireRowAligned(
        where + " list offset", children.offsetChunk(), LogicalTypeId.UINT64, segment);
    StorageMetadata.ColumnChunkData data = children.dataChunk();
    if (!data.dataType().type().equals(elementType)) {
      throw new FormatException(
          where
              + " list data: chunk stores "
              + data.dataType().type()
              + " instead of the element type "
              + elementType);
    }
    if (data.numValues() < 0) {
      throw new FormatException(where + " list data: chunk declares a negative value count");
    }
    validateChunk(where + " list size", children.sizeChunk(), filePageCount);
    validateChunk(where + " list data", data, filePageCount);
    validateChunk(where + " list offset", children.offsetChunk(), filePageCount);
  }

  private static void validateStructChildren(
      String where,
      StorageMetadata.ColumnChunkData segment,
      List<LogicalType.StructField> fields,
      long filePageCount) {
    List<StorageMetadata.ColumnChunkData> children = segment.structChildren();
    if (children.size() != fields.size()) {
      throw new FormatException(
          where
              + ": struct chunk carries "
              + children.size()
              + " field chunks but its type declares "
              + fields.size()
              + " fields");
    }
    for (int i = 0; i < fields.size(); i++) {
      String fieldWhere = where + " field " + fields.get(i).name();
      StorageMetadata.ColumnChunkData child = children.get(i);
      LogicalType expected = fields.get(i).type();
      if (!child.dataType().type().equals(expected)) {
        throw new FormatException(
            fieldWhere
                + ": chunk stores "
                + child.dataType().type()
                + " instead of the field type "
                + expected);
      }
      if (child.numValues() != segment.numValues()) {
        throw rowMisaligned(fieldWhere, child, segment);
      }
      validateChunk(fieldWhere, child, filePageCount);
    }
  }

  private static void requireRowAligned(
      String where,
      StorageMetadata.ColumnChunkData child,
      LogicalTypeId expected,
      StorageMetadata.ColumnChunkData parent) {
    if (child.dataType().logicalCode() != expected.nativeCode()
        || child.dataType().physicalCode() != expected.physicalType().nativeCode()) {
      throw new FormatException(
          where + ": chunk stores " + child.dataType().type() + " instead of " + expected);
    }
    if (child.numValues() != parent.numValues()) {
      throw rowMisaligned(where, child, parent);
    }
  }

  private static FormatException rowMisaligned(
      String where, StorageMetadata.ColumnChunkData child, StorageMetadata.ColumnChunkData parent) {
    return new FormatException(
        where
            + ": chunk declares "
            + child.numValues()
            + " values but its parent declares "
            + parent.numValues());
  }

  private static void validateNullRange(
      String where, StorageMetadata.ColumnChunkData segment, long filePageCount) {
    if (segment.nullData() != null) {
      PageRange nullRange = segment.nullData().pageRange();
      boolean nullConstant =
          segment.nullData().compression().compressionCode()
              == CompressionType.CONSTANT.nativeCode();
      if (nullConstant) {
        if (!nullRange.isAbsent()) {
          throw new FormatException(
              where + ": constant null segment must occupy zero pages, got " + nullRange);
        }
      } else if (nullRange.isAbsent() || nullRange.endPageExclusive() > filePageCount) {
        throw new FormatException(
            where
                + ": null page range "
                + nullRange
                + " is absent or leaves the file's "
                + filePageCount
                + " pages");
      }
    }
  }

  /**
   * Scans the row range {@code [rowIdxInChunk, rowIdxInChunk + numRowsToScan)} of this chunked
   * group into {@code output} as one dense morsel, applying the chunk-level zone map, committed
   * visibility, the caller's semi mask, and segment-level zone-map drops, in that order. Returns
   * the surviving row count; zero means the morsel was fully dropped with no column page read. The
   * columns of {@code state} must be open for this chunked group.
   *
   * @param mask the enabled semi mask over absolute node offsets, or {@code null} when no mask is
   *     enabled
   */
  int scan(
      NodeGroupScanState state,
      int rowIdxInChunk,
      int numRowsToScan,
      long startNodeOffset,
      SemiMask mask,
      DataChunk output) {
    if (state.zoneMapProvesIrrelevant()) {
      state.metrics.recordChunkedGroupSkipped();
      state.metrics.recordPagesSkipped(ScanMetrics.SkipReason.ZONE_MAP, state.projectedPageCount());
      return 0;
    }
    int[] positions = state.positionScratch(numRowsToScan);
    int visible = visibility.visiblePositions(rowIdxInChunk, numRowsToScan, positions);
    state.metrics.recordRowsDroppedByVisibility(numRowsToScan - visible);
    if (visible == 0) {
      state.metrics.recordPagesSkipped(
          ScanMetrics.SkipReason.VISIBILITY_EMPTY, state.projectedPageCount());
      return 0;
    }
    // The mask runs before the segment statistics: a semi mask from a small build keeps few rows,
    // and the statistics checks then walk only those. Both consult metadata only.
    if (mask != null) {
      int masked = intersectMask(positions, visible, startNodeOffset, mask);
      state.metrics.recordRowsDroppedBySemiMask(visible - masked);
      visible = masked;
      if (visible == 0) {
        // Only metadata was consulted: no projected page of the range is read.
        state.metrics.recordPagesSkipped(
            ScanMetrics.SkipReason.SEMI_MASK_EMPTY, state.projectedPageCount());
        return 0;
      }
    }
    if (state.sliceCount > 1) {
      // Ranks come from visibility and the mask only, the same for every worker, so the slices of
      // a range partition its rows; zone maps and predicates then run on this slice's rows only.
      visible = NodeTableScan.keepRankSlice(positions, visible, state.slice, state.sliceCount);
      if (visible == 0) {
        return 0;
      }
    }
    visible = dropIrrelevantSegments(state, positions, visible);
    if (visible == 0) {
      state.metrics.recordPagesSkipped(ScanMetrics.SkipReason.ZONE_MAP, state.projectedPageCount());
      return 0;
    }
    ScanRowFilter rowFilter = state.rowFilter;
    if (rowFilter == null || !rowFilter.active()) {
      for (int slot = 0; slot < state.columns.length; slot++) {
        if (rowFilter != null && rowFilter.reads(slot)) {
          // A fully dropped batch earlier in this call may have written the slot; a UTF-8 vector
          // appends only from its cursor.
          output.vector(slot).resetForBatch(0);
        }
        decodeSlot(state, slot, positions, visible, startNodeOffset, output);
      }
      return visible;
    }
    return decodeFiltered(state, rowFilter, positions, visible, startNodeOffset, output);
  }

  /**
   * Decodes the single row {@code rowIdxInChunk} of this chunked group into row 0 of {@code
   * output}, as native {@code ChunkedNodeGroup::lookup} does: committed visibility only, no zone
   * map, mask, or row filter, and one position per projected column. Returns 1, or 0 for a row that
   * is not visible. The columns of {@code state} must be open for this chunked group.
   */
  /** The shared decoded segments of this group's column chunks, one slot per column. */
  SegmentCache segmentCache() {
    return segments;
  }

  int lookup(NodeGroupScanState state, int rowIdxInChunk, long startNodeOffset, DataChunk output) {
    int[] positions = state.positionScratch(1);
    if (visibility.visiblePositions(rowIdxInChunk, 1, positions) == 0) {
      state.metrics.recordRowsDroppedByVisibility(1);
      return 0;
    }
    for (int slot = 0; slot < state.columns.length; slot++) {
      decodeSlot(state, slot, positions, 1, startNodeOffset, output);
    }
    return 1;
  }

  /**
   * Late materialization in stages (ScanRowFilter): each stage decodes the slots it reads at the
   * rows that passed the earlier stages, evaluates, and keeps the passing positions in place; the
   * remaining slots then decode only at the survivors, except slots the filter does not emit. When
   * some rows failed, the fixed-width slots decoded so far are compacted to the survivors ({@link
   * DecodedSlotCompaction}) and the other read slots decode again at them, so every vector stays
   * dense and aligned. Returns the surviving row count; zero reads no page of the remaining slots.
   */
  private int decodeFiltered(
      NodeGroupScanState state,
      ScanRowFilter rowFilter,
      int[] positions,
      int visible,
      long startNodeOffset,
      DataChunk output) {
    int[] kept = state.keptScratch(visible);
    boolean[] current = state.currentSlots();
    java.util.Arrays.fill(current, false);
    int count = visible;
    for (int position = 0; position < rowFilter.stages(); position++) {
      int stage = rowFilter.stageAt(position);
      int passing = filterByValidity(state, rowFilter, stage, positions, count, kept);
      if (passing < 0) {
        passing = filterByDictionary(state, rowFilter, stage, positions, count, kept, output);
      }
      if (passing < 0) {
        passing = filterByRanges(state, rowFilter, stage, positions, count, kept);
      }
      if (passing < 0) {
        passing =
            filterStage(state, rowFilter, stage, positions, count, kept, startNodeOffset, output);
      }
      if (passing < 0 || passing > count) {
        throw new IllegalStateException(
            "scan predicates kept " + passing + " of " + count + " rows");
      }
      if (passing == 0) {
        state.metrics.recordRowsDroppedByPredicates(visible);
        return 0;
      }
      if (passing < count) {
        // kept is ascending and kept[i] >= i, so compacting in place never overwrites a later read.
        for (int i = 0; i < passing; i++) {
          positions[i] = positions[kept[i]];
        }
        DecodedSlotCompaction.compact(
            output, current, state.columns.length, kept, count, passing, state.metrics);
        count = passing;
      }
    }
    state.metrics.recordRowsDroppedByPredicates(visible - count);
    for (int slot = 0; slot < state.columns.length; slot++) {
      if (!current[slot] && rowFilter.emits(slot)) {
        if (rowFilter.reads(slot)) {
          output.vector(slot).resetForBatch(0);
        }
        decodeSlot(state, slot, positions, count, startNodeOffset, output);
      }
    }
    return count;
  }

  /**
   * Stage {@code stage} through its slots: decodes each slot it reads that does not hold the
   * current rows, then evaluates it over rows {@code [0, count)}.
   */
  private int filterStage(
      NodeGroupScanState state,
      ScanRowFilter rowFilter,
      int stage,
      int[] positions,
      int count,
      int[] kept,
      long startNodeOffset,
      DataChunk output) {
    boolean[] current = state.currentSlots();
    for (int slot = 0; slot < state.columns.length; slot++) {
      if (rowFilter.reads(stage, slot) && !current[slot]) {
        // A UTF-8 vector appends only from its cursor, so a re-decoded slot restarts empty.
        output.vector(slot).resetForBatch(0);
        decodeSlot(state, slot, positions, count, startNodeOffset, output);
        current[slot] = true;
      }
    }
    output.selectAll(count);
    for (int slot = 0; slot < state.columns.length; slot++) {
      if (current[slot]) {
        output.vector(slot).setBaseAndCount(0, count);
      }
    }
    return rowFilter.filter(stage, output, count, kept);
  }

  /**
   * Stage {@code stage} by its slot's validity alone when it is a null test ({@link
   * ScanRowFilter#nullTestSlot}) of a stored column whose slot does not hold the current rows: no
   * value is decoded, and the slot stays stale. Returns -1 when the stage takes another path.
   */
  private static int filterByValidity(
      NodeGroupScanState state,
      ScanRowFilter rowFilter,
      int stage,
      int[] positions,
      int count,
      int[] kept) {
    int slot = rowFilter.nullTestSlot(stage);
    if (slot < 0 || state.currentSlots()[slot] || state.columns[slot] == null) {
      return -1;
    }
    int passing =
        state.columns[slot].keepByValidity(positions, count, kept, rowFilter.keepsNulls(stage));
    rowFilter.countRows(stage, count, passing);
    return passing;
  }

  /**
   * Stage {@code stage} once per distinct dictionary value when it is a dictionary stage over a
   * string column whose slot does not hold the current rows: the slot then stays stale and decodes
   * again at the survivors. Returns -1 when the stage takes the row path.
   */
  private static int filterByDictionary(
      NodeGroupScanState state,
      ScanRowFilter rowFilter,
      int stage,
      int[] positions,
      int count,
      int[] kept,
      DataChunk output) {
    int slot = rowFilter.dictionarySlot(stage);
    if (slot < 0 || state.currentSlots()[slot]) {
      return -1;
    }
    Column column = state.columns[slot];
    if (column == null || !column.dictionaryStrings()) {
      return -1;
    }
    int passing =
        column.filterByDictionary(
            positions,
            count,
            kept,
            state.dictionaryVerdicts(stage, rowFilter.stages()),
            rowFilter,
            stage,
            output,
            slot);
    if (passing >= 0) {
      rowFilter.countRows(stage, count, passing);
    }
    return passing;
  }

  /**
   * Stage {@code stage} on the stored bytes of its string slot's values when it has a {@link
   * ScanRowFilter#rangePredicate byte-range form} and the slot does not hold the current rows: the
   * values are not copied, and the slot stays stale and decodes again at the survivors if anything
   * reads it later. Returns -1 when the stage takes the row path.
   */
  private static int filterByRanges(
      NodeGroupScanState state,
      ScanRowFilter rowFilter,
      int stage,
      int[] positions,
      int count,
      int[] kept) {
    int slot = rowFilter.dictionarySlot(stage);
    if (slot < 0 || state.currentSlots()[slot]) {
      return -1;
    }
    StringRangePredicate predicate = rowFilter.rangePredicate(stage);
    Column column = state.columns[slot];
    if (predicate == null || column == null || !column.dictionaryStrings()) {
      return -1;
    }
    int passing = column.filterByRanges(positions, count, kept, predicate);
    rowFilter.countRows(stage, count, passing);
    return passing;
  }

  /**
   * Drops rows whose segment statistics prove the pushed predicates irrelevant; pure metadata, no
   * page reads.
   */
  private int dropIrrelevantSegments(NodeGroupScanState state, int[] positions, int count) {
    for (int slot = 0; slot < state.columns.length; slot++) {
      ColumnPredicateSet predicates = state.predicates[slot];
      if (predicates.isEmpty()) {
        continue;
      }
      int kept =
          state.columns[slot].keepRelevantSegments(predicates, positions, count, state.metrics);
      if (kept != count) {
        state.metrics.recordRowsDroppedByPredicates(count - kept);
      }
      count = kept;
      if (count == 0) {
        return 0;
      }
    }
    return count;
  }

  /** Keeps, in place, only positions whose absolute node offset is masked. */
  private static int intersectMask(
      int[] positions, int count, long startNodeOffset, SemiMask mask) {
    // Offsets past the mask's domain are unmasked, as in the native range intersection. Positions
    // are ascending and unique, so a first-to-last span of count - 1 is a run.
    if (count > 0 && positions[count - 1] - positions[0] == count - 1) {
      return mask.retainMaskedRun(positions, positions[0], count, startNodeOffset);
    }
    return mask.retainMasked(positions, count, startNodeOffset);
  }

  /**
   * Decodes the surviving rows of every projected column into the output chunk vectors. The
   * internal-ID column is written as table-ID and offset struct-of-arrays buffers with no object
   * per row: the constant table ID in one pass, and the offsets as {@code start + i} in a counted
   * loop when the positions are one contiguous run, the common case of a scan without deletions or
   * filters. An unread internal-ID slot is not written.
   */
  private void decodeSlot(
      NodeGroupScanState state,
      int slot,
      int[] positions,
      int count,
      long startNodeOffset,
      DataChunk output) {
    ValueVector vector = output.vector(slot);
    if (state.columnIds[slot] == NodeTable.UNREAD_ID_COLUMN_ID) {
      return;
    }
    if (state.columnIds[slot] == NodeTable.INTERNAL_ID_COLUMN_ID) {
      VectorView ids = vector.openWriteView(0, count);
      MemorySegment tableIds = ids.tableIds();
      MemorySegment offsets = ids.idOffsets();
      long base = (long) ids.base() << 3;
      long tableId = state.tableId;
      for (int i = 0; i < count; i++) {
        tableIds.set(NativeLayouts.LE_LONG, base + ((long) i << 3), tableId);
      }
      // Positions are ascending and unique, so a first-to-last span of count - 1 is a run.
      if (positions[count - 1] - positions[0] == count - 1) {
        long first = startNodeOffset + positions[0];
        for (int i = 0; i < count; i++) {
          offsets.set(NativeLayouts.LE_LONG, base + ((long) i << 3), first + i);
        }
      } else {
        for (int i = 0; i < count; i++) {
          offsets.set(
              NativeLayouts.LE_LONG, base + ((long) i << 3), startNodeOffset + positions[i]);
        }
      }
      return;
    }
    if (state.columnIds[slot] == NodeTable.ABSENT_COLUMN_ID) {
      // A property this table does not store reads as null in every row (native
      // INVALID_COLUMN_ID); the caller installed the vector in the shared output layout.
      StructColumn.nullRows(vector, 0, count);
      return;
    }
    state.columns[slot].scan(positions, count, vector);
  }
}
