package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The per-value string functions of change 156 over byte ranges, at an offset inside a larger
 * segment: invalid UTF-8, case mappings whose encodings change length, a failed value between two
 * written ones, and the pad sizes native computes.
 */
class TextFunctionsTest {

  @Test
  void tablesArePinnedUtf8proc() {
    assertEquals("12.1.0", Utf8procTables.UNICODE_VERSION);
    assertEquals(0x1E9E, Utf8procTables.upper(0xDF));
    assertEquals(0x19B, Utf8procTables.upper(0x19B));
    assertEquals(0xE9, Utf8procTables.lower(0xC9));
    assertEquals(0x41, Utf8procTables.upper(0x61));
    assertEquals(Utf8procTables.REGIONAL_INDICATOR, Utf8procTables.boundClass(0x1F1E6));
    assertEquals(Utf8procTables.ZWJ, Utf8procTables.boundClass(0x200D));
    assertEquals(Utf8procTables.EXTEND, Utf8procTables.boundClass(0x301));
  }

  private static final int ROWS = 4;

  /** {@code text} inside a segment with two bytes before and after it. */
  private static MemorySegment embedded(byte[] text) {
    byte[] bytes = new byte[text.length + 4];
    bytes[0] = 'x';
    bytes[1] = 'y';
    System.arraycopy(text, 0, bytes, 2, text.length);
    bytes[bytes.length - 2] = 'z';
    bytes[bytes.length - 1] = 'w';
    return MemorySegment.ofArray(bytes);
  }

  private interface Call {
    boolean apply(MemorySegment data, long start, int length, ValueWriter out, int position);
  }

  /** Runs {@code call} over each input at rows 0..n-1; a failed row reads as {@code "FAILED"}. */
  private static String[] run(Call call, byte[]... inputs) {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    String[] out = new String[inputs.length];
    try (MemoryScope scope = MemoryScope.create("text functions", ScopeRole.WORKER);
        DataChunk chunk = DataChunk.create(ROWS, governor, scope);
        ValueWriter writer = new ValueWriter(VectorLayout.utf8(true), ROWS, governor)) {
      ValueVector target =
          ValueVector.allocate(VectorLayout.utf8(true), ROWS, chunk.state(), governor, scope);
      chunk.setVector(0, target);
      chunk.reset(inputs.length);
      writer.bind(target);
      boolean[] failed = new boolean[inputs.length];
      for (int row = 0; row < inputs.length; row++) {
        if (!call.apply(embedded(inputs[row]), 2, inputs[row].length, writer, row)) {
          writer.setNull(row);
          failed[row] = true;
        }
      }
      writer.finish();
      VectorView view = target.view();
      for (int row = 0; row < inputs.length; row++) {
        if (failed[row]) {
          out[row] = "FAILED";
          continue;
        }
        long start = view.utf8Start(row);
        byte[] bytes =
            view.data().asSlice(start, view.utf8End(row) - start).toArray(ValueLayout.JAVA_BYTE);
        out[row] = new String(bytes, StandardCharsets.UTF_8);
      }
    } finally {
      governor.close();
    }
    return out;
  }

  private static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static Call changeCase(boolean upper, ErrorSink errors) {
    return (data, start, length, out, position) -> {
      boolean ok = TextFunctions.changeCase(data, start, length, upper, out, position, errors);
      if (!ok) {
        assertTrue(errors.takeFailure());
      }
      return ok;
    };
  }

