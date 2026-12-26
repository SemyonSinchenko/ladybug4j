package io.github.semyonsinchenko.ladybug4j.bolt;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import org.junit.jupiter.api.Test;

/** The Neo4j status code table, row by row. */
class BoltErrorsTest {

  private static String code(String code, String cause) {
    return BoltErrors.code(new ClientException(code, cause, "message"));
  }

  @Test
  void causeCodesComeBeforeErrorCodes() {
    String executionFailed = "LBJ-processor-execution-failed";
    assertEquals(BoltErrors.UNSUPPORTED, code(executionFailed, ClientErrorCodes.UNSUPPORTED));
    assertEquals(BoltErrors.ARITHMETIC, code(executionFailed, ClientErrorCodes.VALUE_OVERFLOW));
    assertEquals(BoltErrors.ARITHMETIC, code(executionFailed, ClientErrorCodes.VALUE_RUNTIME));
    assertEquals(BoltErrors.ARGUMENT, code(executionFailed, ClientErrorCodes.VALUE_CONVERSION));
    assertEquals(BoltErrors.EXECUTION_FAILED, code(executionFailed, executionFailed));
  }

  @Test
  void errorCodesMapToTheirStatus() {
    assertEquals(BoltErrors.SYNTAX, code(ClientErrorCodes.PARSER, ClientErrorCodes.PARSER));
    assertEquals(BoltErrors.SEMANTIC, code(ClientErrorCodes.BINDER, ClientErrorCodes.BINDER));
    String timeout = "LBJ-processor-admission-timeout";
    assertEquals(BoltErrors.BUSY, code(timeout, timeout));
    String rejected = "LBJ-processor-admission-rejected";
    assertEquals("Neo.TransientError.Request.NoThreadsAvailable", code(rejected, rejected));
    assertEquals(BoltErrors.UNKNOWN, code("LBJ-something-else", "LBJ-something-else"));
  }
}
