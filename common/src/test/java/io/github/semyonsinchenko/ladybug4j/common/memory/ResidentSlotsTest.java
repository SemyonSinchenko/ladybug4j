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

  /**
   * Removal cost is structural, not timed: a removal is decided by the given slot alone, so it is
   * constant time by construction. A resident passed with a slot other than its own is not found
   * even though it is registered, which an implementation that searched would do.
   */
  @Test
  void removalLooksOnlyAtTheGivenSlot() {
    int count = 1_000;
    ResidentSlots<Integer> slots = new ResidentSlots<>();
    Integer[] residents = new Integer[count];
    int[] slotOf = new int[count];
    boolean[] slotTaken = new boolean[count];
    for (int i = 0; i < count; i++) {
      residents[i] = i;
      slotOf[i] = slots.add(residents[i]);
      assertTrue(slotOf[i] >= 0 && slotOf[i] < count, "slots are dense: " + slotOf[i]);
      assertFalse(slotTaken[slotOf[i]], "each resident has its own slot");
      slotTaken[slotOf[i]] = true;
    }
    for (int i = 0; i < count; i++) {
      int otherSlot = slotOf[(i + 1) % count];
      assertFalse(slots.remove(otherSlot, residents[i]), "a foreign slot is never searched past");
      assertFalse(slots.remove(-1, residents[i]));
      assertFalse(slots.remove(count, residents[i]));
    }
    assertEquals(count, slots.size(), "no misdirected removal changed the table");
    for (int i = count - 1; i >= 0; i--) {
      assertTrue(slots.remove(slotOf[i], residents[i]));
    }
    assertEquals(0, slots.size());
  }
}
