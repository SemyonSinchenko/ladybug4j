package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.storage.LocalFiles;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The W0 core: validates one read-only WAL artifact and reports everything the pinned {@code
 * v0.22.1} format confirms - the header and checksum mode, every physically valid frame with its
 * decoded record or typed opaque payload, the end offset of the last fully validated commit, the
 * checkpoint status, and the suffix classification - without mutating anything and without implying
 * replay, recovery, shadow handling, or writes.
 *
 * <p>The scan is two-pass per object: each frame is checksum-validated by the bounded cursor before
 * its payload is decoded in a second bounded pass. The first untrusted boundary stops the scan;
 * bytes beyond it are never reinterpreted or resynchronized. Classification follows the native
 * {@code WALReplayer::dryReplay}: a checkpoint marker may be followed by any records (a checkpoint
 * that ran while a reader pinned the WAL), every marker offset is reported, and the replay boundary
 * is the end of the last commit or checkpoint marker over the whole file.
 *
 * <p>Compatibility is qualified: the report names W0 and its prerequisite F0 scope and makes no
 * recovery claim. An empty artifact is reported as a clean empty WAL, matching the native open path
 * that treats an empty WAL as nothing to replay.
 *
 * <p>Lifetime: one inspection run ({@code EXECUTION_GLOBAL}); the report outlives it as immutable
 * metadata ({@code IMMUTABLE_PLAN}) and owns no channel, lease, or buffer.
 */
public final class WalInspector {

  /** The only compatibility level this inspector reports. */
  public static final String COMPATIBILITY_LEVEL = CapabilityLevel.W0.publishedName();

  /** The prerequisite format-inspection level the WAL claims build on. */
  public static final String PREREQUISITE_LEVEL = CapabilityLevel.F0.publishedName();

  /** Payloads above this bound stay framed and checksummed but are not semantically decoded. */
  static final int MAX_DECODED_PAYLOAD_BYTES = 8 * 1024 * 1024;

  private WalInspector() {}

  /**
   * Inspects one active or frozen local WAL artifact read-only and returns the validated report.
   */
  public static Report inspect(Path walFile) {
    return inspect(LocalFiles.INSTANCE, walFile.toString());
  }

  /**
   * Inspects the active or frozen WAL artifact at {@code location}, read through {@code bytes}, and
   * returns the validated report.
   */
  public static Report inspect(ByteSourceProvider bytes, String location) {
    requireWalLocation(location);
    PlatformSupport.requireSupported();
    try (WalInput input = WalInput.open(bytes, location)) {
      return inspect(input);
    }
  }

  private static void requireWalLocation(String location) {
    if (!location.endsWith(".wal") && !location.endsWith(".wal.checkpoint")) {
      throw new FormatException(
          "unsupported WAL artifact path "
              + location
              + "; v0.22.1 active and frozen artifacts end in .wal or .wal.checkpoint");
    }
  }

