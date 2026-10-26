package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Constant-time scope residency: random-order removal, order preservation, and slot reuse. */
class ResidentSlotsTest {

  @Test
  @Timeout(30)
  void randomOrderRemovalKeepsRegistrationOrder() {
    int count = 50_000;
    ResidentSlots<Integer> slots = new ResidentSlots<>();
    int[] slotOf = new int[count];
    List<Integer> residents = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      Integer resident = i;
      residents.add(resident);
      slotOf[i] = slots.add(resident);
    }
    List<Integer> removalOrder = new ArrayList<>(residents);
    Collections.shuffle(removalOrder, new Random(15));
    for (int i = 0; i < count / 2; i++) {
      Integer resident = removalOrder.get(i);
      assertTrue(slots.remove(slotOf[resident], resident));
      assertFalse(slots.remove(slotOf[resident], resident), "a second removal is a no-op");
    }
    List<Integer> expected = new ArrayList<>(removalOrder.subList(count / 2, count));
    Collections.sort(expected);
    assertEquals(expected, slots.inRegistrationOrder());
    for (int i = count / 2; i < count; i++) {
      Integer resident = removalOrder.get(i);
      assertTrue(slots.remove(slotOf[resident], resident));
    }
    assertEquals(0, slots.size());
    assertEquals(List.of(), slots.inRegistrationOrder());
  }

  @Test
  void freedSlotsAreReusedAndStaleSlotsAreIgnored() {
    ResidentSlots<String> slots = new ResidentSlots<>();
    int a = slots.add("a");
    int b = slots.add("b");
    assertTrue(slots.remove(a, "a"));
    int c = slots.add("c");
    assertEquals(a, c, "the freed slot is reused");
    assertFalse(slots.remove(a, "a"), "a stale slot now holding another resident is untouched");
    assertEquals(List.of("b", "c"), slots.inRegistrationOrder());
    slots.clear();
    assertFalse(slots.remove(b, "b"), "removal after clear is a no-op");
    assertEquals(0, slots.size());
  }

  @Test
  @Timeout(60)
  void removalCostGrowsLinearly() {
    long small = bestRemovalNanos(50_000);
    long large = bestRemovalNanos(400_000);
    // Eight times the residents: linear work is about 8x, quadratic about 64x.
    assertTrue(
        large < Math.max(small, 1_000_000L) * 24,
        "removing 400,000 residents took " + large + " ns, 50,000 took " + small + " ns");
  }

  private static long bestRemovalNanos(int count) {
    Integer[] residents = new Integer[count];
    for (int i = 0; i < count; i++) {
      residents[i] = i;
    }
    int[] order = new int[count];
    for (int i = 0; i < count; i++) {
      order[i] = i;
    }
    Random random = new Random(count);
    for (int i = count - 1; i > 0; i--) {
      int j = random.nextInt(i + 1);
      int swap = order[i];
      order[i] = order[j];
      order[j] = swap;
    }
    long best = Long.MAX_VALUE;
    for (int round = 0; round < 3; round++) {
      ResidentSlots<Integer> slots = new ResidentSlots<>();
      int[] slotOf = new int[count];
      for (int i = 0; i < count; i++) {
        slotOf[i] = slots.add(residents[i]);
      }
      long start = System.nanoTime();
      for (int i = 0; i < count; i++) {
        int resident = order[i];
        slots.remove(slotOf[resident], residents[resident]);
      }
      best = Math.min(best, System.nanoTime() - start);
      assertEquals(0, slots.size());
    }
    return best;
  }
}
