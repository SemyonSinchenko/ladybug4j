package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/**
 * Every per-type dispatch of the row-format consolidation is pinned by file and method (design D7,
 * hash-table scenario "New site fails the build"): a {@code switch} over {@link
 * io.github.semyonsinchenko.ladybug4j.function.row.ValueForm} or {@link
 * io.github.semyonsinchenko.ladybug4j.function.row.KeyType} anywhere in main sources, and, in the
 * touched files, a {@code switch} over {@code PhysicalTypeId}, {@code VectorLayout.Form} or an
 * {@code int} byte width. An unlisted site and a listed site that no longer exists both fail.
 */
class PerTypeDispatchSitesTest {

  private static final String VALUE_FORM =
      "io.github.semyonsinchenko.ladybug4j.function.row.ValueForm";
  private static final String KEY_TYPE = "io.github.semyonsinchenko.ladybug4j.function.row.KeyType";
  private static final String PHYSICAL_TYPE_ID =
      "io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId";
  private static final String LAYOUT_FORM =
      "io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form";
  private static final String INT = "int";

  private static final String PROCESSOR =
      "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/";
  private static final String FUNCTION =
      "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/";

  /** The touched files of design D7 besides every file of {@code function.row}. */
  private static final Set<String> TOUCHED =
      Set.of(
          PROCESSOR + "HashTable.java",
          PROCESSOR + "RowBuffer.java",
          PROCESSOR + "OrderKeys.java",
          PROCESSOR + "SortRun.java",
          PROCESSOR + "RunSort.java",
          PROCESSOR + "OrderBySink.java",
          PROCESSOR + "OrderByScan.java",
          PROCESSOR + "TableColumnGather.java",
          PROCESSOR + "HashAggregateScan.java",
          PROCESSOR + "AggregateMerge.java",
          PROCESSOR + "AggregateWorker.java",
          PROCESSOR + "HashJoinBuild.java",
          PROCESSOR + "HashJoinProbe.java",
          PROCESSOR + "ResultBatch.java",
          PROCESSOR + "QueryPrimaryKeyLookup.java",
          FUNCTION + "aggregate/AggregateFunction.java",
          FUNCTION + "hash/VectorHashFunctions.java",
          FUNCTION + "hash/VectorKeyEquality.java");

  /** The inspected sites, as {@code path:method [selector]} with an occurrence suffix. */
  private static final List<String> PINNED =
      List.of(
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:addValue"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:minMaxType"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offerAll"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offerEach"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:offerStored"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:valueWidth"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/aggregate/AggregateFunction.java:write"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/hash/VectorHashFunctions.java:hash"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/hash/VectorKeyEquality.java:equalsAt"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:append"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:copyRange"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:encodeOrderKeys"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:fixedWidth"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:gather"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/FixedWidthValues.java:longAt"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/KeyHashing.java:hashAt"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/KeyType.java:ofOrNull"
              + " [io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/ValueForm.java:fixed"
              + " [int]",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/row/ValueForm.java:of"
              + " [io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/AggregateMerge.java:applyDistinct"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/HashTable.java:keysEqual"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/HashTable.java:probeKeyEquals"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/HashTable.java:storedKeyEquals"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.KeyType]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/OrderKeys.java:encode"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/OrderKeys.java:orderKeyBytes"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/QueryPrimaryKeyLookup.java:copy"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/ResultBatch.java:publish"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/RowBuffer.java:append"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/RowBuffer.java:appendRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/RowBuffer.java:chunkBufferBytes"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/RowBuffer.java:copyRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/RowBuffer.java:copyRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]#2",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/RowBuffer.java:ensureRows"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/RowBuffer.java:getFixed"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/TableColumnGather.java:copyValue"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]",
          "processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/TableColumnGather.java:writeFixed"
              + " [io.github.semyonsinchenko.ladybug4j.function.row.ValueForm]");

  @Test
  void everyDispatchSiteIsPinned() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertNotNull(property, "ladybug4j.scanSourceRoots is not set by main/build.gradle.kts");
    Path rootDir = Path.of(System.getProperty("ladybug4j.rootDir", ".")).toAbsolutePath();
    List<File> files = new ArrayList<>();
    for (String root : property.split(File.pathSeparator)) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root: " + dir);
      try (Stream<Path> walk = Files.walk(dir)) {
        walk.filter(path -> path.toString().endsWith(".java"))
            .sorted()
            .forEach(path -> files.add(path.toFile()));
      }
    }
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
    assertEquals(PINNED, sites(report.sites()));
  }

  private static List<String> sites(List<SwitchScanner.Site> sites) {
    List<String> inspected = new ArrayList<>();
    for (SwitchScanner.Site site : sites) {
      boolean rowType =
          site.selectorType().equals(VALUE_FORM) || site.selectorType().equals(KEY_TYPE);
      boolean touched = TOUCHED.contains(site.source()) || site.source().contains("/function/row/");
      boolean rowFormat =
          site.selectorType().equals(PHYSICAL_TYPE_ID)
              || site.selectorType().equals(LAYOUT_FORM)
              || site.selectorType().equals(INT);
      if (!rowType && !(touched && rowFormat)) {
        continue;
      }
      inspected.add(site.source() + ":" + site.member() + " [" + site.selectorType() + "]");
    }
    // A method may hold more than one dispatch over the same type; number them in source order.
    Map<String, Integer> occurrences = new LinkedHashMap<>();
    TreeSet<String> unique = new TreeSet<>();
    for (String site : inspected) {
      int occurrence = occurrences.merge(site, 1, Integer::sum);
      unique.add(occurrence == 1 ? site : site + "#" + occurrence);
    }
    return List.copyOf(unique);
  }
}
