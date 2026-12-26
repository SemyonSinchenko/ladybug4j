package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBody;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The totality flag of kernel descriptors: dense kernel loops evaluate a total kernel on unselected
 * and null lanes, so no fallible definition may ever be marked total.
 */
class KernelTotalityTest {

  @Test
  void noFallibleDefinitionIsMarkedTotal() throws ClassNotFoundException {
    int total = 0;
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (!descriptor.total()) {
        continue;
      }
      total++;
      String name = descriptor.implementation() + " " + descriptor.inputTypes();
      assertEquals(ErrorBehavior.NEVER, descriptor.errorBehavior(), name);
      KernelMethod definition = descriptor.definition();
      List<String> methods =
          descriptor.wideOutput()
              ? List.of(definition.method() + "Low", definition.method() + "High")
              : List.of(definition.method());
      Class<?> owner =
          Class.forName(
              "io.github.semyonsinchenko.ladybug4j.function.kernel." + definition.owner());
      for (String method : methods) {
        KernelBody body = KernelBodies.body(definition.owner(), method);
        assertFalse(body.fallible(), name + " has a fallible body");
        for (Method candidate : owner.getMethods()) {
          assertFalse(
              candidate.getName().equals(method + "Failure"),
              name + " has a failure companion " + method + "Failure");
        }
        String text = body.statements() + " " + body.resultExpression();
        assertFalse(text.contains("/"), name + " divides: " + text);
        assertFalse(text.contains("%"), name + " takes a remainder: " + text);
      }
    }
    assertTrue(total > 50, "only " + total + " total kernels");
  }

  @Test
  void comparisonsAreTotalAndCheckedArithmeticIsNot() {
    assertTrue(kernel("LESS_THAN", PhysicalTypeId.INT64).total());
    assertTrue(kernel("EQUALS", PhysicalTypeId.DOUBLE).total());
    assertFalse(kernel("ADD", PhysicalTypeId.INT64).total(), "checked addition can overflow");
    assertFalse(kernel("DIVIDE", PhysicalTypeId.INT64).total(), "division can fail");
    assertFalse(kernel("DIVIDE", PhysicalTypeId.DOUBLE).total(), "division is never dense");
  }

  @Test
  void aFallibleBodyCannotBeMarkedTotal() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new KernelBody(
                "ArithmeticDefinitions",
                "add",
                List.of("long", "long", "ErrorSink"),
                List.of("left", "right", "errors"),
                "long",
                "",
                "left + right",
                true,
                true,
                true));
  }

  private static KernelDescriptor kernel(String implementation, PhysicalTypeId type) {
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (descriptor.implementation().name().equals(implementation)
          && descriptor.inputTypes().equals(List.of(type, type))) {
        return descriptor;
      }
    }
    throw new AssertionError("no " + implementation + " " + type + " kernel");
  }
}
