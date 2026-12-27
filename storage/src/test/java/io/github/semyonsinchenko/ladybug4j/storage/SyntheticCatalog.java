package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Builds a minimal synthetic version-49 database whose catalog stream is authored in the test: one
 * page-zero header plus one catalog page carrying all ten sets. Used where no native fixture can
 * express a case (case-variant duplicate names), and as the synthesized set-by-set fixture of task
 * 1.2.
 */
final class SyntheticCatalog {

  /** The INT64(INT64, INTERNAL) type frame bytes used by the synthetic properties. */
  private static final char[] INT64_TYPE = {(char) 23, (char) 2, (char) 0};

  private SyntheticCatalog() {}

  /** A database whose tables set declares the case-variant duplicate entries "Foo" and "foo". */
  static byte[] databaseWithDuplicateEntryNames() {
    return database(
        set(
            2,
            2,
            entry(CatalogEntryTags.NODE_TABLE, "Foo", 0)
                + entry(CatalogEntryTags.NODE_TABLE, "foo", 1)));
  }

  /** A database whose tables set holds one valid node entry. */
  static byte[] databaseWithOneNodeEntry() {
    return database(set(1, 1, entry(CatalogEntryTags.NODE_TABLE, "Thing", 0)));
  }

  /**
   * A database whose one node entry declares two properties whose names differ only by case ("ID"
   * and "id"); column IDs stay dense, so only the duplicate-name validation can reject it.
   */
  static byte[] databaseWithDuplicatePropertyNames() {
    StringBuilder entry = new StringBuilder();
    entry.append((char) CatalogEntryTags.NODE_TABLE);
    entry.append(u64(6)).append("Answer");
    entry.append(u64(0));
    entry.append((char) 0); // hasParent
    entry.append(u64(0)); // comment
    entry.append(u32(2)).append(u32(2)); // nextColumnID, nextPropertyID
    entry.append(u64(2)); // two definitions
    entry.append(definition(0, "ID", INT64_TYPE, 0));
    entry.append(definition(1, "id", INT64_TYPE, 1));
    entry.append(u64(2)); // column mappings
    entry.append(u32(0)).append(u32(0));
    entry.append(u32(1)).append(u32(1));
    entry.append(nodeTableTail(false, false, 0, 0, "", 0));
    return database(set(1, 1, entry.toString()));
  }

  /**
   * A database whose one rel-group entry declares an inner relationship table whose source and
   * destination node table IDs (99) resolve to nothing in the snapshot.
   */
  static byte[] databaseWithUnresolvableRelEndpoint() {
    StringBuilder rel = new StringBuilder();
    rel.append((char) CatalogEntryTags.REL_GROUP);
    rel.append(u64(5)).append("edges");
    rel.append(u64(0));
    rel.append((char) 0); // hasParent
    rel.append(u64(0)); // comment
    rel.append(u32(2)).append(u32(1)); // nextColumnID (column 0 = neighbor ID), nextPropertyID
    rel.append(u64(1)); // one definition
    rel.append(definition(0, "_id", INT64_TYPE, 1));
    rel.append(u64(1)); // column mappings: property 0 -> column 1 (rel _ID)
    rel.append(u32(0)).append(u32(1));
    rel.append((char) 0).append((char) 0); // src/dst multiplicity MANY
    rel.append((char) 2); // storage direction BOTH
    rel.append(u64(0)); // storage
    rel.append((char) 0); // hasScanFunction
    rel.append(u64(1)); // one inner info
    rel.append(u64(99)).append(u64(99)).append(u64(1)); // src, dst, rel-table OID
    rel.append((char) 0).append((char) 0); // per-info multiplicities
    rel.append((char) 0); // storage format
    rel.append((char) 0); // csrSortedByDest
    rel.append(u64(0)); // csr change epoch
    return database(set(1, 1, rel.toString()));
  }

