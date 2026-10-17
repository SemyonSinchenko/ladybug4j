package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Enforces the sanctioned memory boundary inside {@code common}: address extraction, raw-address
 * segment construction, and raw-address persistence appear only in the audited {@code
 * common.memory.internal} package, and only {@code common.memory} code references it.
 */
class MemoryBoundaryTest {

  private static final Path MAIN_SOURCES = Path.of("src/main/java");
  private static final String INTERNAL_PACKAGE =
      "io.github.semyonsinchenko.ladybug4j.common.memory.internal";
  private static final String MEMORY_PACKAGE = "io.github.semyonsinchenko.ladybug4j.common.memory";

  private static final List<String> FORBIDDEN =
      List.of(
          "MemorySegment.ofAddress",
          "memoryAddress()",
          "PlatformDependent",
          "sun.misc.Unsafe",
          "TheUnsafe");

  /** Field declarations that would persist a raw address outside the audited package. */
  private static final Pattern RAW_ADDRESS_FIELD =
      Pattern.compile(
          "(?m)^\\s*(private|protected|public)?\\s*(static\\s+)?(final\\s+)?"
              + "long\\s+\\w*([Aa]ddress)\\w*\\s*(;|=)");

  private static final Pattern PACKAGE_DECLARATION = Pattern.compile("(?m)^package\\s+([\\w.]+);");

  /**
   * Matches any textual reference to the audited package - an import or a fully qualified use - so
   * inline qualified calls cannot bypass the boundary the way an import-only check lets them.
   */
  private static final Pattern INTERNAL_REFERENCE =
      Pattern.compile(Pattern.quote(INTERNAL_PACKAGE) + "\\.");

  @Test
  void forbiddenMemoryApisAppearOnlyInTheAuditedInternalPackage() throws IOException {
    List<String> violations = new ArrayList<>();
    forEachMainSource(
        (file, packageName, code) -> {
          if (packageName.equals(INTERNAL_PACKAGE)) {
            return;
          }
          for (String token : FORBIDDEN) {
            if (code.contains(token)) {
              violations.add(file + ": uses " + token);
            }
          }
          Matcher field = RAW_ADDRESS_FIELD.matcher(code);
          while (field.find()) {
            violations.add(file + ": raw-address persistence: " + field.group().strip());
          }
        });
    assertTrue(violations.isEmpty(), String.join("\n", violations));
  }

  @Test
  void onlyCommonMemoryCodeReferencesTheAuditedInternalPackage() throws IOException {
    List<String> violations = new ArrayList<>();
    forEachMainSource(
        (file, packageName, code) -> {
          if (INTERNAL_REFERENCE.matcher(code).find()
              && !packageName.equals(MEMORY_PACKAGE)
              && !packageName.equals(INTERNAL_PACKAGE)) {
            violations.add(file + ": package " + packageName + " references adapter internals");
          }
        });
    assertTrue(violations.isEmpty(), String.join("\n", violations));
  }

  @Test
  void auditedInternalPackageExistsAndIsNotEmpty() {
    Path internal =
        MAIN_SOURCES.resolve(INTERNAL_PACKAGE.replace('.', '/') + "/ArrowSegments.java");
    assertTrue(Files.isRegularFile(internal), "sanctioned adapter must stay in " + internal);
  }

  private interface SourceVisitor {
    void visit(Path file, String packageName, String commentStrippedCode) throws IOException;
  }

  private static void forEachMainSource(SourceVisitor visitor) throws IOException {
    assertTrue(Files.isDirectory(MAIN_SOURCES), "run from the module directory");
    try (Stream<Path> sources = Files.walk(MAIN_SOURCES)) {
      for (Path file : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
        List<String> lines = Files.readAllLines(file);
        StringBuilder code = new StringBuilder();
        String packageName = "";
        for (String line : lines) {
          // Mentioning a rule in a comment is fine; using it is not. Strip comments.
          code.append(line.replaceAll("//.*$", "")).append('\n');
          Matcher pkg = PACKAGE_DECLARATION.matcher(line);
          if (pkg.find()) {
            packageName = pkg.group(1);
          }
        }
        visitor.visit(file, packageName, code.toString());
      }
    }
  }
}
