package io.github.semyonsinchenko.ladybug4j.storage.wal;

import java.util.Optional;

/**
 * The stable record-type codes of the Ladybug {@code v0.22.1} {@code WALRecordType} enum ({@code
 * src/include/storage/wal/record/wal_record_base.h}). The native codes are carried explicitly per
 * constant, so declaration order can never change the wire encoding.
 *
 * <p>Code {@code 0} is reserved by the native enum as {@code INVALID_RECORD} and is never carried
 * here: a frame whose body declares it has no valid record type.
 */
public enum WalRecordType {
  BEGIN_TRANSACTION_RECORD(1),
  COMMIT_RECORD(2),
  COPY_TABLE_RECORD(13),
  CREATE_CATALOG_ENTRY_RECORD(14),
  CREATE_INDEX_RECORD(15),
  DROP_CATALOG_ENTRY_RECORD(16),
  ALTER_TABLE_ENTRY_RECORD(17),
  UPDATE_SEQUENCE_RECORD(18),
  UPDATE_SEQUENCE_NAMED_RECORD(19),
  TABLE_INSERTION_RECORD(30),
  NODE_DELETION_RECORD(31),
  NODE_UPDATE_RECORD(32),
  REL_DELETION_RECORD(33),
  REL_DETACH_DELETE_RECORD(34),
  REL_UPDATE_RECORD(35),
  LOAD_EXTENSION_RECORD(100),
  CHECKPOINT_RECORD(254);

  /** The stable native one-byte code. */
  private final int code;

  WalRecordType(int code) {
    this.code = code;
  }

  /** The native one-byte record-type code. */
  public int code() {
    return code;
  }

  /** The record type for a native code, or empty when the code is not defined by v0.22.1. */
  public static Optional<WalRecordType> ofCode(int code) {
    for (WalRecordType type : values()) {
      if (type.code == code) {
        return Optional.of(type);
      }
    }
    return Optional.empty();
  }

  /** The native enum name, also the stable wire-agnostic identifier used in reports. */
  @Override
  public String toString() {
    return name();
  }
}
