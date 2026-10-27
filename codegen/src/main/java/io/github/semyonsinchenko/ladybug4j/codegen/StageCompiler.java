package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import jdk.incubator.vector.VectorSpecies;
import org.codehaus.janino.SimpleCompiler;

/**
 * Renders, budgets, compiles, loads, and audits one generated stage class (design D7).
 *
 * <ul>
 *   <li>Budget: the source of one class may not exceed {@code maxSourceChars}; runs are already
 *       methods of their own, bounded by the partition's node cap per run. A stage over budget
 *       falls back with {@link FallbackReason#SOURCE_BUDGET}.
 *   <li>Loading: each class gets its own Janino class loader whose parent exposes only {@code
 *       java.lang}, {@code java.lang.foreign}, {@code java.nio.ByteOrder}, {@code
 *       jdk.incubator.vector}, {@code codegen.runtime}, and {@link CompiledStage}. Any other
 *       reference fails compilation, which falls back with {@link FallbackReason#COMPILE_FAILED}.
 *   <li>Audit: the loaded class is reflected once. Static fields must be final vector species or
 *       primitives, and the only instance field is the final constants reference.
 * </ul>
 */
final class StageCompiler {

  /**
   * One compilation's outcome: a factory, or a fallback reason with its detail, and in both cases
   * the source size and the render and compile times. It keeps no source text, so a cached outcome
   * costs only its class.
   */
  record Outcome(
      CompiledStageFactory factory,
      FallbackReason failure,
      String detail,
      int sourceChars,
      long renderNanos,
      long compileNanos) {

    static Outcome compiled(CompiledStageFactory factory) {
      return new Outcome(
          factory,
          null,
          null,
          factory.sourceChars(),
          factory.renderNanos(),
          factory.compileNanos());
    }

    static Outcome failed(
        FallbackReason reason,
        String detail,
        int sourceChars,
        long renderNanos,
        long compileNanos) {
      return new Outcome(null, reason, detail, sourceChars, renderNanos, compileNanos);
    }
  }

  private static final String RUNTIME = "io.github.semyonsinchenko.ladybug4j.codegen.runtime.";

  private StageCompiler() {}

  /** Compiles already rendered {@code source} into class {@code simpleName}. */
  static Outcome compile(String source, String simpleName, int maxSourceChars, long renderNanos) {
    if (source.length() > maxSourceChars) {
      return Outcome.failed(
          FallbackReason.SOURCE_BUDGET,
          source.length() + " source characters exceed the budget of " + maxSourceChars,
          source.length(),
          renderNanos,
          0);
    }
    long start = System.nanoTime();
    try {
      SimpleCompiler compiler = new SimpleCompiler();
      compiler.setParentClassLoader(
          new GeneratedParentLoader(StageCompiler.class.getClassLoader()));
      compiler.cook(source);
      Class<?> type =
          compiler.getClassLoader().loadClass(CodegenTemplates.PACKAGE + "." + simpleName);
      audit(type);
      Constructor<?> constructor = type.getConstructor(StageConstants.class);
      return Outcome.compiled(
          new CompiledStageFactory(
              type, constructor, source.length(), renderNanos, System.nanoTime() - start));
    } catch (Exception | LinkageError failure) {
      return Outcome.failed(
          FallbackReason.COMPILE_FAILED,
          String.valueOf(failure),
          source.length(),
          renderNanos,
          System.nanoTime() - start);
    }
  }

  /**
   * Rejects a generated class with state: a static field that is not a final species or primitive,
   * an instance field other than the final constants, or a class that is not a {@link
   * CompiledStage}.
   */
  static void audit(Class<?> type) {
    if (!CompiledStage.class.isAssignableFrom(type)) {
      throw new IllegalStateException(type.getName() + " does not implement CompiledStage");
    }
    for (Field field : type.getDeclaredFields()) {
      int modifiers = field.getModifiers();
      Class<?> fieldType = field.getType();
      if (!Modifier.isFinal(modifiers)) {
        throw new IllegalStateException(
            "generated field " + field.getName() + " of " + type.getName() + " is not final");
      }
      if (Modifier.isStatic(modifiers)) {
        if (!fieldType.isPrimitive() && fieldType != VectorSpecies.class) {
          throw new IllegalStateException(
              "generated static field " + field.getName() + " has type " + fieldType.getName());
        }
      } else if (fieldType != StageConstants.class) {
        throw new IllegalStateException(
            "generated instance field " + field.getName() + " has type " + fieldType.getName());
      }
    }
  }

  /** Exposes only the packages and types generated stages may reference. */
  static final class GeneratedParentLoader extends ClassLoader {
    private final ClassLoader delegate;

    GeneratedParentLoader(ClassLoader delegate) {
      super(null);
      this.delegate = delegate;
    }

    static boolean permitted(String name) {
      String javaLang = "java.lang.";
      if (name.startsWith(javaLang)) {
        String rest = name.substring(javaLang.length());
        // Janino resolves the supertypes, annotations, and signature types of every class it
        // loads, so these JDK packages are visible too; no application package is.
        return rest.indexOf('.') < 0
            || subpackage(rest, "foreign.")
            || subpackage(rest, "annotation.")
            || subpackage(rest, "constant.");
      }
      return name.equals("java.nio.ByteOrder")
          || name.equals("java.io.Serializable")
          || javaUtil(name)
          || name.startsWith("jdk.incubator.vector.")
          || name.startsWith("jdk.internal.vm.vector.")
          || (name.startsWith(RUNTIME) && name.indexOf('.', RUNTIME.length()) < 0)
          || name.equals(CompiledStage.class.getName());
    }

    /** {@code java.util} and {@code java.util.function}: types in JDK method signatures. */
    private static boolean javaUtil(String name) {
      String util = "java.util.";
      if (!name.startsWith(util)) {
        return false;
      }
      String rest = name.substring(util.length());
      return rest.indexOf('.') < 0 || subpackage(rest, "function.");
    }

    private static boolean subpackage(String rest, String prefix) {
      return rest.startsWith(prefix) && rest.indexOf('.', prefix.length()) < 0;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!permitted(name)) {
        throw new ClassNotFoundException(name + " is not visible to generated stages");
      }
      return delegate.loadClass(name);
    }
  }
}
