package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/**
 * No main-code switch over an enum or a sealed type has a {@code default} label, and every
 * statement switch over an enum names each constant, so adding a constant or permitted subtype
 * fails at every switch that must handle it. The source roots come from {@code
 * main/build.gradle.kts} through {@code ladybug4j.scanSourceRoots}; there is no allowlist.
 */
class ExhaustiveSwitchArchitectureTest {

  /** Fails an empty or partial scan; the tree had 527 such files when the gate was added. */
  private static final int MIN_SCANNED_SOURCES = 450;

  @Test
  void mainSourcesHaveNoDefaultOverClosedTypes() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertNotNull(property, "ladybug4j.scanSourceRoots is not set by main/build.gradle.kts");
    Path rootDir = Path.of(System.getProperty("ladybug4j.rootDir", ".")).toAbsolutePath();
    List<File> files = new ArrayList<>();
    for (String root : property.split(File.pathSeparator)) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root: " + dir);
      try (Stream<Path> walk = Files.walk(dir)) {
        walk.filter(path -> path.toString().endsWith(".java") && !path.endsWith("module-info.java"))
            .sorted()
            .forEach(path -> files.add(path.toFile()));
      }
    }
    long start = System.nanoTime();
    SwitchScanner.Report report;
    try (StandardJavaFileManager fileManager =
        ToolProvider.getSystemJavaCompiler()
            .getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
      List<JavaFileObject> sources = new ArrayList<>();
      fileManager.getJavaFileObjectsFromFiles(files).forEach(sources::add);
      report =
          SwitchScanner.scan(
              sources,
              System.getProperty("java.class.path"),
              fileManager,
              source -> rootDir.relativize(Path.of(source.toUri())).toString());
    }
    System.out.printf(
        "exhaustive-switch gate analyzed %d sources, %d default labels, in %d ms%n",
        report.sourceCount(), report.defaults().size(), (System.nanoTime() - start) / 1_000_000);
    assertTrue(
        report.sourceCount() >= MIN_SCANNED_SOURCES,
        "scanned only " + report.sourceCount() + " sources, expected " + MIN_SCANNED_SOURCES);
    assertEquals(
        "",
        joinLines(report.violations()),
        "switches over enum or sealed selectors with a default or a missing constant");
  }

  @Test
  void gateDetectsItsOwnCanaries() throws IOException {
    String canary =
        """
        package canary;

        enum Color { RED, GREEN, BLUE }

        sealed interface Shape permits Circle, Square {}
        record Circle(double radius) implements Shape {}
        record Square(double side) implements Shape {}

        final class Canary {
          static int enumDefault(Color color) {
            return switch (color) {
              case RED -> 1;
              default -> 0;
            };
          }

          static double sealedDefault(Shape shape) {
            return switch (shape) {
              case Circle circle when circle.radius() > 1 -> circle.radius();
              default -> 0;
            };
          }

          static int statementMissing(Color color) {
            int result = 0;
            switch (color) {
              case RED -> result = 1;
              case GREEN -> result = 2;
            }
            return result;
          }

          static int openDefault(int code) {
            return switch (code) {
              case 1 -> 10;
              default -> -1;
            };
          }

          static int statementComplete(Color color) {
            int result = 0;
            switch (color) {
              case RED -> result = 1;
              case GREEN, BLUE -> {}
            }
            return result;
          }
        }
        """;
    JavaFileObject source =
        new SimpleJavaFileObject(
            URI.create("string:///canary/Canary.java"), JavaFileObject.Kind.SOURCE) {
          @Override
          public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return canary;
          }
        };
    SwitchScanner.Report report;
    try (StandardJavaFileManager fileManager =
        ToolProvider.getSystemJavaCompiler()
            .getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
      report = SwitchScanner.scan(List.of(source), "", fileManager, file -> "Canary.java");
    }
    assertEquals(
        String.join(
            "\n",
            "Canary.java:13 Color default over enum",
            "Canary.java:20 Shape default over sealed",
            "Canary.java:26 Color statement switch missing BLUE"),
        joinLines(report.violations()));
    assertEquals(3, report.defaults().size(), "the int default is recorded but not reported");
  }

  private static String joinLines(List<?> lines) {
    return String.join("\n", lines.stream().map(Object::toString).toList());
  }
}
