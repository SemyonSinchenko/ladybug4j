package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter.Form;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.codehaus.janino.SimpleCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The emitter's two forms compile and compute the definition for sample values. */
class KernelEmitterTest {

  @TempDir Path temp;

  private static final KernelDescriptor LESS_THAN_INT64 =
      KernelDescriptors.lookup(
              ScalarImplementation.LESS_THAN, List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64))
          .orElseThrow();

  private static final KernelDescriptor EQUALS_INT64 =
      KernelDescriptors.lookup(
              ScalarImplementation.EQUALS, List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64))
          .orElseThrow();

  private static final KernelDescriptor AND =
      KernelDescriptors.lookup(
              ScalarImplementation.AND, List.of(PhysicalTypeId.BOOL, PhysicalTypeId.BOOL))
          .orElseThrow();

  private static final KernelDescriptor IS_NOT_NULL =
      KernelDescriptors.lookup(ScalarImplementation.IS_NOT_NULL, List.of(PhysicalTypeId.STRING))
          .orElseThrow();

  private static final KernelDescriptor OR =
      KernelDescriptors.lookup(
              ScalarImplementation.OR, List.of(PhysicalTypeId.BOOL, PhysicalTypeId.BOOL))
          .orElseThrow();

  private static final KernelDescriptor IS_NULL =
      KernelDescriptors.lookup(ScalarImplementation.IS_NULL, List.of(PhysicalTypeId.STRING))
          .orElseThrow();

  private static final KernelDescriptor DIVIDE_INT64 =
      KernelDescriptors.lookup(
              ScalarImplementation.DIVIDE, List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64))
          .orElseThrow();

  private static final KernelDescriptor TO_DATE =
      KernelDescriptors.lookup(ScalarImplementation.TO_DATE, List.of(PhysicalTypeId.STRING))
          .orElseThrow();

  @Test
  void bothFormsComputeFixedWidthComparisons() throws Exception {
    for (Form form : Form.values()) {
      String source =
          wrapper(
              form,
              LESS_THAN_INT64,
              "long leftValue, long rightValue",
              List.of("leftValue", "rightValue"),
              List.of("true", "true"),
              "boolean",
              "return valid$ ? (result$ ? 1 : 2) : 0;",
              call -> "throw new IllegalStateException(" + call + ");");
      assertEquals(1, compute(source, types(long.class, long.class), 1L, 2L));
      assertEquals(2, compute(source, types(long.class, long.class), 2L, 1L));
    }
  }

  @Test
  void propagateRuleSkipsTheDefinitionForANullInput() throws Exception {
    for (Form form : Form.values()) {
      String source =
          wrapper(
              form,
              EQUALS_INT64,
              "long leftValue, long rightValue, boolean leftValid, boolean rightValid",
              List.of("leftValue", "rightValue"),
              List.of("leftValid", "rightValid"),
              "boolean",
              "return valid$ ? (result$ ? 1 : 2) : 0;",
              call -> "throw new IllegalStateException(" + call + ");");
      assertEquals(
          1,
          compute(
              source,
              types(long.class, long.class, boolean.class, boolean.class),
              4L,
              4L,
              true,
              true));
      assertEquals(
          0,
          compute(
              source,
              types(long.class, long.class, boolean.class, boolean.class),
              4L,
              4L,
              true,
              false));
      assertEquals(
          0,
          compute(
              source,
              types(long.class, long.class, boolean.class, boolean.class),
              4L,
              4L,
              false,
              true));
    }
  }

  @Test
  void threeValuedAndDerivesValidityFromValuesAndValidity() throws Exception {
    for (Form form : Form.values()) {
      String source =
          wrapper(
              form,
              AND,
              "boolean leftValue, boolean rightValue, boolean leftValid, boolean rightValid",
              List.of("leftValue", "rightValue"),
              List.of("leftValid", "rightValid"),
              "boolean",
              "return valid$ ? (result$ ? 1 : 2) : 0;",
              call -> "throw new IllegalStateException(" + call + ");");
      assertEquals(
          1,
          compute(
              source,
              types(boolean.class, boolean.class, boolean.class, boolean.class),
              true,
              true,
              true,
              true));
      assertEquals(
          2,
          compute(
              source,
              types(boolean.class, boolean.class, boolean.class, boolean.class),
              true,
              false,
              true,
              true));
      assertEquals(
          2,
          compute(
              source,
              types(boolean.class, boolean.class, boolean.class, boolean.class),
              false,
              false,
              true,
              false));
      assertEquals(
          0,
          compute(
              source,
              types(boolean.class, boolean.class, boolean.class, boolean.class),
              true,
              false,
              true,
              false));
      assertEquals(
          0,
          compute(
              source,
              types(boolean.class, boolean.class, boolean.class, boolean.class),
              false,
              true,
              false,
              true));
    }
  }

  @Test
  void threeValuedOrDerivesValidityFromValuesAndValidity() throws Exception {
    Class<?>[] types = types(boolean.class, boolean.class, boolean.class, boolean.class);
    for (Form form : Form.values()) {
      String source =
          wrapper(
              form,
              OR,
              "boolean leftValue, boolean rightValue, boolean leftValid, boolean rightValid",
              List.of("leftValue", "rightValue"),
              List.of("leftValid", "rightValid"),
              "boolean",
              "return valid$ ? (result$ ? 1 : 2) : 0;",
              call -> "throw new IllegalStateException(" + call + ");");
      assertEquals(2, compute(source, types, false, false, true, true));
      assertEquals(1, compute(source, types, false, true, true, true));
      // true OR null is true, whatever the null side holds
      assertEquals(1, compute(source, types, true, false, true, false));
      assertEquals(1, compute(source, types, true, true, true, false));
      // false OR null is null
      assertEquals(0, compute(source, types, false, true, true, false));
      assertEquals(0, compute(source, types, true, false, false, true));
      assertEquals(0, compute(source, types, true, true, false, false));
    }
  }

  @Test
  void isNullIsTheNegatedValidityAndAlwaysValid() throws Exception {
    for (Form form : Form.values()) {
      String source =
          wrapper(
              form,
              IS_NULL,
              "boolean validity",
              List.of("validity"),
              List.of("validity"),
              "boolean",
              "return valid$ ? (result$ ? 1 : 2) : 0;",
              call -> "throw new IllegalStateException(" + call + ");");
      assertEquals(2, compute(source, types(boolean.class), true));
      assertEquals(1, compute(source, types(boolean.class), false));
    }
  }

  @Test
  void divisionReportsItsFailureAndSkipsANullDividend() throws Exception {
    Class<?>[] types = types(long.class, long.class, boolean.class, boolean.class);
    for (Form form : Form.values()) {
      String source =
          wrapper(
              form,
              DIVIDE_INT64,
              // Caller locals contain `$`, so they never collide with an inlined body's locals.
              "long dividend$, long divisor$, boolean leftValid, boolean rightValid",
              List.of("dividend$", "divisor$"),
              List.of("leftValid", "rightValid"),
              "long",
              "return valid$ ? Long.toString(result$) : \"null\";",
              call -> "return " + call + ".nativeMessage();");
      assertEquals("-3", compute(source, types, -7L, 2L, true, true));
      assertEquals(
          "Runtime exception: Divide by zero.", compute(source, types, 1L, 0L, true, true));
      assertEquals(
          "Overflow exception: Value -9223372036854775808 / -1 is not within INT64 range.",
          compute(source, types, Long.MIN_VALUE, -1L, true, true));
      // Propagating rule skips a failing body: a null dividend over a zero divisor is null.
      assertEquals("null", compute(source, types, 1L, 0L, false, true));
      assertEquals("null", compute(source, types, 1L, 0L, true, false));
    }
  }

  @Test
  void nullSensitiveRulePassesValidityAndIsAlwaysValid() throws Exception {
    for (Form form : Form.values()) {
      String source =
          wrapper(
              form,
              IS_NOT_NULL,
              "boolean validity",
              List.of("validity"),
              List.of("validity"),
              "boolean",
              "return valid$ ? (result$ ? 1 : 2) : 0;",
              call -> "throw new IllegalStateException(" + call + ");");
      assertEquals(1, compute(source, types(boolean.class), true));
      assertEquals(2, compute(source, types(boolean.class), false));
    }
  }

  @Test
  void toDateCallsTheFailureHandlerOnlyOnAFailure() throws Exception {
    byte[] valid = "2020-01-01".getBytes(StandardCharsets.UTF_8);
    byte[] invalid = "1990-13-01".getBytes(StandardCharsets.UTF_8);
    Class<?>[] types = types(MemorySegment.class, long.class, int.class, boolean.class);
    for (Form form : Form.values()) {
      String source =
          wrapper(
              form,
              TO_DATE,
              "MemorySegment bytes, long from, int count, boolean validity",
              List.of("bytes", "from", "count"),
              List.of("validity"),
              "int",
              "return valid$ ? result$ : Integer.MIN_VALUE;",
              call -> "return -999;");
      assertEquals(
          18262, compute(source, types, MemorySegment.ofArray(valid), 0L, valid.length, true));
      assertEquals(
          Integer.MIN_VALUE,
          compute(source, types, MemorySegment.ofArray(invalid), 0L, invalid.length, false));
      assertEquals(
          -999, compute(source, types, MemorySegment.ofArray(invalid), 0L, invalid.length, true));
    }
  }

  private static Class<?>[] types(Class<?>... types) {
    return types;
  }

  private String wrapper(
      Form form,
      KernelDescriptor descriptor,
      String parameters,
      List<String> arguments,
      List<String> validities,
      String resultType,
      String returnStatement,
      KernelEmitter.FailureHandler handler) {
    StringBuilder out = new StringBuilder();
    out.append("import java.lang.foreign.MemorySegment;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;\n");
    out.append("import io.github.semyonsinchenko.ladybug4j.function.kernel.")
        .append(descriptor.definition().owner())
        .append(";\n");
    for (String imported : KernelBodies.IMPORTS) {
      if (!imported.equals("java.lang.foreign.MemorySegment")) {
        out.append("import ").append(imported).append(";\n");
      }
    }
    out.append('\n');
    out.append("public final class Emitted {\n");
    out.append("  public static Object compute(").append(parameters).append(") {\n");
    out.append("    ")
        .append(resultType)
        .append(" result$ = ")
        .append(resultType.equals("boolean") ? "false" : "0")
        .append(";\n");
    out.append("    boolean valid$ = false;\n");
    if (descriptor.errorBehavior() != ErrorBehavior.NEVER) {
      out.append("    final ErrorSink errors$ = new ErrorSink();\n");
    }
    out.append(
        KernelEmitter.render(
            form,
            descriptor,
            arguments,
            validities,
            "result$",
            "valid$",
            "errors$",
            "    ",
            handler));
    out.append("    ").append(returnStatement).append('\n');
    out.append("  }\n}\n");
    return out.toString();
  }

  private Object compute(String source, Class<?>[] types, Object... arguments) throws Exception {
    Class<?> janino = janino(source);
    Class<?> javac = javac(source);
    Method janinoMethod = janino.getDeclaredMethod("compute", types);
    Method javacMethod = javac.getDeclaredMethod("compute", types);
    Object expected = janinoMethod.invoke(null, arguments);
    Object actual = javacMethod.invoke(null, arguments);
    assertEquals(expected, actual, "Janino and javac agree");
    return expected;
  }

  private static Class<?> janino(String source) throws Exception {
    SimpleCompiler compiler = new SimpleCompiler();
    compiler.setParentClassLoader(KernelEmitterTest.class.getClassLoader());
    compiler.cook(source);
    return compiler.getClassLoader().loadClass("Emitted");
  }

  private Class<?> javac(String source) throws Exception {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    Path output = Files.createTempDirectory(temp, "classes");
    JavaFileObject file =
        new SimpleJavaFileObject(URI.create("string:///Emitted.java"), JavaFileObject.Kind.SOURCE) {
          @Override
          public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return source;
          }
        };
    List<String> options =
        List.of("-classpath", System.getProperty("java.class.path"), "-d", output.toString());
    Boolean ok = compiler.getTask(null, null, null, options, null, List.of(file)).call();
    assertTrue(ok, "javac rejected the rendered source");
    try (URLClassLoader loader =
        new URLClassLoader(
            new URL[] {output.toUri().toURL()}, KernelEmitterTest.class.getClassLoader())) {
      return loader.loadClass("Emitted");
    }
  }
}
