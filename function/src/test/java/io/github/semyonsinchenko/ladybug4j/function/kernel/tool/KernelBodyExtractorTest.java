package io.github.semyonsinchenko.ladybug4j.function.kernel.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The body extractor's shape checks and its byte-exact extraction of the real definitions. */
class KernelBodyExtractorTest {

  private static final Path DEFINITIONS =
      Path.of("src/main/java/io/github/semyonsinchenko/ladybug4j/function/kernel");

  @TempDir Path temp;

  @Test
  void extractedBodiesEqualTheirSourceSlices() throws IOException {
    KernelBodyExtractor.Parsed parsed =
        KernelBodyExtractor.parse(KernelBodyExtractor.definitionFiles(DEFINITIONS));
    assertFalse(parsed.bodies().isEmpty());
    for (KernelBodyExtractor.Body body : parsed.bodies()) {
      String source =
          Files.readString(DEFINITIONS.resolve(body.owner() + ".java"), StandardCharsets.UTF_8);
      if (!body.statements().isEmpty()) {
        assertTrue(
            source.contains(body.statements()),
            body.owner() + "." + body.method() + ": statements are not a source slice");
      }
      assertTrue(
          source.contains("return " + body.resultExpression() + ";"),
          body.owner() + "." + body.method() + ": result is not a source slice");
    }
  }

  @Test
  void generatedBodiesAreReproducible() throws IOException {
    Path a = temp.resolve("a");
    Path b = temp.resolve("b");
    KernelBodyExtractor.generate(DEFINITIONS, a);
    KernelBodyExtractor.generate(DEFINITIONS, b);
    Path fileA = a.resolve("io/github/semyonsinchenko/ladybug4j/function/kernel/KernelBodies.java");
    Path fileB = b.resolve("io/github/semyonsinchenko/ladybug4j/function/kernel/KernelBodies.java");
    assertTrue(Files.exists(fileA));
    assertEquals(Files.readString(fileA), Files.readString(fileB));
  }

  @Test
  void switchIsForbidden() throws IOException {
    assertRule(
        "switch",
        """
        public static int bad(int a) {
          switch (a) {
            case 1:
              break;
            default:
              break;
          }
          return a;
        }
        """);
  }

  @Test
  void objectCreationIsForbidden() throws IOException {
    assertRule(
        "new",
        """
        public static int bad(int a) {
          Object value = new Object();
          return a;
        }
        """);
  }

  @Test
  void lambdaIsForbidden() throws IOException {
    assertRule(
        "lambda",
        """
        public static int bad(int a) {
          Runnable runnable = () -> {};
          return a;
        }
        """);
  }

  @Test
  void tryIsForbidden() throws IOException {
    assertRule(
        "try",
        """
        public static int bad(int a) {
          try {
            a = 1;
          } catch (RuntimeException failure) {
            a = 2;
          }
          return a;
        }
        """);
  }

  @Test
  void throwIsForbidden() throws IOException {
    assertRule(
        "throw",
        """
        public static int bad(int a) {
          if (a < 0) {
            throw new IllegalStateException();
          }
          return a;
        }
        """);
  }

  @Test
  void earlyReturnIsForbidden() throws IOException {
    assertRule(
        "early return",
        """
        public static int bad(int a) {
          if (a > 0) {
            return a;
          }
          return 0;
        }
        """);
  }

  @Test
  void unqualifiedCallIsForbidden() throws IOException {
    assertRule(
        "unqualified call",
        """
        public static int bad(int a) {
          return helper(a);
        }
        """);
  }

  @Test
  void dollarIdentifierIsForbidden() throws IOException {
    assertRule(
        "identifier contains `$`",
        """
        public static int bad(int a) {
          int value$ = a;
          return value$;
        }
        """);
  }

  @Test
  void varIsForbidden() throws IOException {
    assertRule(
        "`var` local",
        """
        public static int bad(int a) {
          var value = a;
          return value;
        }
        """);
  }

  @Test
  void fallibleDefinitionWithoutFailureMethodFails() throws IOException {
    assertRule(
        "missing failure method",
        """
        public static int bad(int a, ErrorSink errors) {
          errors.fail();
          return a;
        }
        """);
  }

  @Test
  void failureMethodWithoutFallibleDefinitionFails() throws IOException {
    assertRule(
        "unexpected failure method",
        """
        public static int bad(int a) {
          return a;
        }

        public static FunctionConversionException badFailure(int a) {
          return null;
        }
        """,
        "import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionConversionException;");
  }

  @Test
  void conflictingImportsFail() throws IOException {
    Path definitions = temp.resolve("definitions");
    Files.createDirectories(definitions);
    write(
        definitions.resolve("ADefinitions.java"),
        """
        import java.util.List;

        public final class ADefinitions {
          public static int a(int value) {
            return value;
          }
        }
        """);
    write(
        definitions.resolve("BDefinitions.java"),
        """
        import java.awt.List;

        public final class BDefinitions {
          public static int b(int value) {
            return value;
          }
        }
        """);
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> KernelBodyExtractor.parse(KernelBodyExtractor.definitionFiles(definitions)));
    assertTrue(failure.getMessage().contains("conflicting imports"), failure.getMessage());
  }

  private void assertRule(String rule, String method) throws IOException {
    assertRule(rule, method, "");
  }

  private void assertRule(String rule, String method, String imports) throws IOException {
    Path definitions = temp.resolve("definitions");
    if (Files.exists(definitions)) {
      try (var stream = Files.list(definitions)) {
        for (Path file : stream.toList()) {
          Files.delete(file);
        }
      }
    }
    Files.createDirectories(definitions);
    write(
        definitions.resolve("BadDefinitions.java"),
        imports + "\npublic final class BadDefinitions {\n" + method + "\n}\n");
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> KernelBodyExtractor.parse(KernelBodyExtractor.definitionFiles(definitions)));
    assertNotNull(failure.getMessage());
    assertTrue(failure.getMessage().contains(rule), failure.getMessage());
  }

  private static void write(Path path, String content) throws IOException {
    Files.createDirectories(path.getParent());
    Files.writeString(path, content, StandardCharsets.UTF_8);
  }
}
