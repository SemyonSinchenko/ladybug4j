package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Writes the shipped stage seed: the stage-key digests that the LDBC benchmark queries and LDBC
 * shapes prepare in adaptive mode over the committed benchmark-small fixture database. Preparing
 * alone decides the keys, so the seed depends on the workload, the fixture and the build, never on
 * timings. Run by {@code make stage-seed}; {@code StageSeedTest} checks the committed file.
 */
public final class StageSeedGenerator {

  /** The committed seed, relative to the repository root. */
  static final String SEED =
      "codegen/src/main/resources/io/github/semyonsinchenko/ladybug4j/codegen/stage-seed.txt";

  /** The workload directories, relative to the repository root; every {@code .cypher} file. */
  static final List<String> WORKLOAD =
      List.of("benchmark/harness/workload/queries", "benchmark/harness/workload/ldbc-shapes");

  private StageSeedGenerator() {}

  public static void main(String[] args) throws IOException {
    Path seed = BinderFixtures.repositoryRoot().resolve(SEED);
    Files.createDirectories(seed.getParent());
    Files.writeString(seed, render(), StandardCharsets.UTF_8);
    System.out.println("wrote " + seed);
  }

  /** The seed file's text for the committed workload. */
  static String render() throws IOException {
    StringBuilder text = new StringBuilder();
    text.append(
        "# Stage-key digests of the training workload; regenerate with `make stage-seed`.\n");
    text.append("# Workload: every .cypher file under ")
        .append(String.join(" and ", WORKLOAD))
        .append(
            ",\n"
                + "# prepared in adaptive mode over"
                + " fixtures/native-v49/optimizer/benchmark-small-db.\n");
    for (String digest : digests()) {
      text.append(digest).append('\n');
    }
    return text.toString();
  }

  /**
   * The LDBC shapes' {@code {{name}}} parameters of their SF0.1 set: a literal fills a typed
   * constant slot, so only its type reaches a stage key.
   */
  private static Map<String, String> shapeParameters() throws IOException {
    String json =
        Files.readString(
            BinderFixtures.repositoryRoot()
                .resolve("benchmark/harness/workload/ldbc-shapes/parameters.json"));
    Matcher set = Pattern.compile("\"ldbc-snb-sf0\\.1\"\\s*:\\s*\\{([^}]*)\\}").matcher(json);
    if (!set.find()) {
      throw new IllegalStateException("parameters.json has no ldbc-snb-sf0.1 set");
    }
    Map<String, String> parameters = new TreeMap<>();
    Matcher pair = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"([^\"]*)\"").matcher(set.group(1));
    while (pair.find()) {
      parameters.put(pair.group(1), pair.group(2));
    }
    return parameters;
  }

  private static List<String> digests() throws IOException {
    List<Path> queries = new ArrayList<>();
    for (String directory : WORKLOAD) {
      try (Stream<Path> files = Files.list(BinderFixtures.repositoryRoot().resolve(directory))) {
        files.filter(file -> file.toString().endsWith(".cypher")).sorted().forEach(queries::add);
      }
    }
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                DatabaseOptions.defaults()
                    .withCodegen(
                        CodegenOptions.defaults()
                            .withMode(CodegenOptions.Mode.ADAPTIVE)
                            .withStageSeed(false))
                    .withPlanCacheEntries(0));
        Connection connection = database.connect()) {
      Map<String, String> parameters = shapeParameters();
      for (Path query : queries) {
        String text = Files.readString(query);
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
          text = text.replace("{{" + parameter.getKey() + "}}", parameter.getValue());
        }
        connection.prepare(text);
      }
      return database.codegen().stageDigests();
    }
  }
}
