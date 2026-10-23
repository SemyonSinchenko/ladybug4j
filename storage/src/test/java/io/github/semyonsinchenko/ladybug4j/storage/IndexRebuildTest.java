package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexRebuildTest {

  @Test
  void duplicateVisiblePrimaryKeysAreRejectedWithoutPublication(@TempDir Path tempDir) {
    SyntheticScanTable table = SyntheticScanTable.named("duplicate-pk");
    SyntheticScanTable.Opened opened =
        table
            .column(
                "id",
                SyntheticScanTable.INT64_TYPE,
                new long[] {1, 1},
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (MemoryScope scope = MemoryScope.create("index-rebuild-dup", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      IndexInfo info = new IndexInfo("_PK", "HASH", 0, List.of(0), List.of(2), true, true);
      assertThrows(
          FormatException.class,
          () ->
              IndexRebuilder.rebuild(
                  info, null, opened.table(), governor, scope, new IndexMetrics()));
      scope.close();
    } finally {
      opened.file().close();
    }
  }
}
