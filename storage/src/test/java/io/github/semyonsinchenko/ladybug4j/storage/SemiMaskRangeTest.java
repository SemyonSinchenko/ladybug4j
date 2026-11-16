package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The allocation-free range test agrees with a per-offset scan over every range and word edge; the
 * point test, the range test, and the count agree on the mask's domain bounds; reads write no
 * field, so scan workers may share an enabled mask.
 */
class SemiMaskRangeTest {

  @Test
  void anyMaskedMatchesAPerOffsetScan() {
    Random random = new Random(160_016L);
    int maxOffset = 199;
    for (int round = 0; round < 20; round++) {
      SemiMask mask = TestSemiMasks.create(maxOffset);
      int bits = round % 5 == 0 ? 0 : 1 + random.nextInt(4);
      for (int i = 0; i < bits; i++) {
        mask.mask(random.nextInt(maxOffset + 1));
      }
      mask.enable();
      for (int start = -2; start <= maxOffset + 2; start++) {
        for (int end = start; end <= maxOffset + 3; end++) {
          boolean expected = false;
          for (int offset = Math.max(0, start); offset < Math.min(end, maxOffset + 1); offset++) {
            expected |= mask.isMasked(offset);
          }
          assertEquals(expected, mask.anyMasked(start, end), "[" + start + ", " + end + ")");
        }
      }
    }
  }

  @Test
  void offsetsAboveTheDomainAreUnmaskedAndCannotBeMarked() {
    SemiMask mask = TestSemiMasks.create(99);
    mask.mask(99);
    assertTrue(mask.isMasked(99));
    assertFalse(mask.isMasked(100), "an offset above the maximum is never masked");
    assertFalse(mask.isMasked(1L << 40));
    assertFalse(mask.anyMasked(100, 200));
    assertThrows(IndexOutOfBoundsException.class, () -> mask.mask(100));
    assertThrows(IndexOutOfBoundsException.class, () -> mask.isMasked(-1));
  }

  @Test
  void theCountFollowsMarksRepeatsAndUnions() {
    SemiMask mask = TestSemiMasks.create(200);
    assertEquals(0, mask.getNumMaskedNodes());
    mask.mask(3);
    mask.mask(3);
    mask.mask(64);
    assertEquals(2, mask.getNumMaskedNodes(), "a repeated mark counts once");
    mask.mask(200);
    assertEquals(3, mask.getNumMaskedNodes(), "a mark after a read is counted");
    SemiMask other = TestSemiMasks.create(200);
    other.mask(64);
    other.mask(65);
    mask.union(other);
    assertEquals(4, mask.getNumMaskedNodes());
  }

  /** The mask's fields, by reflection, so a test can tell whether a call wrote any of them. */
  private static List<Object> fields(SemiMask mask) throws IllegalAccessException {
    List<Object> values = new ArrayList<>();
    for (Field field : SemiMask.class.getDeclaredFields()) {
      if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
        continue;
      }
      field.setAccessible(true);
      Object value = field.get(mask);
      values.add(value instanceof long[] words ? words.clone() : value);
    }
    return values;
  }

  private static void assertSameFields(List<Object> expected, List<Object> actual) {
    assertEquals(expected.size(), actual.size());
    for (int i = 0; i < expected.size(); i++) {
      if (expected.get(i) instanceof long[] words) {
        assertTrue(java.util.Arrays.equals(words, (long[]) actual.get(i)), "words changed");
      } else {
        assertEquals(expected.get(i), actual.get(i), "field " + i + " changed");
      }
    }
  }

  @Test
  void readsWriteNoFieldEvenWhenTheCountIsStale() throws IllegalAccessException {
    SemiMask mask = TestSemiMasks.create(500);
    mask.mask(7);
    mask.mask(300);
    List<Object> before = fields(mask);
    assertEquals(2, mask.getNumMaskedNodes());
    assertTrue(mask.anyMasked(0, 501));
    assertFalse(mask.anyMasked(8, 300));
    assertTrue(mask.isMasked(300));
    assertSameFields(before, fields(mask));
    mask.enable();
    List<Object> enabled = fields(mask);
    assertEquals(2, mask.getNumMaskedNodes());
    assertTrue(mask.anyMasked(300, 301));
    assertSameFields(enabled, fields(mask));
  }

  /**
   * A mask filled by marks and then enabled is read by several threads at once, as scan workers
   * read a merged mask; every reader sees the full count and every masked offset.
   */
  @Test
  @Timeout(60)
  void anEnabledMaskIsReadConsistentlyByConcurrentWorkers() throws Exception {
    SemiMask mask = TestSemiMasks.create((1 << 17) - 1);
    long expected = 0;
    for (long offset = 3; offset < (1 << 17); offset += 97) {
      mask.mask(offset);
      expected++;
    }
    mask.enable();
    long count = expected;
    ExecutorService workers = Executors.newFixedThreadPool(4);
    try {
      List<Future<?>> readers = new ArrayList<>();
      for (int worker = 0; worker < 4; worker++) {
        readers.add(
            workers.submit(
                () -> {
                  for (int round = 0; round < 200; round++) {
                    assertEquals(count, mask.getNumMaskedNodes());
                    for (long start = 0; start < (1 << 17); start += 2048) {
                      assertTrue(mask.anyMasked(start, start + 2048), "range " + start);
                    }
                  }
                }));
      }
      for (Future<?> reader : readers) {
        reader.get(30, TimeUnit.SECONDS);
      }
    } finally {
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
    }
  }
}
