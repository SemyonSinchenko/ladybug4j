package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.generated.HiddenStageHost;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;
import org.codehaus.janino.SimpleCompiler;

/**
 * Renders, budgets, compiles, loads, and audits one generated stage class (design D7).
 *
 * <ul>
 *   <li>Budget: the source of one class may not exceed {@code maxSourceChars}; runs are already
 *       methods of their own, bounded by the partition's node cap per run. A stage over budget
 *       falls back with {@link FallbackReason#SOURCE_BUDGET}.
 *   <li>Loading: a single generated class is defined as a hidden class in {@link
 *       StageEmitter#PACKAGE} through {@link HiddenStageHost}, so it has no loader of its own and
 *       is unloaded when unreachable. A compiler output with several classes keeps Janino's own
 *       loader. Either way the parent exposes only {@code java.lang}, {@code java.lang.foreign},
 *       {@code java.util}, {@code codegen.runtime}, {@link CompiledStage}, {@link ErrorSink}, the
 *       {@code *Definitions} classes, and exactly the classes in {@link KernelBodies#IMPORTS}; any
 *       other reference fails compilation, which falls back with {@link
 *       FallbackReason#COMPILE_FAILED}. Because a hidden class resolves through the codegen
 *       module's loader, its constant pool is checked against the same predicate before definition.
 *   <li>Audit: the loaded class is reflected once. Static fields must be final primitives, and the
 *       only instance field is the final constants reference.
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

  /**
   * The {@code function} types that appear only in the signatures of the permitted helper classes
   * (for example {@code StringKernels.contains}'s optional metrics and {@code
   * ScalarFunctions.compareStrings}'s UTF-8 constant). Janino resolves a method's parameter types
   * when it checks a call, so the loader must expose them even though generated code never names
   * them. The closure is limited to the function module's leaf helpers.
   */
  private static final java.util.Set<String> SIGNATURE_CLASSES = signatureClasses();

  private static java.util.Set<String> signatureClasses() {
    java.util.Set<String> types = new java.util.LinkedHashSet<>();
    for (String name : KernelBodies.IMPORTS) {
      addSignature(name, types, 0);
    }
    return java.util.Set.copyOf(types);
  }

  private static void addSignature(String name, java.util.Set<String> types, int depth) {
    if (depth > 3) {
      return;
    }
    Class<?> type;
    try {
      type = Class.forName(name, false, StageCompiler.class.getClassLoader());
    } catch (ClassNotFoundException | LinkageError ignored) {
      return;
    }
    for (java.lang.reflect.Method method : type.getMethods()) {
      addSignature(method.getReturnType(), types, depth);
      for (Class<?> parameter : method.getParameterTypes()) {
        addSignature(parameter, types, depth);
      }
    }
  }

  private static void addSignature(Class<?> type, java.util.Set<String> types, int depth) {
    while (type.isArray()) {
      type = type.getComponentType();
    }
    if (type.isPrimitive()) {
      return;
    }
    String name = type.getName();
    if (!name.startsWith("io.github.semyonsinchenko.ladybug4j.function.")) {
      return;
    }
    if (types.add(name)) {
      addSignature(name, types, depth + 1);
    }
  }

  private StageCompiler() {}

  /** Compiles already rendered {@code source} into class {@code simpleName}. */
  static Outcome compile(String source, String simpleName, int maxSourceChars, long renderNanos) {
    return compile(source, simpleName, maxSourceChars, renderNanos, true);
  }

  /**
   * Compiles {@code source} into class {@code simpleName}; {@code hiddenClass} false forces the
   * loader-per-stage path, which tests use to exercise the fallback form.
   */
  static Outcome compile(
      String source, String simpleName, int maxSourceChars, long renderNanos, boolean hiddenClass) {
    if (source.length() > maxSourceChars) {
      return Outcome.failed(
          FallbackReason.SOURCE_BUDGET,
          source.length() + " source characters exceed the budget of " + maxSourceChars,
          source.length(),
          renderNanos,
          0);
    }
    long start = System.nanoTime();
    String className = StageEmitter.PACKAGE + "." + simpleName;
    try {
      SimpleCompiler compiler = new SimpleCompiler();
      compiler.setParentClassLoader(
          new GeneratedParentLoader(StageCompiler.class.getClassLoader()));
      compiler.cook(source);
      Map<String, byte[]> bytecodes = compiler.getBytecodes();
      Class<?> type;
      CompiledStageFactory.Form form;
      if (hiddenClass && bytecodes.size() == 1 && bytecodes.containsKey(className)) {
        byte[] bytes = bytecodes.get(className);
        requireAdmittedConstantPool(bytes, className);
        MethodHandles.Lookup host =
            MethodHandles.privateLookupIn(HiddenStageHost.class, MethodHandles.lookup());
        type = host.defineHiddenClass(bytes, true).lookupClass();
        form = CompiledStageFactory.Form.HIDDEN;
      } else {
        type = compiler.getClassLoader().loadClass(className);
        form = CompiledStageFactory.Form.LOADER;
      }
      audit(type);
      Constructor<?> constructor = type.getConstructor(StageConstants.class);
      return Outcome.compiled(
          new CompiledStageFactory(
              type, constructor, source.length(), renderNanos, System.nanoTime() - start, form));
    } catch (Exception | LinkageError failure) {
      return Outcome.failed(
          FallbackReason.COMPILE_FAILED,
          describe(failure),
          source.length(),
          renderNanos,
          System.nanoTime() - start);
    }
  }

  /** The failure and its causes, so the fallback detail names the actual compile problem. */
  private static String describe(Throwable failure) {
    StringBuilder out = new StringBuilder();
    Throwable current = failure;
    for (int depth = 0; current != null && depth < 4; depth++) {
      if (depth > 0) {
        out.append("; caused by ");
      }
      out.append(current.getClass().getName()).append(": ").append(current.getMessage());
      current = current.getCause();
    }
    return out.toString();
  }

  /**
   * Rejects a class constant the restricted loader would have hidden. A hidden class resolves its
   * symbols through the codegen module's loader, so the allowlist is enforced here on the bytes.
   * The generated class itself is admitted, as is a primitive array descriptor; every other class
   * constant must pass {@link #permitted(String)}.
   */
  static void requireAdmittedConstantPool(byte[] bytes, String className) {
    ClassModel model = ClassFile.of().parse(bytes);
    String generatedInternal = className.replace('.', '/');
    for (PoolEntry entry : model.constantPool()) {
      if (!(entry instanceof ClassEntry classEntry)) {
        continue;
      }
      String internal = classEntry.asInternalName();
      if (internal.equals(generatedInternal)) {
        continue;
      }
      if (internal.startsWith("[")) {
        String element = binaryName(internal);
        if (element == null || permitted(element)) {
          continue;
        }
        throw new IllegalStateException(
            "forbidden constant-pool class reference " + internal + " in " + className);
      }
      if (!permitted(binaryName(internal))) {
        throw new IllegalStateException(
            "forbidden constant-pool class reference " + internal + " in " + className);
      }
    }
  }

  /** The binary name of a class internal name, or {@code null} for an array of a primitive. */
  private static String binaryName(String internal) {
    if (!internal.startsWith("[")) {
      return internal.replace('/', '.');
    }
    String rest = internal;
    while (rest.startsWith("[")) {
      rest = rest.substring(1);
    }
    if (rest.startsWith("L") && rest.endsWith(";")) {
      return rest.substring(1, rest.length() - 1).replace('/', '.');
    }
    return null;
  }

  /**
   * Rejects a generated class with state: a static field that is not a final primitive, an instance
   * field other than the final constants, or a class that is not a {@link CompiledStage}.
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
        if (!fieldType.isPrimitive()) {
          throw new IllegalStateException(
              "generated static field " + field.getName() + " has type " + fieldType.getName());
        }
      } else if (fieldType != StageConstants.class) {
        throw new IllegalStateException(
            "generated instance field " + field.getName() + " has type " + fieldType.getName());
      }
    }
  }

  /**
   * Whether generated stages may reference the binary class {@code name}. One predicate serves the
   * restricted compile-time loader and the constant-pool check of hidden classes.
   */
  static boolean permitted(String name) {
    String javaLang = "java.lang.";
    if (name.startsWith(javaLang)) {
      String rest = name.substring(javaLang.length());
      // Janino resolves the supertypes, annotations, and signature types of every class it loads,
      // so these JDK packages are visible too; no application package is.
      return rest.indexOf('.') < 0
          || subpackage(rest, "foreign.")
          || subpackage(rest, "annotation.")
          || subpackage(rest, "constant.");
    }
    return name.equals("java.io.Serializable")
        || javaUtil(name)
        || (name.startsWith(RUNTIME) && name.indexOf('.', RUNTIME.length()) < 0)
        || name.equals(CompiledStage.class.getName())
        || name.equals(ErrorSink.class.getName())
        || definitionClass(name)
        || SIGNATURE_CLASSES.contains(name)
        || KernelBodies.IMPORTS.contains(name);
  }

  /** A {@code function.kernel.*Definitions} class, for the inlined bodies and failure methods. */
  private static boolean definitionClass(String name) {
    String kernel = "io.github.semyonsinchenko.ladybug4j.function.kernel.";
    if (!name.startsWith(kernel)) {
      return false;
    }
    String simple = name.substring(kernel.length());
    return simple.indexOf('.') < 0 && simple.endsWith("Definitions");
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

  /** Exposes only the packages and types generated stages may reference. */
  static final class GeneratedParentLoader extends ClassLoader {
    private final ClassLoader delegate;

    GeneratedParentLoader(ClassLoader delegate) {
      super(null);
      this.delegate = delegate;
    }

    static boolean permitted(String name) {
      return StageCompiler.permitted(name);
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
