package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import org.junit.jupiter.api.Test;

class PageRangeTest {

  @Test
  void validRangesExposeTheirBounds() {
    PageRange range = new PageRange(17, 1);
    assertEquals(17, range.startPageIdx());
    assertEquals(1, range.numPages());
    assertEquals(18, range.endPageExclusive());
    assertTrue(range.contains(17));
    assertFalse(range.contains(18));
    assertFalse(range.isAbsent());
  }

  @Test
  void absentRangeUsesTheNativeInvalidIndex() {
    PageRange absent = PageRange.absent();
    assertTrue(absent.isAbsent());
    assertEquals(NativeFormat.INVALID_PAGE_IDX, absent.startPageIdx());
    assertEquals(0, absent.numPages());
    assertFalse(absent.contains(0));
    assertEquals("[invalid]", absent.toString());
  }

  @Test
  void subrangesShrinkFromTheFrontLikeTheNativeMethod() {
    PageRange range = new PageRange(10, 5);
    assertEquals(new PageRange(12, 3), range.subrange(2));
    assertEquals(range, range.subrange(0));
    assertEquals(new PageRange(15, 0), range.subrange(5));
    assertThrows(FormatException.class, () -> range.subrange(6));
    assertThrows(FormatException.class, () -> range.subrange(-1));
  }

  @Test
  void impossibleRangesFailDeterministically() {
    assertThrows(FormatException.class, () -> new PageRange(5, -1));
    assertThrows(FormatException.class, () -> new PageRange(NativeFormat.INVALID_PAGE_IDX, 3));
    // Start index beyond the native uint32 width, not the invalid marker itself.
    int beyondWidth = -2;
    assertThrows(FormatException.class, () -> new PageRange(beyondWidth, 1));
  }

  @Test
  void startPlusLengthOverflowFailsBeforeAnyOffsetMath() {
    assertThrows(FormatException.class, () -> new PageRange(0xFFFFFFF0, 0x20));
    assertThrows(FormatException.class, () -> new PageRange(Integer.MAX_VALUE, 2));
    // The largest well-formed range stops exactly at the uint32 boundary.
    assertEquals(
        (long) Integer.MAX_VALUE + 1, new PageRange(Integer.MAX_VALUE, 1).endPageExclusive());
  }

  @Test
  void exactAndToString() {
    assertEquals(new PageRange(7, 1), PageRange.exact(7));
    assertEquals("[7, 8)", PageRange.exact(7).toString());
  }
}