  /** Inspects the already-opened artifact; the input is closed exactly once by the caller. */
  static Report inspect(WalInput input) {
    long size = input.sizeBytes();
    if (size == 0) {
      return Report.empty(size);
    }
    HeaderState header = readHeader(input, size);
    if (header.failed()) {
      // The header object is untrusted, so no following byte is interpreted at all. EOF inside
      // the header object is a torn tail; invalid header bytes are corruption.
      return new Report(
          size,
          header.header(),
          List.of(),
          0,
          0,
          CheckpointStatus.NONE,
          List.of(),
          -1,
          header.torn() ? SuffixClass.TORN : SuffixClass.CORRUPT,
          0,
          size,
          List.of(header.diagnostic()));
    }
    List<Entry> entries = new ArrayList<>();
    List<Long> checkpointOffsets = new ArrayList<>();
    long lastCommitEnd = 0;
    long replayBoundary = 0;
    long lastCheckpointEnd = -1;
    long lastValidatedEnd = 0;
    boolean lastRecordIsCheckpoint = false;
    WalFrame.Cursor cursor = WalFrame.Cursor.afterHeader(input, header.header());
    SuffixClass suffix = SuffixClass.CLEAN;
    long firstAffected = -1;
    String failureCode = null;
    String failureDetail = null;
    while (true) {
      WalFrame frame;
      try {
        frame = cursor.next();
      } catch (FormatException e) {
        suffix = SuffixClass.CORRUPT;
        firstAffected = cursor.nextOffset();
        failureCode = "SCAN_FAILED";
        failureDetail = e.getMessage();
        break;
      }
      if (frame == null) {
        var stop = cursor.stop();
        if (stop.isPresent()) {
          var stopped = stop.get();
          suffix =
              switch (stopped.kind()) {
                case TRUNCATED_HEADER, TRUNCATED_FRAME, TRUNCATED_CHECKSUM -> SuffixClass.TORN;
                case IMPOSSIBLE_RECORD_LENGTH, CHECKSUM_MISMATCH, EMPTY_BODY, UNKNOWN_RECORD_TYPE ->
                    SuffixClass.CORRUPT;
              };
          firstAffected = stopped.offset();
          failureCode = stopped.kind().name();
          failureDetail = stopped.detail();
        }
        break;
      }
      if (frame.checksummed() && !frame.checksumValid()) {
        // Physical validity precedes semantic type dispatch. The checksum-failed object is named
        // but never decoded or trusted.
        entries.add(Entry.failed(frame, "stored checksum does not cover the frame bytes"));
        suffix = SuffixClass.CORRUPT;
        firstAffected = frame.startOffset();
        failureCode = "CHECKSUM_MISMATCH";
        failureDetail = "stored checksum does not cover the frame bytes";
        break;
      }
      if (frame.type().isEmpty()) {
        // The envelope is valid but the type code is not defined by v0.22.1; the payload is
        // never reinterpreted.
        entries.add(
            Entry.failed(
                frame, "record type code " + frame.typeCode() + " is not defined by v0.22.1"));
        suffix = SuffixClass.CORRUPT;
        firstAffected = frame.startOffset();
        failureCode = "UNKNOWN_RECORD_TYPE";
        failureDetail = cursor.stop().map(Stop -> Stop.detail()).orElse("unknown record type");
        break;
      }
      Decoding decoding = decodeEntry(input, frame);
      Entry entry = decoding.entry();
      if (entry.record() instanceof WalRecord.Checkpoint checkpoint
          && Long.compareUnsigned(
                  checkpoint.bundleFormatVersion(),
                  WalRecord.Checkpoint.PINNED_BUNDLE_FORMAT_VERSION)
              > 0) {
        // Native recovery refuses a later checkpoint bundle; the marker is valid, but its bundle
        // is outside the pinned format.
        String detail =
            "the checkpoint marker at offset "
                + frame.startOffset()
                + " declares checkpoint bundle format version "
                + Long.toUnsignedString(checkpoint.bundleFormatVersion())
                + "; v0.22.1 writes version "
                + WalRecord.Checkpoint.PINNED_BUNDLE_FORMAT_VERSION;
        entry = Entry.unsupported(frame, checkpoint, entry.trailer(), detail);
        decoding = new Decoding(entry, "UNSUPPORTED_CHECKPOINT_FORMAT");
      }
      entries.add(entry);
      if (entry.support() == PayloadSupport.FAILED
          || entry.support() == PayloadSupport.UNSUPPORTED) {
        // The frame is named and its failure diagnosed; bytes beyond it are untrusted.
        suffix =
            entry.support() == PayloadSupport.FAILED
                ? SuffixClass.CORRUPT
                : SuffixClass.UNSUPPORTED;
        firstAffected = frame.startOffset();
        failureCode = decoding.failureCode();
        failureDetail = entry.diagnostic();
        break;
      }
      lastValidatedEnd = frame.endOffset();
      lastRecordIsCheckpoint = false;
      if (entry.record() instanceof WalRecord.Commit commit) {
        lastCommitEnd = commit.frame().endOffset();
        replayBoundary = lastCommitEnd;
      } else if (entry.record() instanceof WalRecord.Checkpoint checkpoint) {
        checkpointOffsets.add(checkpoint.frame().startOffset());
        lastCheckpointEnd = checkpoint.frame().endOffset();
        replayBoundary = lastCheckpointEnd;
        lastRecordIsCheckpoint = true;
      }
    }
    if (suffix == SuffixClass.CLEAN && lastValidatedEnd > replayBoundary) {
      // Complete validated records follow the last commit or checkpoint marker.
      suffix = SuffixClass.UNCOMMITTED;
      firstAffected = replayBoundary;
    }
    long extent = firstAffected >= 0 ? size - firstAffected : 0;
    CheckpointStatus checkpointStatus;
    if (checkpointOffsets.isEmpty()) {
      checkpointStatus = CheckpointStatus.NONE;
    } else if (lastRecordIsCheckpoint) {
      checkpointStatus = CheckpointStatus.FINAL;
    } else {
      checkpointStatus = CheckpointStatus.MID_FILE;
    }
    List<String> diagnostics = new ArrayList<>();
    if (failureCode != null) {
      diagnostics.add(failureCode + ": " + failureDetail);
    }
    return new Report(
        size,
        header.header(),
        List.copyOf(entries),
        lastCommitEnd,
        replayBoundary,
        checkpointStatus,
        List.copyOf(checkpointOffsets),
        lastCheckpointEnd,
        suffix,
        firstAffected,
        extent,
        List.copyOf(diagnostics));
  }

