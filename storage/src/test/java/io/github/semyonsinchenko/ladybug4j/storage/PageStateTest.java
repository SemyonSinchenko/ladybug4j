package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PageStateTest {

  @Test
  void evictedWordIsEmpty() {
    long word = PageState.EVICTED_WORD;
    assertEquals(PageState.EVICTED, PageState.state(word));
    assertEquals(0, PageState.pinCount(word));
    assertFalse(PageState.referenced(word));
  }

  @Test
  void missClaimIsLoadingWithTheLoadersPin() {
    long word = PageState.loadingClaim();
    assertEquals(PageState.LOADING, PageState.state(word));
    assertEquals(1, PageState.pinCount(word));
    assertFalse(PageState.referenced(word));
    assertEquals(PageState.NO_FRAME, PageState.frame(word));
    long assigned = PageState.loadingInto(12);
    assertEquals(PageState.LOADING, PageState.state(assigned));
    assertEquals(12, PageState.frame(assigned));
    assertEquals(1, PageState.pinCount(assigned));
  }

  @Test
  void loadPublishesAReferencedResidentFrame() {
    long word = PageState.loaded(0xFFFF_FFFE);
    assertEquals(PageState.RESIDENT, PageState.state(word));
    assertEquals(0xFFFF_FFFE, PageState.frame(word));
    assertEquals(1, PageState.pinCount(word));
    assertTrue(PageState.referenced(word));
  }

  @Test
  void pinUnpinAndSecondChanceKeepTheFrame() {
    long word = PageState.unreferenced(PageState.loaded(7));
    assertFalse(PageState.referenced(word));
    long pinned = PageState.pinned(word, 3);
    assertEquals(2, PageState.pinCount(pinned));
    assertTrue(PageState.referenced(pinned), "a pin sets the second-chance bit");
    assertEquals(7, PageState.frame(pinned));
    assertEquals(PageState.RESIDENT, PageState.state(pinned));
    long unpinned = PageState.unpinned(PageState.unpinned(pinned));
    assertEquals(0, PageState.pinCount(unpinned));
    assertEquals(7, PageState.frame(unpinned));
    assertEquals(PageState.RESIDENT, PageState.state(unpinned));
    long cleared = PageState.unreferenced(unpinned);
    assertFalse(PageState.referenced(cleared));
    assertEquals(PageState.RESIDENT, PageState.state(cleared));
  }

  @Test
  void pinCountOverflowFailsDeterministically() {
    long word = PageState.loaded(1);
    for (int pins = 1; pins < PageState.MAX_PINS; pins++) {
      word = PageState.pinned(word, 9);
    }
    assertEquals(PageState.MAX_PINS, PageState.pinCount(word));
    long full = word;
    IllegalStateException overflow =
        assertThrows(IllegalStateException.class, () -> PageState.pinned(full, 9));
    assertTrue(overflow.getMessage().contains("page 9 pin count overflow"));
    assertEquals(PageState.RESIDENT, PageState.state(full));
    assertEquals(1, PageState.frame(full));
  }
}
