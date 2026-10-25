package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Repeated and concurrent parses of every benchmark query render identically. */
class ParserDeterminismTest {

  private static final int THREADS = 4;
  private static final int ROUNDS = 3;

  private static List<String> queries() throws IOException {
    List<String> queries = new ArrayList<>();
    for (int number = 1; number <= 30; number++) {
      queries.add(Files.readString(BenchmarkAstTest.query(number)));
    }
    return queries;
  }

  @Test
  void repeatedParsesRenderIdentically() throws IOException {
    for (String query : queries()) {
      String first = AstRenderer.render(Parser.parseQuery(query));
      for (int round = 0; round < ROUNDS; round++) {
        assertEquals(first, AstRenderer.render(Parser.parseQuery(query)));
      }
    }
  }

  @Test
  void concurrentParsesRenderIdentically() throws Exception {
    List<String> queries = queries();
    List<String> expected = new ArrayList<>();
    for (String query : queries) {
      expected.add(AstRenderer.render(Parser.parseQuery(query)));
    }
    ExecutorService executor = Executors.newFixedThreadPool(THREADS);
    try {
      List<Future<List<String>>> results = new ArrayList<>();
      for (int thread = 0; thread < THREADS; thread++) {
        results.add(
            executor.submit(
                () -> {
                  List<String> renderings = new ArrayList<>();
                  for (int round = 0; round < ROUNDS; round++) {
                    for (String query : queries) {
                      renderings.add(AstRenderer.render(Parser.parseQuery(query)));
                    }
                  }
                  return renderings;
                }));
      }
      for (Future<List<String>> result : results) {
        List<String> renderings = result.get(60, TimeUnit.SECONDS);
        for (int i = 0; i < renderings.size(); i++) {
          assertEquals(expected.get(i % expected.size()), renderings.get(i));
        }
      }
    } finally {
      executor.shutdownNow();
      if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
        throw new AssertionError("parser worker threads did not stop");
      }
    }
  }
}