  /**
   * A database with a HASH-partitioned parent (one child table ID, no list keys) and the matching
   * partition-child entry; the exact version-49 partition frames must decode as placeholders.
   */
  static byte[] databaseWithPartitionedTable() {
    StringBuilder parent = new StringBuilder();
    parent.append((char) CatalogEntryTags.NODE_TABLE);
    parent.append(u64(8)).append("BigTable");
    parent.append(u64(0));
    parent.append((char) 0); // hasParent
    parent.append(nodeTablePrefix());
    parent.append(nodeTableTail(true, false, 0, 0, "", 0));
    StringBuilder child = new StringBuilder();
    child.append((char) CatalogEntryTags.NODE_TABLE);
    child.append(u64(11)).append("BigTable.ch");
    child.append(u64(1));
    child.append((char) 0); // hasParent
    child.append(nodeTablePrefix());
    child.append(nodeTableTail(false, true, 0, 1, "", 0));
    return database(set(2, 2, parent.toString() + child));
  }

  /**
   * A database with one plain node table {@code Ext} whose payload declares native storage format
   * {@code storageFormat}.
   */
  static byte[] databaseWithStorageFormat(int storageFormat) {
    StringBuilder entry = new StringBuilder();
    entry.append((char) CatalogEntryTags.NODE_TABLE);
    entry.append(u64(3)).append("Ext");
    entry.append(u64(0));
    entry.append((char) 0); // hasParent
    entry.append(nodeTablePrefix());
    entry.append(nodeTableTail(false, false, 0, 0, "", storageFormat));
    return database(set(1, 1, entry.toString()));
  }

  /**
   * A database with a LIST-partitioned parent mapping encoded key {@code "k1"} to child 2, an
   * unkeyed initial child 1, and a keyed child 2 carrying its copy of the parent's key.
   */
  static byte[] databaseWithListPartitionedTable() {
    StringBuilder parent = new StringBuilder();
    parent.append((char) CatalogEntryTags.NODE_TABLE);
    parent.append(u64(4)).append("Part");
    parent.append(u64(0));
    parent.append((char) 0); // hasParent
    parent.append(nodeTablePrefix());
    parent.append(u64(2)).append("id"); // primary key name
    parent.append(u64(0)); // sorted-by properties
    parent.append((char) 0); // csr
    parent.append(u64(0)); // csr change epoch
    parent.append(u64(0)); // storage
    parent.append((char) 0); // storage format
    parent.append((char) 1); // partitioned
    parent.append((char) 2); // method: LIST
    parent.append(u64(2)).append("id"); // partition column name
    parent.append(u32(0)); // partition column ID
    parent.append(u64(2)); // numPartitions
    parent.append(u64(2)).append(u64(1)).append(u64(2)); // child table IDs 1, 2
    parent.append(u64(1)).append(u64(2)).append("k1").append(u64(2)); // key "k1" -> child 2
    parent.append((char) 0); // not a partition child
    StringBuilder children = new StringBuilder();
    String[] names = {"Part.p0", "Part.p1"};
    String[] keys = {"", "k1"};
    for (int i = 0; i < 2; i++) {
      children.append((char) CatalogEntryTags.NODE_TABLE);
      children.append(u64(names[i].length())).append(names[i]);
      children.append(u64(i + 1));
      children.append((char) 0); // hasParent
      children.append(nodeTablePrefix());
      children.append(nodeTableTail(false, true, 0, i, keys[i], 0));
    }
    return database(set(3, 3, parent.toString() + children));
  }

  /** One property definition with its embedded LITERAL NULL default frame and column mapping. */
  private static String definition(int propertyId, String name, char[] type, int columnId) {
    StringBuilder out = new StringBuilder();
    out.append(u32(propertyId));
    out.append(u64(name.length())).append(name);
    out.append(type);
    out.append(literalNullDefault());
    return out.toString();
  }

  /** The shared table-entry prefix body: one "id" INT64 property mapped to column 0. */
  private static String nodeTablePrefix() {
    StringBuilder out = new StringBuilder();
    out.append(u64(0)); // comment
    out.append(u32(1)).append(u32(1)); // nextColumnID, nextPropertyID
    out.append(u64(1)); // one definition
    out.append(definition(0, "id", INT64_TYPE, 0));
    out.append(u64(1)); // column mappings
    out.append(u32(0)).append(u32(0));
    return out.toString();
  }

