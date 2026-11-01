package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;

/**
 * The data of the native fixture {@code csr-scan/csr-deletes-db} held in memory, transcribed from
 * its committed captures and manifest: twelve {@code del} nodes whose {@code id} equals their
 * offset, and sixteen {@code dr} edges in relationship-offset order, four of them deleted. Live
 * edges come from the {@code dr-fwd-list-*} captures; the manifest's {@code deletedEdges} take the
 * relationship-offset gaps 2, 7, 8, and 11 in manifest order.
 */
public final class CsrDeletesInMemory {

  /** {@code {source, destination, w}} per relationship offset. */
  private static final long[][] EDGES = {
    {0, 1, 1},
    {0, 2, 2},
    {0, 3, 3},
    {0, 4, 4},
    {0, 5, 5},
    {0, 6, 6},
    {0, 7, 7},
    {0, 8, 8},
    {1, 2, 102},
    {1, 3, 103},
    {1, 4, 104},
    {2, 3, 203},
    {3, 4, 304},
    {4, 5, 405},
    {6, 7, 607},
    {6, 8, 608}
  };

  private static final int[] DELETED = {2, 7, 8, 11};

  private CsrDeletesInMemory() {}

  public static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("del", "id", property("id", LogicalTypeId.INT64))
            .rel("dr", "del", "del", property("w", LogicalTypeId.INT64));
    Object[] ids = new Object[12];
    for (int i = 0; i < ids.length; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("del", "id", ids);
    for (long[] edge : EDGES) {
      builder.edge("dr", edge[0], edge[1], edge[2]);
    }
    return InMemoryStorage.of(builder.deletedEdges("dr", DELETED).build());
  }
}
