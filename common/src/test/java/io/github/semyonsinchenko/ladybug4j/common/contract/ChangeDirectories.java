package io.github.semyonsinchenko.ladybug4j.common.contract;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The names of every change a contract row may cite: the former archive directories listed in
 * {@code openspec/history/changes.md} and the active change directories.
 */
final class ChangeDirectories {

  private static final Path OPENSPEC = Path.of("../openspec");
  private static final Pattern INDEX_ROW =
      Pattern.compile("(?m)^\\| (\\d{4}-\\d{2}-\\d{2}-[^ |]+) \\|");

  private ChangeDirectories() {}

  static List<String> names() throws IOException {
    List<String> names = new ArrayList<>();
    Matcher row = INDEX_ROW.matcher(Files.readString(OPENSPEC.resolve("history/changes.md")));
    while (row.find()) {
      names.add(row.group(1));
    }
    try (Stream<Path> active = Files.list(OPENSPEC.resolve("changes"))) {
      active.filter(Files::isDirectory).forEach(p -> names.add(p.getFileName() + ""));
    }
    return names;
  }
}
