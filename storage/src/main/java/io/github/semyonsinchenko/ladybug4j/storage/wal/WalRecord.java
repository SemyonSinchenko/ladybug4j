package io.github.semyonsinchenko.ladybug4j.storage.wal;

import java.util.List;

/**
 * The immutable native-shaped model of one decoded {@code v0.22.1} WAL record. The sealed hierarchy
 * carries exactly the variants the pinned release defines; every variant exposes its {@link
 * WalFrame} byte ranges plus only the fields the pinned source and the fixture corpus establish.
 * Catalog, index, and alter-table payloads stay bounded opaque bodies: W0 never decodes them. The
 * owner-catalog trailer every record carries is reported next to the record ({@link
 * WalInspector.OwnerCatalogTrailer}).
 *
 * <p>Downstream code handles every variant through one exhaustive {@link Visitor}; the scanner
 * itself dispatches directly on the record type. There are no factories, mutable DTO mirrors, or
 * reflection-based handlers.
 *
 * <p>Lifetime: immutable metadata over one validated frame ({@code IMMUTABLE_PLAN}).
 */
public sealed interface WalRecord {

  /** The validated frame this record was decoded from. */
  WalFrame frame();

  /** The native record type. */
  WalRecordType type();

  /** Hands the record to the one exhaustive visitor. */
  <T> T accept(Visitor<T> visitor);