  /**
   * The node-table payload after the column map: primary key, empty sorted-by, CSR/storage fields,
   * then the version-49 partitioning and partition-child frames.
   */
  private static String nodeTableTail(
      boolean partitioned,
      boolean partitionChild,
      long parentTableId,
      long partitionIndex,
      String listPartitionKey,
      int storageFormat) {
    StringBuilder out = new StringBuilder();
    out.append(u64(2)).append("id"); // primary key name
    out.append(u64(0)); // sorted-by properties
    out.append((char) 0); // csr
    out.append(u64(0)); // csr change epoch
    out.append(u64(0)); // storage
    out.append((char) storageFormat);
    out.append((char) (partitioned ? 1 : 0));
    if (partitioned) {
      out.append((char) 0); // method: HASH
      out.append(u64(2)).append("id"); // partition column name
      out.append(u32(0)); // partition column ID
      out.append(u64(2)); // numPartitions
      out.append(u64(1)).append(u64(1)); // one child table ID: 1
      out.append(u64(0)); // numListKeys
    }
    out.append((char) (partitionChild ? 1 : 0));
    if (partitionChild) {
      out.append(u64(parentTableId)).append(u64(partitionIndex));
      out.append(u64(listPartitionKey.length())).append(listPartitionKey);
    }
    return out.toString();
  }

  /** A property's default frame: LITERAL NULL exactly as a plain CREATE serializes it. */
  private static String literalNullDefault() {
    StringBuilder out = new StringBuilder();
    out.append((char) 70); // LITERAL
    out.append(u64(0)); // alias
    out.append(u64(4)).append("NULL"); // raw name
    out.append(u64(0)); // children
    out.append((char) 0).append((char) 0).append((char) 0); // value type ANY/ANY/INTERNAL
    out.append((char) 1); // isNull
    out.append(u32(0)); // children size
    return out.toString();
  }

  private static byte[] database(String tablesSet) {
    String stream =
        tablesSet
            + emptySet(0)
            + emptySet(0)
            + emptySet(0)
            + emptySet(0)
            + emptySet(0)
            + emptySet(1L << 63)
            + emptySet(1L << 63)
            + emptySet(1L << 63)
            + emptySet(0);
    byte[] catalogBytes = stream.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    if (catalogBytes.length > NativeFormat.PAGE_SIZE) {
      throw new IllegalArgumentException("synthetic catalog must fit one page");
    }
    byte[] file = new byte[2 * NativeFormat.PAGE_SIZE];
    ByteBuffer header = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
    header.put((byte) 'L').put((byte) 'B').put((byte) 'U').put((byte) 'G');
    header.putLong(NativeFormat.STORAGE_VERSION);
    header.putInt(1); // catalog start page
    header.putInt(1); // catalog pages
    header.putInt(-1); // metadata start: absent
    header.putInt(0); // metadata pages
    header.putLong(0).putLong(0); // database id halves
    header.put((byte) 2); // header format version
    header.putInt(2); // data file pages
    System.arraycopy(catalogBytes, 0, file, NativeFormat.PAGE_SIZE, catalogBytes.length);
    return file;
  }

  private static String set(long nextOid, long entryCount, String entries) {
    return u64(nextOid) + u64(entryCount) + entries;
  }

  private static String emptySet(long nextOid) {
    return u64(nextOid) + u64(0);
  }

  private static String entry(int tag, String name, long oid) {
    StringBuilder out = new StringBuilder();
    out.append((char) tag);
    out.append(u64(name.length())).append(name);
    out.append(u64(oid));
    out.append((char) 0); // hasParent
    if (tag == CatalogEntryTags.NODE_TABLE) {
      out.append(nodeTablePrefix());
      out.append(nodeTableTail(false, false, 0, 0, "", 0));
    }
    return out.toString();
  }

  private static String u64(long value) {
    StringBuilder out = new StringBuilder(8);
    for (int i = 0; i < 8; i++) {
      out.append((char) ((value >>> (8 * i)) & 0xFF));
    }
    return out.toString();
  }

  private static String u32(long value) {
    StringBuilder out = new StringBuilder(4);
    for (int i = 0; i < 4; i++) {
      out.append((char) ((value >>> (8 * i)) & 0xFF));
    }
    return out.toString();
  }
}