  /** One frame's entry plus the stable diagnostic code when the entry stops the scan. */
  private record Decoding(Entry entry, String failureCode) {}

  private static Decoding decodeEntry(WalInput input, WalFrame frame) {
    boolean decodePrimitiveValues = frame.payloadLength() <= MAX_DECODED_PAYLOAD_BYTES;
    try {
      WalPayloadDecoder.Decoded decoded =
          WalPayloadDecoder.decode(frame, input, decodePrimitiveValues);
      WalRecord record = decoded.record();
      OwnerCatalogTrailer trailer = decoded.trailer();
      if (hasWholeOpaqueBody(record)) {
        return new Decoding(
            Entry.opaque(
                frame,
                record,
                trailer,
                "record body is outside the "
                    + CapabilityLevel.W0.publishedName()
                    + " semantic scope"),
            null);
      }
      if (hasOpaqueVector(record)) {
        return new Decoding(
            Entry.partial(
                frame,
                record,
                trailer,
                decodePrimitiveValues
                    ? "record contains fixture-backed typed opaque value vectors"
                    : "primitive materialization is capped at "
                        + MAX_DECODED_PAYLOAD_BYTES
                        + " payload bytes; vectors were grammar-validated as typed opaque data"),
            null);
      }
      return new Decoding(Entry.decoded(frame, record, trailer), null);
    } catch (WalPayloadDecoder.RecordFault fault) {
      Entry entry =
          fault.kind().unsupported()
              ? Entry.unsupported(frame, null, null, fault.getMessage())
              : Entry.failed(frame, fault.getMessage());
      return new Decoding(entry, fault.kind().name());
    } catch (FormatException e) {
      return new Decoding(Entry.failed(frame, e.getMessage()), "MALFORMED_PAYLOAD");
    }
  }

  private static boolean hasWholeOpaqueBody(WalRecord record) {
    return record instanceof WalRecord.CreateCatalogEntry
        || record instanceof WalRecord.CreateIndex
        || record instanceof WalRecord.AlterTableEntry;
  }

  private static boolean hasOpaqueVector(WalRecord record) {
    return switch (record) {
      case WalRecord.TableInsertion insertion -> hasOpaqueVector(insertion.vectors());
      case WalRecord.NodeDeletion deletion -> !deletion.pkVector().decoded();
      case WalRecord.NodeUpdate update -> !update.propertyVector().decoded();
      case WalRecord.RelDeletion deletion ->
          !deletion.srcNodeVector().decoded()
              || !deletion.dstNodeVector().decoded()
              || !deletion.relIdVector().decoded();
      case WalRecord.RelDetachDelete deletion -> !deletion.srcNodeVector().decoded();
      case WalRecord.RelUpdate update ->
          !update.srcNodeVector().decoded()
              || !update.dstNodeVector().decoded()
              || !update.relIdVector().decoded()
              || !update.propertyVector().decoded();
      case WalRecord.BeginTransaction _,
          WalRecord.Commit _,
          WalRecord.Checkpoint _,
          WalRecord.CopyTable _,
          WalRecord.CreateCatalogEntry _,
          WalRecord.CreateIndex _,
          WalRecord.DropCatalogEntry _,
          WalRecord.AlterTableEntry _,
          WalRecord.UpdateSequence _,
          WalRecord.UpdateSequenceNamed _,
          WalRecord.LoadExtension _ ->
          false;
    };
  }

