package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every committed fixture tree fits in one page, so this test builds a synthetic v0.22.1-grammar
 * ART tree that spans two pages: a root with {@value #CHILDREN} single-leaf children for INT64 keys
 * whose encoded first byte is the edge. Several child nodes straddle the page boundary, so
 * equality, range, and validation must continue reads on the next tree page.
 */
class ArtIndexMultiPageTest {

  private static final int CHILDREN = 250;
  private static final int TREE_START_PAGE = 1;
  private static final int TREE_PAGES = 2;
  private static final long CARDINALITY = 1000;

  @Test
  void treeSpanningTwoPagesLoadsAndTraverses(@TempDir Path tempDir) throws IOException {
    byte[] tree = buildTree();
    assertTrue(tree.length > NativeFormat.PAGE_SIZE, "the tree must cross a page boundary");
    assertTrue(tree.length <= TREE_PAGES * NativeFormat.PAGE_SIZE);
    byte[] file = new byte[4 * NativeFormat.PAGE_SIZE];
    System.arraycopy(tree, 0, file, TREE_START_PAGE * NativeFormat.PAGE_SIZE, tree.length);
    Path path = tempDir.resolve("art-two-pages");
    Files.write(path, file);

    IndexInfo info = new IndexInfo("synthetic", "ART", 0, List.of(0), List.of(2), false, true);
    IndexStorageInfo.Art storageInfo =
        new IndexStorageInfo.Art(TREE_START_PAGE, TREE_PAGES, tree.length);
    MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("art-two-pages", ScopeRole.QUERY);
        PageFile pages = PageFile.open(path);
        IndexReadContext context = new IndexReadContext(governor)) {
      IndexMetrics loadMetrics = new IndexMetrics();
      ArtIndex index =
          ArtIndexLoader.load(
              info, storageInfo, IndexKeyEncoding.INT64, CARDINALITY, pages, scope, loadMetrics);
      assertTrue(loadMetrics.snapshot().pagesRead() >= TREE_PAGES, "validation reads both pages");

      long[] out = new long[4];
      try (ValueVector key = IndexStoreSmokeTest.longVector(governor, scope, 0)) {
        for (int edge = 0; edge < CHILDREN; edge++) {
          key.setLong(0, keyForEdge(edge));
          assertEquals(
              1, index.lookupAll(key, 0, out, out.length, StorageIndex.Visibility.all(), context));
          assertEquals(edge, out[0], "edge " + edge);
        }
        key.setLong(0, keyForEdge(CHILDREN));
        assertEquals(
            0, index.lookupAll(key, 0, out, out.length, StorageIndex.Visibility.all(), context));
      }

      long[] all = new long[CHILDREN + 1];
      int count =
          index.scanRange(
              null,
              -1,
              true,
              null,
              -1,
              true,
              all,
              all.length,
              StorageIndex.Visibility.all(),
              context);
      assertEquals(CHILDREN, count);
      assertFalse(context.truncated());
      long[] expected = new long[CHILDREN];
      Arrays.setAll(expected, i -> i);
      assertArrayEquals(expected, Arrays.copyOf(all, count));

      try (ValueVector lower = IndexStoreSmokeTest.longVector(governor, scope, keyForEdge(100));
          ValueVector upper = IndexStoreSmokeTest.longVector(governor, scope, keyForEdge(200))) {
        long[] slice = new long[CHILDREN];
        int sliced =
            index.scanRange(
                lower,
                0,
                true,
                upper,
                0,
                false,
                slice,
                slice.length,
                StorageIndex.Visibility.all(),
                context);
        long[] expectedSlice = new long[100];
        Arrays.setAll(expectedSlice, i -> 100 + i);
        assertArrayEquals(expectedSlice, Arrays.copyOf(slice, sliced));

        int capped =
            index.scanRange(
                lower, 0, true, upper, 0, false, slice, 10, StorageIndex.Visibility.all(), context);
        assertEquals(10, capped);
        assertTrue(context.truncated());
      }
      assertEquals(0, pages.outstandingLeases());
    }
  }

  /** The INT64 value whose sign-flipped big-endian encoding is {@code [edge, 0, 0, ..., 0]}. */
  private static long keyForEdge(int edge) {
    return ((long) edge << 56) ^ Long.MIN_VALUE;
  }

  /**
   * Root: empty prefix, no offsets, {@value #CHILDREN} children. Child for edge {@code e}: a
   * seven-byte zero prefix (the rest of the key), one offset {@code e}, no children.
   */
  private static byte[] buildTree() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeVarUint(out, 0);
    writeVarUint(out, 0);
    writeVarUint(out, CHILDREN);
    for (int edge = 0; edge < CHILDREN; edge++) {
      ByteArrayOutputStream child = new ByteArrayOutputStream();
      writeVarUint(child, 7);
      child.writeBytes(new byte[7]);
      writeVarUint(child, 1);
      writeVarUint(child, edge);
      writeVarUint(child, 0);
      byte[] childBytes = child.toByteArray();
      out.write(edge);
      long size = childBytes.length;
      for (int i = 0; i < 8; i++) {
        out.write((int) (size >>> (8 * i)) & 0xFF);
      }
      out.writeBytes(childBytes);
    }
    return out.toByteArray();
  }

  private static void writeVarUint(ByteArrayOutputStream out, long value) {
    long remaining = value;
    while (remaining >= 0x80) {
      out.write((int) (remaining & 0x7F) | 0x80);
      remaining >>>= 7;
    }
    out.write((int) remaining);
  }
}
