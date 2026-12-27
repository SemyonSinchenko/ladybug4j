package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.util.List;
import org.junit.jupiter.api.Test;

class IndexContractTest {

  @Test
  void declarationAndStorageValuesHaveContentEquality() {
    IndexInfo left = new IndexInfo("_PK", "HASH", 7, List.of(0), List.of(2), true, true);
    IndexInfo right = new IndexInfo("_PK", "HASH", 7, List.of(0), List.of(2), true, true);
    assertEquals(left, right);
    assertEquals(left.hashCode(), right.hashCode());
    assertNotEquals(left, new IndexInfo("_PK", "HASH", 7, List.of(1), List.of(2), true, true));
    assertEquals(
        new IndexStorageInfo.Hash(4, -1),
        new IndexStorageInfo.Hash(4, NativeFormat.INVALID_PAGE_IDX));
    assertEquals(new IndexStorageInfo.Art(9, 2, 100), new IndexStorageInfo.Art(9, 2, 100));
    assertEquals(
        new IndexStorageEntry("tree", PageRange.exact(3), 100),
        new IndexStorageEntry("tree", PageRange.exact(3), 100));
    byte[] bytes = {1, 2};
    IndexStorageInfo.Opaque opaque = new IndexStorageInfo.Opaque("MYSTERY", bytes);
    bytes[0] = 9;
    assertEquals(1, opaque.bytes()[0]);
  }

  @Test
  void malformedKnownStorageShapesAreRejected() {
    assertThrows(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException.class,
        () -> new IndexStorageInfo.Hash(-1, 4));
    assertThrows(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException.class,
        () -> new IndexStorageInfo.Art(2, 1, 4097));
    assertThrows(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException.class,
        () -> new IndexStorageEntry("bad", PageRange.exact(0), 8192));
    assertThrows(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException.class,
        () -> new IndexStorageInfo.Hash(0, -1));
    assertThrows(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException.class,
        () -> new IndexStorageInfo.Hash(4, 0));
    assertThrows(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException.class,
        () -> new IndexStorageInfo.Art(0, 1, 3));
    assertThrows(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException.class,
        () -> new IndexStorageEntry("bad", PageRange.exact(0), 0));
  }
}
