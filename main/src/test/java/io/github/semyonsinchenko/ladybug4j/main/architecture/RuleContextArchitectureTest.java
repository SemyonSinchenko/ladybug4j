package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.processor.scan.StorageView;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Requirement "Rule context is read-only": the context a user optimizer rule sees exposes no
 * storage, memory, governor or execution type in any public method signature, generic arguments
 * included.
 */
class RuleContextArchitectureTest {

  private static final String ROOT = "io.github.semyonsinchenko.ladybug4j.";

  /** Packages a rule must not reach: storage, memory, execution, code generation, the database. */
  private static final List<String> FORBIDDEN =
      List.of(
          ROOT + "storage.",
          ROOT + "common.memory.",
          ROOT + "processor.",
          ROOT + "expression.",
          ROOT + "transaction.",
          ROOT + "codegen.",
          ROOT + "graph.",
          ROOT + "main.",
          "java.lang.foreign.",
          "org.apache.arrow.");

  /** The forbidden types in the public method signatures of {@code type}, sorted. */
  static Set<String> violations(Class<?> type) {
    Set<String> found = new TreeSet<>();
    for (Method method : type.getMethods()) {
      if (method.getDeclaringClass() == Object.class || !Modifier.isPublic(method.getModifiers())) {
        continue;
      }
      collect(method.getGenericReturnType(), method.getName(), found);
      for (Type parameter : method.getGenericParameterTypes()) {
        collect(parameter, method.getName(), found);
      }
    }
    return found;
  }

  private static void collect(Type type, String method, Set<String> found) {
    switch (type) {
      case Class<?> raw -> {
        Class<?> element = raw;
        while (element.isArray()) {
          element = element.getComponentType();
        }
        String name = element.getName();
        boolean forbidden = element.getSimpleName().contains("Governor");
        for (String prefix : FORBIDDEN) {
          forbidden |= name.startsWith(prefix);
        }
        if (forbidden) {
          found.add(method + ": " + name);
        }
      }
      case ParameterizedType parameterized -> {
        collect(parameterized.getRawType(), method, found);
        for (Type argument : parameterized.getActualTypeArguments()) {
          collect(argument, method, found);
        }
      }
      case GenericArrayType array -> collect(array.getGenericComponentType(), method, found);
      case WildcardType wildcard -> {
        for (Type bound : wildcard.getUpperBounds()) {
          collect(bound, method, found);
        }
        for (Type bound : wildcard.getLowerBounds()) {
          collect(bound, method, found);
        }
      }
      default -> {
        // Type variables carry no package of their own.
      }
    }
  }

  @Test
  void theRuleContextExposesNoStorageMemoryGovernorOrExecutionType() {
    assertEquals(Set.of(), violations(RuleContext.class));
  }

  /** A context with deliberately added accessors the check must reject. */
  private interface LeakyRuleContext extends RuleContext {
    StorageView storage();

    Optional<MemoryGovernor> governor();

    void attach(List<? extends org.apache.arrow.memory.ArrowBuf> buffers);
  }

  @Test
  void theCheckRejectsADeliberatelyAddedStorageAccessor() {
    assertEquals(
        Set.of(
            "attach: org.apache.arrow.memory.ArrowBuf",
            "governor: " + MemoryGovernor.class.getName(),
            "storage: " + StorageView.class.getName()),
        violations(LeakyRuleContext.class));
  }
}
