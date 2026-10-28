package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The W0 core: validates one read-only WAL artifact and reports everything the pinned {@code
 * v0.21.1} format confirms - the header and checksum mode, every physically valid frame with its
 * decoded record or typed opaque payload, the end offset of the last fully validated commit, the
 * checkpoint status, and the suffix classification - without mutating anything and without implying
 * replay, recovery, shadow handling, or writes.
 *
 * <p>The scan is two-pass per object: each frame is checksum-validated by the bounded cursor before
 * its payload is decoded in a second bounded pass. The first untrusted boundary stops the scan;
 * bytes beyond it are never reinterpreted or resynchronized. A checkpoint marker is accepted only
 * as the final complete record, exactly like the native dry replay.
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

  /** Inspects one active or frozen WAL artifact read-only and returns the validated report. */
  public static Report inspect(Path walFile) {
    requireWalPath(walFile);
    PlatformSupport.requireSupported();
    try (WalInput input = WalInput.open(walFile)) {
      return inspect(input);
    }
  }

  private static void requireWalPath(Path walFile) {
    Path fileName = walFile.getFileName();
    String name = fileName == null ? "" : fileName.toString();
    if (!name.endsWith(".wal") && !name.endsWith(".wal.checkpoint")) {
      throw new FormatException(
          "unsupported WAL artifact path "
              + walFile
              + "; v0.21.1 active and frozen artifacts end in .wal or .wal.checkpoint");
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
          header.torn() ? SuffixClass.TORN : SuffixClass.CORRUPT,
          0,
          size,
          List.of(header.diagnostic()));
    }
    List<Entry> entries = new ArrayList<>();
    long lastCommitEnd = 0;
    long trustedEnd = 0;
    long lastValidatedEnd = 0;
    WalRecord.Checkpoint checkpoint = null;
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
        // The envelope is valid but the type code is not defined by v0.21.1; the payload is
        // never reinterpreted.
        entries.add(
            Entry.failed(
                frame, "record type code " + frame.typeCode() + " is not defined by v0.21.1"));
        suffix = SuffixClass.CORRUPT;
        firstAffected = frame.startOffset();
        failureCode = "UNKNOWN_RECORD_TYPE";
        failureDetail = cursor.stop().map(Stop -> Stop.detail()).orElse("unknown record type");
        break;
      }
      if (checkpoint != null) {
        suffix = SuffixClass.CORRUPT;
        // The misplaced marker is the affected object: it is the record that violates the
        // pinned only-final placement rule.
        firstAffected = checkpoint.frame().startOffset();
        failureCode = "CHECKPOINT_NOT_FINAL";
        failureDetail =
            "the checkpoint marker at offset "
                + checkpoint.frame().startOffset()
                + " is followed by another complete record";
        break;
      }
      Entry entry = decodeEntry(input, frame);
      entries.add(entry);
      if (entry.support() == PayloadSupport.FAILED) {
        // The frame is named and its failed decode diagnosed; bytes beyond it are untrusted.
        suffix = SuffixClass.CORRUPT;
        firstAffected = frame.startOffset();
        failureCode = "MALFORMED_PAYLOAD";
        failureDetail = entry.diagnostic();
        break;
      }
      lastValidatedEnd = frame.endOffset();
      if (entry.record() instanceof WalRecord.Commit commit) {
        lastCommitEnd = commit.frame().endOffset();
        trustedEnd = lastCommitEnd;
      } else if (entry.record() instanceof WalRecord.Checkpoint checkpointRecord) {
        checkpoint = checkpointRecord;
        trustedEnd = checkpointRecord.frame().endOffset();
      }
    }
    if (suffix == SuffixClass.CLEAN && checkpoint == null && lastValidatedEnd > lastCommitEnd) {
      // Complete validated records exist after the last commit without a later commit.
      suffix = SuffixClass.UNCOMMITTED;
      firstAffected = lastCommitEnd;
    }
    long extent = firstAffected >= 0 ? size - firstAffected : 0;
    CheckpointStatus checkpointStatus =
        checkpoint == null ? CheckpointStatus.NONE : CheckpointStatus.FINAL;
    if ("CHECKPOINT_NOT_FINAL".equals(failureCode)) {
      checkpointStatus = CheckpointStatus.NON_FINAL;
    }
    List<String> diagnostics = new ArrayList<>();
    if (header.failed()) {
      diagnostics.add(header.diagnostic());
    }
    if (failureCode != null) {
      diagnostics.add(failureCode + ": " + failureDetail);
    }
    return new Report(
        size,
        header.header(),
        List.copyOf(entries),
        lastCommitEnd,
        trustedEnd,
        checkpointStatus,
        suffix,
        firstAffected,
        extent,
        List.copyOf(diagnostics));
  }

  private static Entry decodeEntry(WalInput input, WalFrame frame) {
    boolean decodePrimitiveValues = frame.payloadLength() <= MAX_DECODED_PAYLOAD_BYTES;
    try {
      WalRecord record = WalPayloadDecoder.decode(frame, input, decodePrimitiveValues);
      if (hasWholeOpaqueBody(record)) {
        return Entry.opaque(
            frame,
            record,
            "record body is outside the " + CapabilityLevel.W0.publishedName() + " semantic scope");
      }
      if (hasOpaqueVector(record)) {
        return Entry.partial(
            frame,
            record,
            decodePrimitiveValues
                ? "record contains fixture-backed typed opaque value vectors"
                : "primitive materialization is capped at "
                    + MAX_DECODED_PAYLOAD_BYTES
                    + " payload bytes; vectors were grammar-validated as typed opaque data");
      }
      return Entry.decoded(frame, record);
    } catch (FormatException e) {
      return Entry.failed(frame, e.getMessage());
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

  /** How the artifact tail is classified, pinned to the native recovery boundaries. */
  public enum SuffixClass {
    /** Every validated record is inside a committed transaction or the WAL is empty. */
    CLEAN,
    /** Complete validated records follow the last commit without a later commit. */
    UNCOMMITTED,
    /** EOF interrupts the header, a frame, or its checksum. */
    TORN,
    /** Checksum mismatch, impossible length, unknown type, or malformed content. */
    CORRUPT
  }

  /** The checkpoint marker position classification. */
  public enum CheckpointStatus {
    /** No checkpoint marker among the validated records. */
    NONE,
    /** The final complete validated record is the checkpoint marker. */
    FINAL,
    /** A checkpoint marker is followed by another record (a corrupt placement). */
    NON_FINAL
  }

  /** One validated frame and its payload support status. */
  public record Entry(WalFrame frame, PayloadSupport support, WalRecord record, String diagnostic) {

    static Entry decoded(WalFrame frame, WalRecord record) {
      return new Entry(frame, PayloadSupport.DECODED, record, null);
    }

    static Entry partial(WalFrame frame, WalRecord record, String diagnostic) {
      return new Entry(frame, PayloadSupport.PARTIAL, record, diagnostic);
    }

    static Entry opaque(WalFrame frame, WalRecord record, String diagnostic) {
      return new Entry(frame, PayloadSupport.OPAQUE, record, diagnostic);
    }

    static Entry failed(WalFrame frame, String diagnostic) {
      return new Entry(frame, PayloadSupport.FAILED, null, diagnostic);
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
    /** The payload violates the pinned grammar; a diagnostic names the violation. */
    FAILED
  }

  /**
   * One inspection result. Field order here is the stable JSON field order of the renderer; values
   * are copies, so the report owns no buffers, channels, or leases.
   */
  public record Report(
      long fileSizeBytes,
      WalHeader header,
      List<Entry> records,
      long lastCommitEndOffset,
      long trustedEndOffset,
      CheckpointStatus checkpoint,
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
          SuffixClass.CLEAN,
          -1,
          0,
          List.of());
    }

    public Report {
      records = List.copyOf(records);
      diagnostics = List.copyOf(diagnostics);
    }

    /** Whether the artifact carries a decodable header (false for an empty WAL). */
    public boolean hasHeader() {
      return header != null;
    }
  }
}