  private static boolean hasOpaqueVector(List<SerializedValueVector> vectors) {
    for (SerializedValueVector vector : vectors) {
      if (!vector.decoded()) {
        return true;
      }
    }
    return false;
  }

  private static HeaderState readHeader(WalInput input, long size) {
    if (size < WalHeader.NATIVE_CONTENT_BYTES) {
      return HeaderState.torn(
          "TRUNCATED_HEADER: file holds "
              + size
              + " of "
              + WalHeader.NATIVE_CONTENT_BYTES
              + " header content bytes");
    }
    byte[] content = input.read(0, WalHeader.NATIVE_CONTENT_BYTES);
    WalHeader header;
    try {
      header = WalHeader.decode(FormatReader.over(content));
    } catch (FormatException e) {
      return HeaderState.corrupt("INVALID_HEADER: " + e.getMessage());
    }
    if (header.checksumsEnabled()) {
      if (size < WalHeader.width(true)) {
        return HeaderState.tornWith(
            header,
            "TRUNCATED_HEADER: file holds "
                + size
                + " of "
                + WalHeader.width(true)
                + " header bytes including the checksum word");
      }
      byte[] stored = input.read(WalHeader.NATIVE_CONTENT_BYTES, WalHeader.CHECKSUM_WORD_BYTES);
      long expected = 0;
      for (int i = WalHeader.CHECKSUM_WORD_BYTES - 1; i >= 0; i--) {
        expected = (expected << 8) | (stored[i] & 0xFFL);
      }
      if (WalChecksum.compute(content) != expected) {
        return HeaderState.corruptWith(
            header,
            "CHECKSUM_MISMATCH: the header checksum does not "
                + "cover its stored word; records beyond the header are untrusted");
      }
    }
    return HeaderState.valid(header);
  }

  /** The decoded header plus its validation outcome. */
  private record HeaderState(WalHeader header, boolean failed, boolean torn, String diagnostic) {

    static HeaderState valid(WalHeader header) {
      return new HeaderState(header, false, false, null);
    }

    static HeaderState torn(String diagnostic) {
      return new HeaderState(null, true, true, diagnostic);
    }

    static HeaderState corrupt(String diagnostic) {
      return new HeaderState(null, true, false, diagnostic);
    }

    static HeaderState tornWith(WalHeader header, String diagnostic) {
      return new HeaderState(header, true, true, diagnostic);
    }

    static HeaderState corruptWith(WalHeader header, String diagnostic) {
      return new HeaderState(header, true, false, diagnostic);
    }
  }

  /**
   * The {@code v0.22.1} owner-catalog trailer of one record ({@code
   * WALRecord::serializeWithLength}): a {@code u64} name length plus the name bytes, written after
   * the record body inside the length-delimited payload, so the frame checksum covers it. The empty
   * name is the main catalog.
   *
   * <p>{@code bodyEnd} is the absolute offset where the record body ends and the trailer begins;
   * the trailer then runs to the frame's payload end. When {@code present} is false the frame ended
   * exactly at {@code bodyEnd}, which native accepts as the main catalog ({@code wal_record.cpp}
   * {@code WALRecord::deserialize}).
   *
   * <p>Lifetime: immutable metadata over one validated frame ({@code IMMUTABLE_PLAN}).
   */
  public record OwnerCatalogTrailer(long bodyEnd, boolean present, String ownerCatalogName) {

    /** Width of the trailer's length field. */
    public static final int LENGTH_BYTES = 8;

    /** The trailer of a frame that ends with its body: no trailer bytes, main catalog. */
    static OwnerCatalogTrailer absent(long bodyEnd) {
      return new OwnerCatalogTrailer(bodyEnd, false, "");
    }

    /** The eight-zero-byte trailer that names the main catalog. */
    static OwnerCatalogTrailer mainCatalog(long bodyEnd) {
      return new OwnerCatalogTrailer(bodyEnd, true, "");
    }

    /** Whether the record belongs to the main catalog (an empty or absent owner name). */
    public boolean isMainCatalog() {
      return ownerCatalogName.isEmpty();
    }
  }