  @Test
  void invalidUtf8FailsWithoutLeavingBytesBehind() {
    ErrorSink errors = new ErrorSink();
    // A truncated two-byte sequence, an overlong slash, and a surrogate between valid values.
    String[] lower =
        run(
            changeCase(false, errors),
            utf8("ÀB"),
            new byte[] {'A', (byte) 0xC3},
            new byte[] {(byte) 0xC0, (byte) 0xAF},
            utf8("ÉZ"));
    assertEquals("àb", lower[0]);
    assertEquals("FAILED", lower[1]);
    assertEquals("FAILED", lower[2]);
    assertEquals("éz", lower[3]);
    String[] upper =
        run(
            changeCase(true, errors),
            new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80},
            utf8("ß"),
            utf8("ƛ"));
    assertEquals("FAILED", upper[0]);
    // utf8proc 2.4.0 maps ß to ẞ and keeps ƛ, where the JVM's later Unicode keeps ß and maps ƛ.
    assertEquals("ẞ", upper[1]);
    assertEquals("ƛ", upper[2]);
    assertFalse(errors.takeFailure());
  }

  @Test
  void caseMappingsThatChangeTheEncodingLength() {
    ErrorSink errors = new ErrorSink();
    // ſ (two bytes) upper-cases to S (one byte); ⱥ (three bytes) to Ⱥ (two bytes); 𐐨 to 𐐀.
    assertEquals("SȺ𐐀", run(changeCase(true, errors), utf8("ſⱥ𐐨"))[0]);
    assertEquals("ⱥ𐐨", run(changeCase(false, errors), utf8("Ⱥ𐐀"))[0]);
    String initCap =
        run(
            (data, start, length, out, position) ->
                TextFunctions.initCap(data, start, length, out, position, errors),
            utf8("ⱥBC"))[0];
    assertEquals("Ⱥbc", initCap);
  }

  @Test
  void trimRepeatReplaceAndPad() {
    assertEquals(
        "a b",
        run((d, s, l, o, p) -> TextFunctions.trim(d, s, l, true, true, o, p), utf8("\t a b \n"))[
            0]);
    ErrorSink errors = new ErrorSink();
    assertEquals(
        "óóó",
        run((d, s, l, o, p) -> TextFunctions.repeat(d, s, l, 3, o, p, errors), utf8("ó"))[0]);
    assertEquals(
        "FAILED",
        run(
            (d, s, l, o, p) -> TextFunctions.repeat(d, s, l, 2_147_483_648L, o, p, errors),
            utf8("ab"))[0]);
    assertTrue(errors.takeFailure());
    MemorySegment search = MemorySegment.ofArray(utf8("aa"));
    MemorySegment replacement = MemorySegment.ofArray(utf8("é"));
    assertEquals(
        "ééa",
        run(
            (d, s, l, o, p) ->
                TextFunctions.replace(d, s, l, search, 0, 2, replacement, 0, 2, o, p),
            utf8("aaaaa"))[0]);
    byte[] pad = utf8("âó");
    MemorySegment padding = MemorySegment.ofArray(pad);
    assertEquals(
        "âóâRoma",
        run(
            (d, s, l, o, p) ->
                TextFunctions.pad(d, s, l, 7, padding, 0, pad.length, true, o, p, errors),
            utf8("Roma"))[0]);
    assertEquals(
        "成績",
        run(
            (d, s, l, o, p) -> TextFunctions.pad(d, s, l, 4, padding, 0, 0, false, o, p, errors),
            utf8("成績"))[0]);
    // 2,000,000,000 three-byte pad characters pass native's maximum string size.
    byte[] wide = utf8("成");
    assertEquals(
        "FAILED",
        run(
            (d, s, l, o, p) ->
                TextFunctions.pad(
                    d, s, l, 2_000_000_000L, MemorySegment.ofArray(wide), 0, 3, true, o, p, errors),
            utf8("hi"))[0]);
    assertTrue(errors.takeFailure());
    assertTrue(TextFunctions.startsWith(embedded(utf8("abc")), 2, 3, embedded(utf8("ab")), 2, 2));
    assertFalse(TextFunctions.endsWith(embedded(utf8("abc")), 2, 3, embedded(utf8("ab")), 2, 2));
    assertTrue(TextFunctions.endsWith(embedded(utf8("abc")), 2, 3, embedded(utf8("")), 2, 0));
  }
}
