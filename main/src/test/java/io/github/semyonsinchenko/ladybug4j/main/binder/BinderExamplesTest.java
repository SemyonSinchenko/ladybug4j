package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Every {@code cypher} example in {@code main/src/test/resources/examples/binder-examples.md} binds
 * or fails as documented.
 */
class BinderExamplesTest {

  private static final Pattern EXAMPLE =
      Pattern.compile("```cypher\\n(.*?)\\n```\\n<!-- expect: (.*?) -->", Pattern.DOTALL);

  @TestFactory
  Stream<DynamicTest> documentedExamplesBehaveAsStated() throws IOException {
    String doc =
        Files.readString(
            BinderFixtures.repositoryRoot()
                .resolve("main/src/test/resources/examples/binder-examples.md"));
    Matcher example = EXAMPLE.matcher(doc);
    List<DynamicTest> tests = new ArrayList<>();
    while (example.find()) {
      String query = example.group(1);
      String expectation = example.group(2);
      tests.add(
          DynamicTest.dynamicTest(
              "line " + doc.substring(0, example.start()).lines().count() + ": " + expectation,
              () -> check(query, expectation)));
    }
    assertTrue(tests.size() >= 10, "binder-examples.md lost its checked examples");
    assertEquals(doc.split("```cypher", -1).length - 1, tests.size(), "unannotated example");
    return tests.stream();
  }

  private static void check(String query, String expectation) {
    Runnable bind =
        () ->
            Binder.bind(
                BinderFixtures.parse(query),
                TestSchemas.benchmark(),
                FunctionRegistry.builtIn(),
                TestConstants.evaluator());
    if (expectation.startsWith("bound ")) {
      List<String> columns = new ArrayList<>();
      for (BoundStatementResult.Column column :
          Binder.bind(
                  BinderFixtures.parse(query),
                  TestSchemas.benchmark(),
                  FunctionRegistry.builtIn(),
                  TestConstants.evaluator())
              .statementResult()
              .columns()) {
        columns.add(column.name() + ":" + column.type());
      }
      assertEquals(expectation.substring("bound ".length()), String.join(", ", columns));
    } else if (expectation.startsWith("binder-error ")) {
      BinderException failure = assertThrows(BinderException.class, bind::run);
      assertEquals(expectation.substring("binder-error ".length()), failure.getMessage());
    } else if (expectation.startsWith("unsupported ")) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, bind::run);
      assertEquals(expectation.substring("unsupported ".length()), failure.diagnosticId());
    } else {
      fail("unknown expectation " + expectation);
    }
  }
}
