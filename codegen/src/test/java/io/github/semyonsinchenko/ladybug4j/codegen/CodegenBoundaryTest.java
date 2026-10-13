package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import org.junit.jupiter.api.Test;

class CodegenBoundaryTest {

  @Test
  void compiledStageDeclaresExactlyOneExecuteMethod() {
    var methods = CompiledStage.class.getDeclaredMethods();
    assertEquals(1, methods.length);
    assertEquals("execute", methods[0].getName());
    assertEquals(void.class, methods[0].getReturnType());
    assertEquals(3, methods[0].getParameterCount());
    assertEquals(
        List.of(
            "io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector",
            "io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk",
            "io.github.semyonsinchenko.ladybug4j.processor.ResultSet"),
        java.util.Arrays.stream(methods[0].getParameterTypes()).map(Class::getName).toList());
  }

  @Test
  void stageIrIsAMethodlessMarker() {
    assertEquals(0, StageIR.class.getDeclaredMethods().length);
  }

  @Test
  void noPublicCodegenTypeIntroducesABatchOrColumnHierarchy() {
    for (Class<?> type : publicCodegenTypes()) {
      String name = type.getSimpleName();
      assertFalse(name.contains("Batch") || name.contains("Column"), name);
    }
  }

  private static List<Class<?>> publicCodegenTypes() {
    List<Class<?>> types = new ArrayList<>();
    ClassLoader loader = CodegenBoundaryTest.class.getClassLoader();
    try {
      Enumeration<URL> resources =
          loader.getResources("io/github/semyonsinchenko/ladybug4j/codegen");
      while (resources.hasMoreElements()) {
        URL url = resources.nextElement();
        if (!"file".equals(url.getProtocol())) {
          continue;
        }
        try (var files = Files.list(Path.of(url.toURI()))) {
          List<Path> classFiles =
              files.filter(f -> f.getFileName().toString().endsWith(".class")).toList();
          for (Path file : classFiles) {
            String name = file.getFileName().toString();
            if (name.contains("$") || name.contains("package-info")) {
              continue;
            }
            Class<?> type =
                Class.forName(
                    "io.github.semyonsinchenko.ladybug4j.codegen."
                        + name.substring(0, name.length() - 6),
                    false,
                    loader);
            if (Modifier.isPublic(type.getModifiers()) && !type.isMemberClass()) {
              types.add(type);
            }
          }
        }
      }
    } catch (IOException | URISyntaxException | ClassNotFoundException e) {
      throw new AssertionError("cannot enumerate public codegen contract types", e);
    }
    return types;
  }
}
