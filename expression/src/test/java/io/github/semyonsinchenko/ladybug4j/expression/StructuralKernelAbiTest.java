package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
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

  /** The kernel of {@code descriptor}, built over zero constants where it takes any. */
  private static Kernel kernel(KernelDescriptor descriptor) {
    return GeneratedKernels.lookup(descriptor, new long[descriptor.constants().size()]);
  }

  @Test
  void structuralKernelsHaveNoFieldsAndBorrowTheirContext() throws ReflectiveOperationException {
    List<KernelDescriptor> descriptors = structural();
    assertTrue(descriptors.size() > 40, "structural descriptors: " + descriptors.size());
    for (KernelDescriptor descriptor : descriptors) {
      Class<?> kernel = kernel(descriptor).getClass();
      // A family class holds only its signature index, the decimal constants it was built with,
      // and the static every-lane flags of its dense loops, all final primitives: no buffer, writer
      // or worker state.
      for (Field field : kernel.getDeclaredFields()) {
        boolean statics = Modifier.isStatic(field.getModifiers());
        boolean index =
            !statics && field.getName().equals("signature") && field.getType() == int.class;
        boolean constant =
            !statics && field.getName().startsWith("constant") && field.getType() == long.class;
        boolean everyLane =
            statics
                && field.getName().startsWith("EVERY_LANE$")
                && field.getType() == boolean.class;
        assertTrue(
            (index || constant || everyLane) && Modifier.isFinal(field.getModifiers()),
            kernel.getSimpleName() + " declares field " + field);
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
  void eachDefinitionSignatureHasItsOwnKernelLoops() throws ReflectiveOperationException {
    Map<String, KernelDescriptor> seen = new HashMap<>();
    for (KernelDescriptor descriptor : structural()) {
      String kernel = loops(kernel(descriptor));
      KernelDescriptor previous = seen.put(kernel, descriptor);
      // Overloads sharing one definition (LIST_CREATION and ARRAY_VALUE) share its batch loop;
      // the output shape comes from the evaluator's borrowed writer, not from the class.
      if (previous != null
          && !(previous.definition().equals(descriptor.definition())
              && previous.inputTypes().equals(descriptor.inputTypes()))) {
        throw new AssertionError(
            kernel
                + " serves both "
                + previous.implementation()
                + previous.inputTypes()
                + " and "
                + descriptor.implementation()
                + descriptor.inputTypes());
      }
    }
  }

  /** The family class and signature index of {@code kernel}: the loops it runs. */
  static String loops(Kernel kernel) throws ReflectiveOperationException {
    Field signature = kernel.getClass().getDeclaredField("signature");
    signature.setAccessible(true);
    return kernel.getClass().getSimpleName() + "#" + signature.getInt(kernel);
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
