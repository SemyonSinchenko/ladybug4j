package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The record-type encodings, the sealed model, and its exhaustive visitor. */
class WalRecordTest {

  /** The stable v0.22.1 codes; a changed row here is a wire-format break. */
  private static final int[][] CODES = {
    {1, 1}, // BEGIN_TRANSACTION_RECORD
    {2, 2}, // COMMIT_RECORD
    {13, 13}, // COPY_TABLE_RECORD
    {14, 14}, // CREATE_CATALOG_ENTRY_RECORD
    {15, 15}, // CREATE_INDEX_RECORD
    {16, 16}, // DROP_CATALOG_ENTRY_RECORD
    {17, 17}, // ALTER_TABLE_ENTRY_RECORD
    {18, 18}, // UPDATE_SEQUENCE_RECORD
    {19, 19}, // UPDATE_SEQUENCE_NAMED_RECORD
    {30, 30}, // TABLE_INSERTION_RECORD
    {31, 31}, // NODE_DELETION_RECORD
    {32, 32}, // NODE_UPDATE_RECORD
    {33, 33}, // REL_DELETION_RECORD
    {34, 34}, // REL_DETACH_DELETE_RECORD
    {35, 35}, // REL_UPDATE_RECORD
    {100, 100}, // LOAD_EXTENSION_RECORD
    {254, 254}, // CHECKPOINT_RECORD
  };

  @Test
  void codesAreExplicitAndIndependentOfDeclarationOrder() {
    WalRecordType[] values = WalRecordType.values();
    for (int i = 0; i < CODES.length; i++) {
      assertEquals(CODES[i][1], values[i].code(), "declaration order drift at " + values[i]);
    }
    for (int[] code : CODES) {
      assertEquals(code[1], WalRecordType.ofCode(code[0]).orElseThrow().code());
    }
  }

  @Test
  void reservedAndUnknownCodesAreAbsent() {
    assertEquals(Optional.empty(), WalRecordType.ofCode(0));
    assertEquals(Optional.empty(), WalRecordType.ofCode(3));
    assertEquals(Optional.empty(), WalRecordType.ofCode(20));
    assertEquals(Optional.empty(), WalRecordType.ofCode(99));
    assertEquals(Optional.empty(), WalRecordType.ofCode(255));
  }

  @Test
  void theVisitorCoversEveryVariantExactlyOnce() {
    WalFrame frame = sampleFrame(WalRecordType.BEGIN_TRANSACTION_RECORD.code());
    List<WalRecord> records =
        List.of(
            new WalRecord.BeginTransaction(frame),
            new WalRecord.Commit(frame),
            new WalRecord.Checkpoint(frame, 2),
            new WalRecord.CopyTable(frame, 7),
            new WalRecord.CreateCatalogEntry(frame, 0, 1),
            new WalRecord.CreateIndex(frame, 0, 1),
            new WalRecord.DropCatalogEntry(frame, 7, 40),
            new WalRecord.AlterTableEntry(frame, 0, 1),
            new WalRecord.UpdateSequence(frame, 3, 5),
            new WalRecord.UpdateSequenceNamed(frame, 3, 5, "seq1"),
            new WalRecord.TableInsertion(frame, 0, 1, 1, List.of()),
            new WalRecord.NodeDeletion(frame, 0, 4, null),
            new WalRecord.NodeUpdate(frame, 0, 1, 4, null),
            new WalRecord.RelDeletion(frame, 0, null, null, null),
            new WalRecord.RelDetachDelete(frame, 0, 0, null),
            new WalRecord.RelUpdate(frame, 0, 1, null, null, null, null),
            new WalRecord.LoadExtension(frame, "ext.so"));
    CountingVisitor visitor = new CountingVisitor();
    for (WalRecord record : records) {
      record.accept(visitor);
    }
    assertEquals(WalRecordType.values().length, visitor.visited.size());
    assertEquals(WalRecordType.values().length, visitor.visited.stream().distinct().count());
    for (WalRecord record : records) {
      assertTrue(frame == record.frame());
      assertNotNull(record.type());
    }
  }

  private static WalFrame sampleFrame(int typeCode) {
    return new WalFrame(25, 42, 33, 34, typeCode, true, true);
  }

  private static final class CountingVisitor implements WalRecord.Visitor<Void> {
    private final List<String> visited = new ArrayList<>();

    @Override
    public Void visitBeginTransaction(WalRecord.BeginTransaction record) {
      visited.add("begin");
      return null;
    }

    @Override
    public Void visitCommit(WalRecord.Commit record) {
      visited.add("commit");
      return null;
    }

    @Override
    public Void visitCheckpoint(WalRecord.Checkpoint record) {
      visited.add("checkpoint");
      return null;
    }

    @Override
    public Void visitCopyTable(WalRecord.CopyTable record) {
      visited.add("copy");
      return null;
    }

    @Override
    public Void visitCreateCatalogEntry(WalRecord.CreateCatalogEntry record) {
      visited.add("create-catalog");
      return null;
    }

    @Override
    public Void visitCreateIndex(WalRecord.CreateIndex record) {
      visited.add("create-index");
      return null;
    }

    @Override
    public Void visitDropCatalogEntry(WalRecord.DropCatalogEntry record) {
      visited.add("drop-catalog");
      return null;
    }

    @Override
    public Void visitAlterTableEntry(WalRecord.AlterTableEntry record) {
      visited.add("alter-table");
      return null;
    }

    @Override
    public Void visitUpdateSequence(WalRecord.UpdateSequence record) {
      visited.add("update-sequence");
      return null;
    }

    @Override
    public Void visitUpdateSequenceNamed(WalRecord.UpdateSequenceNamed record) {
      visited.add("update-sequence-named");
      return null;
    }

    @Override
    public Void visitTableInsertion(WalRecord.TableInsertion record) {
      visited.add("table-insertion");
      return null;
    }

    @Override
    public Void visitNodeDeletion(WalRecord.NodeDeletion record) {
      visited.add("node-deletion");
      return null;
    }

    @Override
    public Void visitNodeUpdate(WalRecord.NodeUpdate record) {
      visited.add("node-update");
      return null;
    }

    @Override
    public Void visitRelDeletion(WalRecord.RelDeletion record) {
      visited.add("rel-deletion");
      return null;
    }

    @Override
    public Void visitRelDetachDelete(WalRecord.RelDetachDelete record) {
      visited.add("rel-detach-delete");
      return null;
    }

    @Override
    public Void visitRelUpdate(WalRecord.RelUpdate record) {
      visited.add("rel-update");
      return null;
    }

    @Override
    public Void visitLoadExtension(WalRecord.LoadExtension record) {
      visited.add("load-extension");
      return null;
    }
  }
}
