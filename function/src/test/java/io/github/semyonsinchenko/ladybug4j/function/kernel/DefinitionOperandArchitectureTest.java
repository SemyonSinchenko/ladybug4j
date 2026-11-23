package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Change 135.18: a per-value definition receives primitive operands and never reads a vector, view,
 * lease, or segment itself; operand access belongs to the loops that call it (kernel-emitter "One
 * per-value definition per scalar overload"). The scan reads the compiled {@code *Definitions}
 * classes of this package with the JDK Class-File API, so it checks the bytecode the build runs,
 * not the source text the body extractor parses.
 *
 * <p>Rules for every method of a definitions class: its descriptor and every member, type, and
 * call-site descriptor its code references name no type of the {@code common.vector} or {@code
 * common.memory} packages; it invokes no {@code MemorySegment} method and reads no {@code
 * MemorySegment} field; and a {@code MemorySegment} appears in its descriptor only as the first
 * parameter of a string's (segment, offset, length) triple. Structural definitions keep their
 * bounded borrowed access ({@link ValueAccess}, {@link ArgumentAccess} and the writers), as long as
 * they reach no view through it; the {@code *Kernels} helpers they delegate to are outside the
 * scan.
 */
class DefinitionOperandArchitectureTest {

  private static final String ROOT = "io/github/semyonsinchenko/ladybug4j/";

  /** Packages whose types a definition must not name: vectors, views, and memory leases. */
  private static final List<String> FORBIDDEN_PACKAGES =
      List.of(ROOT + "common/vector/", ROOT + "common/memory/");

  private static final String SEGMENT = "java/lang/foreign/MemorySegment";

  @Test
  void definitionsReadNoVectorViewLeaseOrSegment() throws IOException {
    List<ClassModel> classes = definitionClasses();
    assertTrue(classes.size() >= 14, "expected every *Definitions class, found " + classes.size());
    List<String> violations = new ArrayList<>();
    int methods = 0;
    for (ClassModel model : classes) {
      methods += model.methods().size();
      violations.addAll(violations(model));
    }
    assertTrue(methods > 900, "expected the ~1,000 definitions, scanned " + methods);
    assertEquals(List.of(), violations);
  }

  @Test
  void thePlantedCanaryIsCaught() throws IOException {
    List<String> violations = violations(model(PlantedDefinitions.class));
    assertEquals(
        List.of(
            "PlantedDefinitions.readsAView(Lio/github/semyonsinchenko/ladybug4j/common/vector/VectorView;I)J:"
                + " descriptor names io/github/semyonsinchenko/ladybug4j/common/vector/VectorView",
            "PlantedDefinitions.readsAView(Lio/github/semyonsinchenko/ladybug4j/common/vector/VectorView;I)J:"
                + " references"
                + " io/github/semyonsinchenko/ladybug4j/common/vector/VectorView.getLong",
            "PlantedDefinitions.readsTheSegment(Ljava/lang/foreign/MemorySegment;JI)J:"
                + " invokes java/lang/foreign/MemorySegment.get",
            "PlantedDefinitions.segmentWithoutRange(Ljava/lang/foreign/MemorySegment;)Z:"
                + " MemorySegment parameter 0 is not a (segment, offset, length) triple",
            "PlantedDefinitions.reachesTheView(Lio/github/semyonsinchenko/ladybug4j/function/kernel/ValueAccess;I)Z:"
                + " references"
                + " io/github/semyonsinchenko/ladybug4j/function/kernel/ValueAccess.view"),
        violations);
  }

  @Test
  void aCompliantDefinitionPasses() throws IOException {
    assertEquals(List.of(), violations(model(CompliantDefinitions.class)));
  }

  /** The violations of one definitions class, one line per offending method and reference. */
  static List<String> violations(ClassModel model) {
    String owner = simpleName(model.thisClass().asInternalName());
    List<String> violations = new ArrayList<>();
    for (MethodModel method : model.methods()) {
      String name = method.methodName().stringValue();
      if (name.equals("<init>") || name.equals("<clinit>")) {
        continue;
      }
      String descriptor = method.methodType().stringValue();
      String where = owner + "." + name + descriptor + ": ";
      for (String type : namedTypes(descriptor)) {
        if (forbidden(type)) {
          violations.add(where + "descriptor names " + type);
        }
      }
      segmentParameters(method.methodTypeSymbol(), where, violations);
      if (method.code().isEmpty()) {
        continue;
      }
      for (CodeElement element : method.code().get()) {
        switch (element) {
          case InvokeInstruction invoke -> {
            String target = invoke.owner().asInternalName();
            String member = target + "." + invoke.name().stringValue();
            if (target.equals(SEGMENT)) {
              violations.add(where + "invokes " + member);
            } else if (forbidden(target)
                || namedTypes(invoke.type().stringValue()).stream()
                    .anyMatch(DefinitionOperandArchitectureTest::forbidden)) {
              violations.add(where + "references " + member);
            }
          }
          case FieldInstruction field -> {
            String target = field.owner().asInternalName();
            String type = field.type().stringValue();
            if (forbidden(target)
                || namedTypes(type).stream().anyMatch(DefinitionOperandArchitectureTest::forbidden)
                || type.equals("L" + SEGMENT + ";")) {
              violations.add(where + "reads field " + target + "." + field.name().stringValue());
            }
          }
          case InvokeDynamicInstruction dynamic -> {
            if (namedTypes(dynamic.type().stringValue()).stream()
                .anyMatch(DefinitionOperandArchitectureTest::forbidden)) {
              violations.add(where + "binds a call site over " + dynamic.type().stringValue());
            }
          }
          case NewObjectInstruction create -> {
            if (forbidden(create.className().asInternalName())) {
              violations.add(where + "creates " + create.className().asInternalName());
            }
          }
          case TypeCheckInstruction check -> {
            if (forbidden(check.type().asInternalName())) {
              violations.add(where + "checks against " + check.type().asInternalName());
            }
          }
          default -> {}
        }
      }
    }
    return violations;
  }

  /**
   * A {@code MemorySegment} parameter must start a (segment, {@code long} offset, {@code int}
   * length) triple, and a definition returns no segment.
   */
  private static void segmentParameters(
      MethodTypeDesc type, String where, List<String> violations) {
    ClassDesc segment = ClassDesc.of("java.lang.foreign.MemorySegment");
    for (int i = 0; i < type.parameterCount(); i++) {
      if (!type.parameterType(i).equals(segment)) {
        continue;
      }
      boolean triple =
          i + 2 < type.parameterCount()
              && type.parameterType(i + 1).descriptorString().equals("J")
              && type.parameterType(i + 2).descriptorString().equals("I");
      if (!triple) {
        violations.add(
            where + "MemorySegment parameter " + i + " is not a (segment, offset, length) triple");
      }
    }
    if (type.returnType().equals(segment)) {
      violations.add(where + "returns a MemorySegment");
    }
  }

  private static boolean forbidden(String internalName) {
    for (String prefix : FORBIDDEN_PACKAGES) {
      if (internalName.startsWith(prefix)) {
        return true;
      }
    }
    // A structural access is allowed; reaching a view through it is caught by its descriptor.
    return false;
  }

  /** The class names inside a field or method descriptor. */
  private static List<String> namedTypes(String descriptor) {
    List<String> types = new ArrayList<>();
    int at = 0;
    while ((at = descriptor.indexOf('L', at)) >= 0) {
      int end = descriptor.indexOf(';', at);
      if (end < 0) {
        break;
      }
      types.add(descriptor.substring(at + 1, end));
      at = end + 1;
    }
    return types;
  }

  private static String simpleName(String internalName) {
    String name = internalName.substring(internalName.lastIndexOf('/') + 1);
    return name.substring(name.lastIndexOf('$') + 1);
  }

  /**
   * Every compiled {@code *Definitions} class of the definitions package, read from the class
   * directory or the jar the function classes load from.
   */
  private static List<ClassModel> definitionClasses() throws IOException {
    Path location;
    try {
      location =
          Path.of(
              ArithmeticDefinitions.class
                  .getProtectionDomain()
                  .getCodeSource()
                  .getLocation()
                  .toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
    if (Files.isDirectory(location)) {
      return definitionClasses(location.resolve(ROOT + "function/kernel"));
    }
    try (FileSystem jar = FileSystems.newFileSystem(location)) {
      return definitionClasses(jar.getPath(ROOT + "function/kernel"));
    }
  }

  private static List<ClassModel> definitionClasses(Path directory) throws IOException {
    List<ClassModel> models = new ArrayList<>();
    try (Stream<Path> files = Files.list(directory)) {
      for (Path file :
          files
              .filter(path -> path.getFileName().toString().endsWith("Definitions.class"))
              .sorted()
              .toList()) {
        models.add(ClassFile.of().parse(Files.readAllBytes(file)));
      }
    }
    return models;
  }

  private static ClassModel model(Class<?> type) throws IOException {
    String resource = type.getName().substring(type.getName().lastIndexOf('.') + 1) + ".class";
    try (InputStream in = type.getResourceAsStream(resource)) {
      return ClassFile.of().parse(in.readAllBytes());
    }
  }

  /** Planted violations, one per rule, that the scan must report. */
  static final class PlantedDefinitions {
    public static long readsAView(VectorView view, int row) {
      return view.getLong(row);
    }

    public static long readsTheSegment(MemorySegment data, long offset, int length) {
      return length == 0 ? 0L : data.get(ValueLayout.JAVA_BYTE, offset);
    }

    public static boolean segmentWithoutRange(MemorySegment data) {
      return data == null;
    }

    public static boolean reachesTheView(ValueAccess access, int row) {
      return access.view() == null && row == 0;
    }
  }

  /** The allowed shapes: primitives, a string triple passed on, structural access by position. */
  static final class CompliantDefinitions {
    public static long add(long left, long right) {
      return left + right;
    }

    public static boolean contains(
        MemorySegment left,
        long leftStart,
        int leftLength,
        MemorySegment right,
        long rightStart,
        int rightLength) {
      return StringDefinitions.contains(
          left, leftStart, leftLength, right, rightStart, rightLength);
    }

    public static int sizeAt(ValueAccess access, int row) {
      return access.size(row);
    }
  }
}
