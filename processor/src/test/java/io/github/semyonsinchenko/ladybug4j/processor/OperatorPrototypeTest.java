package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.HashAggregate;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.HashAggregateScan;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.SimpleAggregate;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.SimpleAggregateScan;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinBuild;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinProbe;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Operator prototypes hold only immutable configuration: every implemented operator class is final
 * with only final instance fields and no static mutable state, and its hash code is a cached field,
 * stable across calls. Per-execution state lives in shared and local states.
 */
class OperatorPrototypeTest {

  static List<Class<?>> operatorClasses() throws ClassNotFoundException {
    List<Class<?>> classes = new ArrayList<>();
    for (SupportEntry entry : ProcessorContracts.all()) {
      Class<?> type = ProcessorPackages.contractClass(entry.contract());
      if (PhysicalOperator.class.isAssignableFrom(type) && !type.isInterface()) {
        classes.add(type);
      }
    }
    // The hash-join and aggregate operators are package-private implementations of the HashJoin
    // and Aggregate contracts.
    classes.add(HashJoinBuild.class);
    classes.add(HashJoinProbe.class);
    classes.add(HashAggregate.class);
    classes.add(HashAggregateScan.class);
    classes.add(SimpleAggregate.class);
    classes.add(SimpleAggregateScan.class);
    return classes;
  }

  @Test
  void everyImplementedOperatorIsAnImmutablePrototype() throws Exception {
    List<Class<?>> classes = operatorClasses();
    assertEquals(32, classes.size(), classes.toString());
    for (Class<?> type : classes) {
      assertTrue(Modifier.isFinal(type.getModifiers()), type + " is final");
      boolean cachedHash = false;
      for (Field field : type.getDeclaredFields()) {
        if (field.isSynthetic()) {
          continue;
        }
        assertTrue(
            Modifier.isFinal(field.getModifiers()), type.getSimpleName() + "." + field.getName());
        cachedHash |= field.getName().equals("hash") && !Modifier.isStatic(field.getModifiers());
      }
      assertTrue(cachedHash, type + " caches its hash code");
    }
  }

  @Test
  void hashCodesAreCachedAndIdentityEqualityHolds() {
    Flatten first =
        new Flatten(3, TestPlans.NumberSource.of(0, 1, 1, SelectionForm.ALL), 0, new int[] {0});
    Flatten second =
        new Flatten(3, TestPlans.NumberSource.of(0, 1, 1, SelectionForm.ALL), 0, new int[] {0});
    assertEquals(first.hashCode(), first.hashCode());
    assertEquals(
        first.hashCode(), second.hashCode(), "the hash derives from the mapper ID and type");
    assertFalse(first.equals(second), "prototypes compare by identity within one plan");
  }
}
