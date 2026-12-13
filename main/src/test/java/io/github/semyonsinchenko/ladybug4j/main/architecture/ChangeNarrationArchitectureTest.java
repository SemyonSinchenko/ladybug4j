package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * No comment in the Java and Kotlin sources of the subprojects explains code by an OpenSpec change
 * number or a stage number (architecture/code-rules "No change narration in code"): the change
 * documents are compacted into {@code openspec/history}, so such a comment points at nothing. The
 * human-owned contract package and its tests are exempt: contract provenance cites change ids of
 * {@code openspec/history/changes.md} by design. String literals are not scanned.
 */
class ChangeNarrationArchitectureTest {

  private static final Pattern NARRATION =
      Pattern.compile("\\b[Cc]hanges? \\d+(?:\\.\\d+)*\\b|\\b[Ss]tage[- ]0\\d\\b");

  private static final List<String> CONTRACT_PACKAGES =
      List.of(
          "common/src/main/java/io/github/semyonsinchenko/ladybug4j/common/contract/",
          "common/src/test/java/io/github/semyonsinchenko/ladybug4j/common/contract/");

  /** Fails an empty or partial scan; the tree had 1,763 such files when the gate was added. */
  private static final int MIN_SCANNED_SOURCES = 1_500;

  @Test
  void commentsCiteNoChangeNumbers() throws IOException {
    Path root = Path.of(System.getProperty("ladybug4j.rootDir", "..")).toAbsolutePath().normalize();
    List<String> violations = new ArrayList<>();
    int scanned = 0;
    for (Path file : sources(root)) {
      String relative = root.relativize(file).toString().replace('\\', '/');
      if (CONTRACT_PACKAGES.stream().anyMatch(relative::startsWith)) {
        continue;
      }
      scanned++;
      violations.addAll(narration(relative, Files.readString(file)));
    }
    assertTrue(scanned >= MIN_SCANNED_SOURCES, "scanned only " + scanned + " sources");
    assertEquals("", String.join("\n", violations), "comments citing change or stage numbers");
  }

  @Test
  void theScanFindsCommentsAndSkipsStrings() {
    String source =
        """
        class A {
          // Added by change 46.
          /** The capacity (change 135.23). */
          String s = "change 71";
          /* stage-05 shells */
          int changes = 3; // two changes later
        }
        """;
    assertEquals(
        List.of("A.java:2: change 46", "A.java:3: change 135.23", "A.java:5: stage-05"),
        narration("A.java", source));
  }

  private static List<Path> sources(Path root) throws IOException {
    List<Path> files = new ArrayList<>();
    try (Stream<Path> modules = Files.list(root)) {
      for (Path module : modules.filter(Files::isDirectory).sorted().toList()) {
        Path src = module.resolve("src");
        if (module.getFileName().toString().equals("ladybug") || !Files.isDirectory(src)) {
          continue;
        }
        try (Stream<Path> walk = Files.walk(src)) {
          walk.filter(path -> path.toString().endsWith(".java") || path.toString().endsWith(".kt"))
              .sorted()
              .forEach(files::add);
        }
      }
    }
    return files;
  }

  /** Every narration match inside a comment of {@code text}, as {@code file:line: match}. */
  static List<String> narration(String file, String text) {
    List<String> found = new ArrayList<>();
    int line = 1;
    int i = 0;
    int length = text.length();
    while (i < length) {
      char c = text.charAt(i);
      if (c == '\n') {
        line++;
        i++;
      } else if (text.startsWith("//", i)) {
        int end = text.indexOf('\n', i);
        end = end < 0 ? length : end;
        report(file, line, text.substring(i, end), found);
        i = end;
      } else if (text.startsWith("/*", i)) {
        int end = text.indexOf("*/", i + 2);
        end = end < 0 ? length : end + 2;
        String comment = text.substring(i, end);
        String[] lines = comment.split("\n", -1);
        for (int k = 0; k < lines.length; k++) {
          report(file, line + k, lines[k], found);
        }
        line += lines.length - 1;
        i = end;
      } else if (text.startsWith("\"\"\"", i)) {
        int end = text.indexOf("\"\"\"", i + 3);
        end = end < 0 ? length : end + 3;
        line += (int) text.substring(i, end).chars().filter(ch -> ch == '\n').count();
        i = end;
      } else if (c == '"' || c == '\'') {
        int j = i + 1;
        while (j < length && text.charAt(j) != c && text.charAt(j) != '\n') {
          j += text.charAt(j) == '\\' ? 2 : 1;
        }
        i = Math.min(length, j + 1);
      } else {
        i++;
      }
    }
    return found;
  }

  private static void report(String file, int line, String comment, List<String> found) {
    Matcher matcher = NARRATION.matcher(comment);
    while (matcher.find()) {
      found.add(file + ":" + line + ": " + matcher.group());
    }
  }
}