  /** How the artifact tail is classified, pinned to the native recovery boundaries. */
  public enum SuffixClass {
    /** Every validated record ends at the replay boundary, or the WAL is empty. */
    CLEAN,
    /** Complete validated records follow the last commit or checkpoint marker. */
    UNCOMMITTED,
    /** EOF interrupts the header, a frame, or its checksum. */
    TORN,
    /** Checksum mismatch, impossible length, unknown type, or malformed content. */
    CORRUPT,
    /**
     * Valid native content outside W0 stops the scan: an attached-catalog record with an opaque
     * body, or a checkpoint bundle format newer than the pinned one.
     */
    UNSUPPORTED
  }

  /** Where the checkpoint markers among the validated records sit. */
  public enum CheckpointStatus {
    /** No checkpoint marker among the validated records. */
    NONE,
    /** The final complete validated record is a checkpoint marker. */
    FINAL,
    /**
     * Later records follow the last checkpoint marker, as a checkpoint taken while a reader pinned
     * the WAL leaves them.
     */
    MID_FILE
  }

  /**
   * One validated frame, its payload support status, and the owner-catalog trailer of its record.
   * {@code record} and {@code trailer} are null when the payload was not decoded; a checkpoint
   * marker with a later bundle format keeps both.
   */
  public record Entry(
      WalFrame frame,
      PayloadSupport support,
      WalRecord record,
      OwnerCatalogTrailer trailer,
      String diagnostic) {

    static Entry decoded(WalFrame frame, WalRecord record, OwnerCatalogTrailer trailer) {
      return new Entry(frame, PayloadSupport.DECODED, record, trailer, null);
    }

    static Entry partial(
        WalFrame frame, WalRecord record, OwnerCatalogTrailer trailer, String diagnostic) {
      return new Entry(frame, PayloadSupport.PARTIAL, record, trailer, diagnostic);
    }

    static Entry opaque(
        WalFrame frame, WalRecord record, OwnerCatalogTrailer trailer, String diagnostic) {
      return new Entry(frame, PayloadSupport.OPAQUE, record, trailer, diagnostic);
    }

    static Entry unsupported(
        WalFrame frame, WalRecord record, OwnerCatalogTrailer trailer, String diagnostic) {
      return new Entry(frame, PayloadSupport.UNSUPPORTED, record, trailer, diagnostic);
    }

    static Entry failed(WalFrame frame, String diagnostic) {
      return new Entry(frame, PayloadSupport.FAILED, null, null, diagnostic);
    }
  }

  /** How much of one frame's payload W0 interprets. */
  public enum PayloadSupport {
    /** The payload decoded into its {@link WalRecord} variant. */
    DECODED,
    /**
     * Fixed fields decoded, with one or more typed value bodies retained as bounded opaque data.
     */
    PARTIAL,
    /** The record body belongs to a later-stage surface and stays bounded and opaque. */
    OPAQUE,
    /** The record is valid native content outside W0; a diagnostic names it. */
    UNSUPPORTED,
    /** The payload violates the pinned grammar; a diagnostic names the violation. */
    FAILED
  }

  /**
   * One inspection result. Field order here is the stable JSON field order of the renderer; values
   * are copies, so the report owns no buffers, channels, or leases.
   *
   * <p>{@code replayBoundaryOffset} is the end of the last commit or checkpoint marker, whichever
   * comes later (native {@code offsetDeserialized}). {@code checkpointOffsets} lists every
   * checkpoint marker's start offset in file order; {@code lastCheckpointEndOffset} is the end of
   * the last one, or -1 without a marker. {@code firstAffectedOffset} is -1 for a clean tail.
   */
  public record Report(
      long fileSizeBytes,
      WalHeader header,
      List<Entry> records,
      long lastCommitEndOffset,
      long replayBoundaryOffset,
      CheckpointStatus checkpoint,
      List<Long> checkpointOffsets,
      long lastCheckpointEndOffset,
      SuffixClass suffix,
      long firstAffectedOffset,
      long availableExtent,
      List<String> diagnostics) {

    static Report empty(long sizeBytes) {
      return new Report(
          sizeBytes,
          null,
          List.of(),
          0,
          0,
          CheckpointStatus.NONE,
          List.of(),
          -1,
          SuffixClass.CLEAN,
          -1,
          0,
          List.of());
    }

    public Report {
      records = List.copyOf(records);
      checkpointOffsets = List.copyOf(checkpointOffsets);
      diagnostics = List.copyOf(diagnostics);
    }

    /** Whether the artifact carries a decodable header (false for an empty WAL). */
    public boolean hasHeader() {
      return header != null;
    }
  }
}
