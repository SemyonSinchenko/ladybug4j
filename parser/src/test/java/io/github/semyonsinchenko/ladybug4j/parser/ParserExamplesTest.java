package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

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
 * Every {@code cypher} example in {@code parser/src/test/resources/examples/parser-examples.md}
 * parses or fails as documented.
 */
class ParserExamplesTest {

  private static final Pattern EXAMPLE =
      Pattern.compile("```cypher\\n(.*?)\\n```\\n<!-- expect: (.*?) -->", Pattern.DOTALL);
  private static final Pattern UNSUPPORTED = Pattern.compile("unsupported ([A-Z_]+) \"(.*)\"");

  @TestFactory
  Stream<DynamicTest> documentedExamplesBehaveAsStated() throws IOException {
    String doc =
        Files.readString(
            OracleCorpus.repositoryRoot()
                .resolve("parser/src/test/resources/examples/parser-examples.md"));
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
    assertTrue(tests.size() >= 10, "parser-examples.md lost its checked examples");
    assertEquals(doc.split("```cypher", -1).length - 1, tests.size(), "unannotated example");
    return tests.stream();
  }

  private static void check(String query, String expectation) {
    if (expectation.startsWith("parsed ")) {
      int count = Integer.parseInt(expectation.substring("parsed ".length()));
      assertEquals(count, Parser.parseQuery(query).size());
    } else if (expectation.equals("conversion-error")) {
      assertThrows(ConversionException.class, () -> Parser.parseQuery(query));
    } else if (expectation.startsWith("parser-error ")) {
      ParserException failure = assertThrows(ParserException.class, () -> Parser.parseQuery(query));
      String prefix = expectation.substring("parser-error ".length());
      assertTrue(failure.body().startsWith(prefix), failure.getMessage());
    } else {
      Matcher unsupported = UNSUPPORTED.matcher(expectation);
      if (!unsupported.matches()) {
        fail("unknown expectation " + expectation);
      }
      UnsupportedSyntaxException failure =
          assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query));
      assertEquals(unsupported.group(1), failure.feature().stableName());
      assertEquals(unsupported.group(2), failure.span().textOf(query));
    }
  }
}
