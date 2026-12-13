package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * codegen/kernel-emitter "Build-time generated interpreter kernels", scenario "No class per
 * overload": one generated class per operation family, its own loops per overload, and at most one
 * synthetic switch-map class beside a family class.
 */
class GeneratedKernelClassesTest {

  @Test
  void everyOverloadRunsItsOwnLoopsInItsFamilyClass() throws ReflectiveOperationException {
    Map<String, Class<?>> families = new HashMap<>();
    Set<String> loops = new HashSet<>();
    int overloads = 0;
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (descriptor.definition().isNone()) {
        continue;
      }
      Kernel kernel = GeneratedKernels.lookup(descriptor, new long[descriptor.constants().size()]);
      Class<?> family = kernel.getClass();
      assertTrue(family.getSimpleName().endsWith("Kernels"), family.getName());
      Class<?> previous = families.putIfAbsent(descriptor.implementation().name(), family);
      assertTrue(
          previous == null || previous == family,
          descriptor.implementation() + " spans " + previous + " and " + family);
      assertTrue(loops.add(StructuralKernelAbiTest.loops(kernel)), descriptor.toString());
      overloads++;
    }
    assertEquals(overloads, loops.size());
    assertTrue(families.size() < overloads / 3, families.size() + " families");
  }

  @Test
  void eachFamilyHasAtMostOneSwitchMapClass() {
    // A family switches over the selection form of another class, so javac gives it one synthetic
    // switch-map class; a class per overload would give one per overload.
    Set<Class<?>> families = new HashSet<>();
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (!descriptor.definition().isNone()) {
        families.add(
            GeneratedKernels.lookup(descriptor, new long[descriptor.constants().size()])
                .getClass());
      }
    }
    for (Class<?> family : families) {
      assertThrows(
          ClassNotFoundException.class,
          () -> Class.forName(family.getName() + "$2", false, family.getClassLoader()),
          family.getSimpleName() + " has a second synthetic class");
    }
  }
}
