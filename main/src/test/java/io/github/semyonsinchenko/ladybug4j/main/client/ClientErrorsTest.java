package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.ParserException;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts.PendingArtifactException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class ClientErrorsTest {

  @Test
  void theClientCodesAreAClosedPublicSet() throws IllegalAccessException {
    Set<String> codes = new TreeSet<>();
    for (Field field : ClientErrorCodes.class.getDeclaredFields()) {
      if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class) {
        codes.add((String) field.get(null));
      }
    }
    assertEquals(
        new TreeSet<>(
            Set.of(
                "LBJ-client-parser",
                "LBJ-client-binder",
                "LBJ-client-open",
                "LBJ-client-invalid-handle",
                "LBJ-client-foreign-handle",
                "LBJ-client-stale-handle",
                "LBJ-client-session-closed",
                "LBJ-client-invalid-state",
                "LBJ-client-invalid-argument",
                "LBJ-client-timeout",
                "LBJ-client-startup",
                "LBJ-client-arrow-conversion",
                "LBJ-client-internal",
                "LBJ-client-value-conversion",
                "LBJ-client-value-overflow",
                "LBJ-client-value-runtime",
                "LBJ-client-unsupported")),
        codes);
  }

  @Test
  void aParserErrorKeepsTheNativeTextAndSpan() {
    ParserException parser =
        assertThrows(ParserException.class, () -> Parser.parseQuery("  MATCH (n RETURN n"));
    ClientException client = ClientErrors.map(parser);
    assertEquals(ClientErrorCodes.PARSER, client.code());
    assertEquals(parser.getMessage(), client.getMessage());
    assertEquals(parser.span().startOffset(), client.spanStart());
    assertEquals(parser.span().endOffset(), client.spanEnd());
    assertTrue(client.spanStart() >= 2, "the span is on the original, untrimmed query");
    assertNull(client.getCause());
  }

  @Test
  void aBinderErrorKeepsItsTextAndSpan() {
    BinderException binder =
        new BinderException("Binder exception: Table Nope does not exist.", spanOf(9, 13));
    ClientException client = ClientErrors.map(binder);
    assertEquals(ClientErrorCodes.BINDER, client.code());
    assertEquals("Binder exception: Table Nope does not exist.", client.getMessage());
    assertEquals(9, client.spanStart());
    assertEquals(13, client.spanEnd());
  }

  @Test
  void anUnsupportedFeatureKeepsItsDiagnostic() {
    ClientException client =
        ClientErrors.map(new UnsupportedFeatureException(MainContracts.ARROW_EXPORT_TYPE));
    assertEquals("LBJ-main-arrow-export-type", client.code());
    assertEquals(-1, client.spanStart());
    assertEquals(-1, client.spanEnd());
  }

  @Test
  void anExecutionFailureKeepsItsDiagnostic() {
    QueryExecutionException execution =
        QueryExecutionException.failed(new IllegalStateException("worker"), 3, 1);
    ClientException client = ClientErrors.map(execution);
    assertEquals(QueryExecutionException.FAILED, client.code());
    assertEquals(execution.getMessage(), client.getMessage());
  }

  @Test
  void openFailuresHaveTheOpenCode() {
    assertEquals(
        ClientErrorCodes.OPEN,
        ClientErrors.mapOpen(new PendingArtifactException("pending WAL")).code());
    ClientException format =
        ClientErrors.mapOpen(new FormatException("bad magic", new IllegalStateException("x")));
    assertEquals(ClientErrorCodes.OPEN, format.code());
    assertTrue(format.getMessage().contains("bad magic"), format.getMessage());
    assertEquals(
        ClientErrorCodes.INTERNAL, ClientErrors.map(new FormatException("bad page")).code());
  }

  @Test
  void anyOtherFailureIsInternalAndNamesItsType() {
    ClientException client = ClientErrors.map(new IllegalStateException("boom"));
    assertEquals(ClientErrorCodes.INTERNAL, client.code());
    assertTrue(client.getMessage().contains("java.lang.IllegalStateException"));
    assertTrue(client.getMessage().contains("boom"));
    assertEquals(ClientErrorCodes.INTERNAL, ClientErrors.map(new AssertionError("x")).code());
    ClientException same = new ClientException(ClientErrorCodes.TIMEOUT, "t");
    assertSame(same, ClientErrors.map(same));
  }

  @Test
  void aVirtualMachineErrorPropagatesUnchanged() {
    OutOfMemoryError error = new OutOfMemoryError("heap");
    assertSame(error, assertThrows(OutOfMemoryError.class, () -> ClientErrors.map(error)));
    StackOverflowError overflow = new StackOverflowError();
    assertSame(
        overflow, assertThrows(StackOverflowError.class, () -> ClientErrors.mapOpen(overflow)));
  }

  private static SourceSpan spanOf(int start, int end) {
    return new SourceSpan(start, end, 1, start);
  }
}