  /** Opens a transaction. Body: the type byte only. */
  record BeginTransaction(WalFrame frame) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.BEGIN_TRANSACTION_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitBeginTransaction(this);
    }
  }

  /** Commits the open transaction. Body: the type byte only. */
  record Commit(WalFrame frame) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.COMMIT_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitCommit(this);
    }
  }

  /**
   * The checkpoint marker. Body: u64 bundleFormatVersion ({@code CheckpointRecord}). A marker may
   * be followed by later records when the checkpoint ran while a reader pinned the WAL.
   */
  record Checkpoint(WalFrame frame, long bundleFormatVersion) implements WalRecord {
    /** The checkpoint bundle format version {@code v0.22.1} writes ({@code WAL.h}). */
    public static final long PINNED_BUNDLE_FORMAT_VERSION = 2;

    @Override
    public WalRecordType type() {
      return WalRecordType.CHECKPOINT_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitCheckpoint(this);
    }
  }

  /** Logged for a table copy. Body: u64 tableID. */
  record CopyTable(WalFrame frame, long tableId) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.COPY_TABLE_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitCopyTable(this);
    }
  }

  /**
   * A created catalog entry; the serialized catalog payload stays a bounded opaque body that ends
   * where the owner-catalog trailer begins.
   */
  record CreateCatalogEntry(WalFrame frame, long bodyStart, long bodyEnd) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.CREATE_CATALOG_ENTRY_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitCreateCatalogEntry(this);
    }

    /** The absolute byte range of the opaque serialized catalog entry payload. */
    public long opaqueLength() {
      return bodyEnd - bodyStart;
    }
  }

  /** A created index; the catalog entry, index info, and tree bytes stay a bounded opaque body. */
  record CreateIndex(WalFrame frame, long bodyStart, long bodyEnd) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.CREATE_INDEX_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitCreateIndex(this);
    }

    /** The absolute byte range of the opaque serialized index payload. */
    public long opaqueLength() {
      return bodyEnd - bodyStart;
    }
  }

  /** A dropped catalog entry. Body: u64 entryID + u8 entry type code. */
  record DropCatalogEntry(WalFrame frame, long entryId, int entryTypeCode) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.DROP_CATALOG_ENTRY_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitDropCatalogEntry(this);
    }
  }

  /**
   * An alter-table operation; the bound alter info (including the {@code v0.22.1} {@code u64
   * addedRelTableOID}) stays a bounded opaque body that ends where the owner-catalog trailer
   * begins.
   */
  record AlterTableEntry(WalFrame frame, long bodyStart, long bodyEnd) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.ALTER_TABLE_ENTRY_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitAlterTableEntry(this);
    }

    /** The absolute byte range of the opaque serialized alter payload. */
    public long opaqueLength() {
      return bodyEnd - bodyStart;
    }
  }

  /**
   * A sequence advanced by {@code kCount} steps, the unnamed variant {@code v0.22.1} still reads.
   * Body: u64 sequenceID + u64 kCount.
   */
  record UpdateSequence(WalFrame frame, long sequenceId, long kCount) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.UPDATE_SEQUENCE_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitUpdateSequence(this);
    }
  }

  /**
   * A named sequence advanced by {@code kCount} steps; {@code v0.22.1} writers log this variant.
   * Body: u64 sequenceID + u64 kCount + u64-length sequence name.
   */
  record UpdateSequenceNamed(WalFrame frame, long sequenceId, long kCount, String sequenceName)
      implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.UPDATE_SEQUENCE_NAMED_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitUpdateSequenceNamed(this);
    }
  }

  /**
   * Rows inserted into one table. Body: u64 tableID, u8 tableType, u64 numRows, u32 vector count,
   * then that many serialized value vectors.
   */
  record TableInsertion(
      WalFrame frame,
      long tableId,
      int tableTypeCode,
      long numRows,
      List<SerializedValueVector> vectors)
      implements WalRecord {
    public TableInsertion {
      vectors = List.copyOf(vectors);
    }

    @Override
    public WalRecordType type() {
      return WalRecordType.TABLE_INSERTION_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitTableInsertion(this);
    }
  }

  /** One node deleted. Body: u64 tableID, u64 nodeOffset, one serialized value vector (PK). */
  record NodeDeletion(WalFrame frame, long tableId, long nodeOffset, SerializedValueVector pkVector)
      implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.NODE_DELETION_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitNodeDeletion(this);
    }
  }

  /** One node property updated. Body: u64 tableID, u32 columnID, u64 nodeOffset, one vector. */
  record NodeUpdate(
      WalFrame frame,
      long tableId,
      int columnId,
      long nodeOffset,
      SerializedValueVector propertyVector)
      implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.NODE_UPDATE_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitNodeUpdate(this);
    }
  }

  /** Relationship deletions. Body: u64 tableID plus source, destination, and rel-ID vectors. */
  record RelDeletion(
      WalFrame frame,
      long tableId,
      SerializedValueVector srcNodeVector,
      SerializedValueVector dstNodeVector,
      SerializedValueVector relIdVector)
      implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.REL_DELETION_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitRelDeletion(this);
    }
  }

  /** Detach delete. Body: u64 tableID, u8 direction code, one source vector. */
  record RelDetachDelete(
      WalFrame frame, long tableId, int directionCode, SerializedValueVector srcNodeVector)
      implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.REL_DETACH_DELETE_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitRelDetachDelete(this);
    }
  }

  /** One relationship property updated. Body: u64 tableID, u32 columnID, four vectors. */
  record RelUpdate(
      WalFrame frame,
      long tableId,
      int columnId,
      SerializedValueVector srcNodeVector,
      SerializedValueVector dstNodeVector,
      SerializedValueVector relIdVector,
      SerializedValueVector propertyVector)
      implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.REL_UPDATE_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitRelUpdate(this);
    }
  }

  /** A loaded extension path. Body: u64-length UTF-8 path. */
  record LoadExtension(WalFrame frame, String path) implements WalRecord {
    @Override
    public WalRecordType type() {
      return WalRecordType.LOAD_EXTENSION_RECORD;
    }

    @Override
    public <T> T accept(Visitor<T> visitor) {
      return visitor.visitLoadExtension(this);
    }
  }

  /** The one exhaustive visitor over every {@code v0.22.1} record variant. */
  interface Visitor<T> {
    T visitBeginTransaction(BeginTransaction record);

    T visitCommit(Commit record);

    T visitCheckpoint(Checkpoint record);

    T visitCopyTable(CopyTable record);

    T visitCreateCatalogEntry(CreateCatalogEntry record);

    T visitCreateIndex(CreateIndex record);

    T visitDropCatalogEntry(DropCatalogEntry record);

    T visitAlterTableEntry(AlterTableEntry record);

    T visitUpdateSequence(UpdateSequence record);

    T visitUpdateSequenceNamed(UpdateSequenceNamed record);

    T visitTableInsertion(TableInsertion record);

    T visitNodeDeletion(NodeDeletion record);

    T visitNodeUpdate(NodeUpdate record);

    T visitRelDeletion(RelDeletion record);

    T visitRelDetachDelete(RelDetachDelete record);

    T visitRelUpdate(RelUpdate record);

    T visitLoadExtension(LoadExtension record);
  }
}
