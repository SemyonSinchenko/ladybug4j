package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.VectorCapability;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The structural kernel ABI: every generated list kernel is a stateless class that receives its
 * borrowed {@link StructuralContext} as an argument. No field may hold a vector, an access, a
 * writer, a comparator, a segment, or a raw address, so no structural authority outlives one call,
 * and each definition and input-type signature resolves to its own generated class.
 */
class StructuralKernelAbiTest {

  private static List<KernelDescriptor> structural() {
    return KernelDescriptors.all().stream()
        .filter(descriptor -> descriptor.capability() == VectorCapability.STRUCTURAL)
        // The lambdas are evaluator orchestration over child kernels, not generated kernels.
        .filter(descriptor -> !descriptor.implementation().isListLambda())
        .toList();
  }

  @Test
  void structuralKernelsHaveNoFieldsAndBorrowTheirContext() throws ReflectiveOperationException {
    List<KernelDescriptor> descriptors = structural();
    assertTrue(descriptors.size() > 40, "structural descriptors: " + descriptors.size());
    for (KernelDescriptor descriptor : descriptors) {
      Class<?> kernel = GeneratedKernels.lookup(descriptor).getClass();
      for (Field field : kernel.getDeclaredFields()) {
        throw new AssertionError(kernel.getSimpleName() + " declares field " + field);
      }
      assertTrue(Modifier.isFinal(kernel.getModifiers()), kernel.getSimpleName());
      Method run =
          kernel.getMethod(
              "run",
              Operand[].class,
              io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector.class,
              io.github.semyonsinchenko.ladybug4j.common.vector.VectorView.class,
              java.lang.foreign.MemorySegment.class,
              int.class,
              RowOutput.class,
              StructuralContext.class,
              SourceRef.class,
              io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink.class);
      assertEquals(int.class, run.getReturnType());
    }
  }

  @Test
  void eachDefinitionSignatureHasItsOwnKernelClass() {
    Map<Class<?>, KernelDescriptor> seen = new HashMap<>();
    for (KernelDescriptor descriptor : structural()) {
      Class<?> kernel = GeneratedKernels.lookup(descriptor).getClass();
      KernelDescriptor previous = seen.put(kernel, descriptor);
      // Overloads sharing one definition (LIST_CREATION and ARRAY_VALUE) share its batch loop;
      // the output shape comes from the evaluator's borrowed writer, not from the class.
      if (previous != null
          && !(previous.definition().equals(descriptor.definition())
              && previous.inputTypes().equals(descriptor.inputTypes()))) {
        throw new AssertionError(
            kernel.getSimpleName()
                + " serves both "
                + previous.implementation()
                + previous.inputTypes()
                + " and "
                + descriptor.implementation()
                + descriptor.inputTypes());
      }
    }
  }

  @Test
  void theSharedStructuralContextHoldsNoBuffers() {
    for (Field field : StructuralContext.class.getDeclaredFields()) {
      Class<?> type = field.getType();
      assertTrue(
          !type.getName().contains("MemorySegment")
              && !type.getName().contains("ValueVector")
              && type != long.class,
          "StructuralContext field " + field);
    }
  }
}
