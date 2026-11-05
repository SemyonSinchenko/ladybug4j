package io.github.semyonsinchenko.ladybug4j.main.architecture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Default-deny dependency scanner over compiled module outputs (design D5). Uses the JDK Class-File
 * API so the checked-in edge table governs bytecode reality, not just build files.
 *
 * <p>Rules: every runtime-module reference must follow the allowed edge table; storage code does
 * not reference Arrow; parser does not reference processor or codegen; generated-code packages do
 * not reference storage internals or the sanctioned buffer-adapter internals; only the sanctioned
 * adapter internals may extract raw addresses (ArrowBuf.memoryAddress, MemorySegment.ofAddress); no
 * package cycle crosses runtime modules. Parser code references only parser, common, the ANTLR
 * runtime, and the JDK, and no public parser type exposes a generated {@code parser.antlr} type in
 * its public API (supertypes and public/protected member signatures).
 */
final class DependencyScanner {

  static final String ROOT = "io/github/semyonsinchenko/ladybug4j/";
  static final String ARROW_PREFIX = "org/apache/arrow/";
  static final String STORAGE_INTERNALS = ROOT + "storage/internal/";
  static final String ADAPTER_INTERNALS = ROOT + "common/memory/internal/";
  static final String PARSER_GENERATED = ROOT + "parser/antlr/";

  /** Non-Ladybug4j packages parser code may reference. */
  static final List<String> PARSER_EXTERNAL_ALLOWED = List.of("java/", "org/antlr/v4/runtime/");

  /** The only packages allowed to reference the audited adapter internals. */
  static final String ADAPTER_INTERNALS_ALLOWED_PREFIX = ROOT + "common/memory";

  /** Member-level uses reserved for the sanctioned adapter internals. */
  static final Set<String> FORBIDDEN_ADDRESS_EXTRACTION_METHODS =
      Set.of(
          "org/apache/arrow/memory/ArrowBuf.memoryAddress",
          "java/lang/foreign/MemorySegment.ofAddress");

  record Violation(String rule, String detail) {}

  private final Map<String, Set<String>> allowedEdges;

  DependencyScanner(Map<String, Set<String>> allowedEdges) {
    this.allowedEdges = allowedEdges;
  }

  /** The runtime module of an internal name, or {@code null} for non-Ladybug4j types. */
  static String moduleOf(String internalName) {
    if (!internalName.startsWith(ROOT)) {
      return null;
    }
    String rest = internalName.substring(ROOT.length());
    int slash = rest.indexOf('/');
    return slash < 0 ? rest : rest.substring(0, slash);
  }

  /** Scans every class file below {@code moduleClassDirs} and returns all violations. */
  List<Violation> scan(Map<String, Path> moduleClassDirs) {
    List<Violation> violations = new ArrayList<>();
    // package -> packages it references across module boundaries
    Map<String, Set<String>> crossModulePackageRefs = new HashMap<>();
    Map<String, String> packageModule = new HashMap<>();
    for (var moduleDirs : new TreeMap<>(moduleClassDirs).entrySet()) {
      String module = moduleDirs.getKey();
      for (ClassFileRef ref : classesOf(moduleDirs.getValue())) {
        String self = ref.internalName();
        String selfPackage = packageName(self);
        packageModule.putIfAbsent(selfPackage, module);
        for (String target : ref.references()) {
          if (module.equals("storage") && target.startsWith(ARROW_PREFIX)) {
            violations.add(
                new Violation("storage-arrow-reference", self + " references " + target));
          }
          if (self.startsWith(ROOT + "codegen/generated/")
              && (target.startsWith(STORAGE_INTERNALS) || target.startsWith(ADAPTER_INTERNALS))) {
            violations.add(
                new Violation(
                    "generated-code-forbidden-reference", self + " references " + target));
          }
          if (target.startsWith(ADAPTER_INTERNALS)
              && !selfPackage.startsWith(ADAPTER_INTERNALS_ALLOWED_PREFIX)) {
            violations.add(
                new Violation("adapter-internals-reference", self + " references " + target));
          }
          String targetModule = moduleOf(target);
          String elementType = arrayElementType(target);
          if (module.equals("parser")
              && elementType != null
              && moduleOf(elementType) == null
              && PARSER_EXTERNAL_ALLOWED.stream().noneMatch(elementType::startsWith)) {
            violations.add(
                new Violation("parser-forbidden-reference", self + " references " + target));
          }
          if (targetModule == null || targetModule.equals(module)) {
            continue;
          }
          String targetPackage = packageName(target);
          packageModule.putIfAbsent(targetPackage, targetModule);
          crossModulePackageRefs
              .computeIfAbsent(selfPackage, k -> new TreeSet<>())
              .add(targetPackage);
          if (!allowedEdges.getOrDefault(module, Set.of()).contains(targetModule)) {
            violations.add(
                new Violation(
                    "undeclared-runtime-edge",
                    self
                        + " references "
                        + target
                        + " (module "
                        + module
                        + " -> "
                        + targetModule
                        + ")"));
          }
          if (module.equals("parser")
              && (targetModule.equals("processor") || targetModule.equals("codegen"))) {
            violations.add(
                new Violation("parser-forbidden-reference", self + " references " + target));
          }
        }
        if (module.equals("parser") && !self.startsWith(PARSER_GENERATED)) {
          for (String target : ref.publicApiReferences()) {
            if (target.startsWith(PARSER_GENERATED)) {
              violations.add(
                  new Violation(
                      "parser-public-generated-type", self + " exposes " + target + " publicly"));
            }
          }
        }
        for (String method : ref.methodReferences()) {
          if (FORBIDDEN_ADDRESS_EXTRACTION_METHODS.contains(method)
              && !selfPackage.startsWith(ADAPTER_INTERNALS_ALLOWED_PREFIX)) {
            violations.add(
                new Violation("forbidden-address-extraction", self + " references " + method));
          }
        }
      }
    }
    for (String cycle : crossModulePackageCycles(crossModulePackageRefs, packageModule)) {
      violations.add(new Violation("cross-module-package-cycle", cycle));
    }
    return violations;
  }

  /**
   * The element class of an array class entry such as {@code [Lfoo/Bar;}, or null for primitives.
   */
  static String arrayElementType(String internalName) {
    if (!internalName.startsWith("[")) {
      return internalName;
    }
    String element = internalName.replaceFirst("^\\[+", "");
    return element.startsWith("L") && element.endsWith(";")
        ? element.substring(1, element.length() - 1)
        : null;
  }

  private static String packageName(String internalName) {
    int slash = internalName.lastIndexOf('/');
    return slash < 0 ? "" : internalName.substring(0, slash);
  }

  /**
   * One parsed class file: its internal name, every class it mentions, every referenced method
   * encoded as {@code ownerInternalName.methodName}, and, for a public class, the classes named by
   * its supertypes and its public or protected member descriptors and generic signatures.
   */
  record ClassFileRef(
      String internalName,
      Set<String> references,
      Set<String> methodReferences,
      Set<String> publicApiReferences) {}

  /** Class names inside type descriptors, e.g. {@code Ljava/lang/String;}. */
  private static final java.util.regex.Pattern DESCRIPTOR_CLASS =
      java.util.regex.Pattern.compile("L([a-zA-Z0-9_$/]+);");

  static List<ClassFileRef> classesOf(Path classDir) {
    List<ClassFileRef> refs = new ArrayList<>();
    try (Stream<Path> files = Files.walk(classDir)) {
      for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
        var model = java.lang.classfile.ClassFile.of().parse(Files.readAllBytes(file));
        String self = model.thisClass().asInternalName();
        Set<String> targets = new TreeSet<>();
        Set<String> methodTargets = new TreeSet<>();
        for (var entry : model.constantPool()) {
          if (entry instanceof java.lang.classfile.constantpool.ClassEntry classEntry) {
            String target = classEntry.asInternalName();
            if (!target.equals(self)) {
              targets.add(target);
            }
          } else if (entry instanceof java.lang.classfile.constantpool.MemberRefEntry memberRef) {
            addMethodReference(methodTargets, memberRef);
          } else if (entry instanceof java.lang.classfile.constantpool.MethodHandleEntry handle) {
            addMethodReference(methodTargets, handle.reference());
          } else if (entry instanceof java.lang.classfile.constantpool.Utf8Entry utf8) {
            // Descriptors and signatures that carry no ClassEntry: NameAndType and MethodType
            // descriptors, invokedynamic call sites, annotation type descriptors and local-variable
            // type tables, plus generic Signature attributes. Only well-formed descriptor strings
            // are read, so unrelated strings such as a record's component-name list are not
            // misread as type references.
            addDescriptorReferences(utf8.stringValue(), self, targets);
          }
        }
        refs.add(new ClassFileRef(self, targets, methodTargets, publicApiReferences(model)));
      }
    } catch (IOException e) {
      throw new IllegalStateException("cannot scan " + classDir, e);
    }
    return refs;
  }

  /** Characters that may appear in a type or method descriptor or a generic signature. */
  private static final java.util.regex.Pattern DESCRIPTOR_ALPHABET =
      java.util.regex.Pattern.compile("[A-Za-z0-9_$/().;<>\\[\\]+*^:-]+");

  /**
   * Whether {@code text} is a whole type or method descriptor or a generic signature. A record's
   * component-name list starts with a name and has no trailing {@code ;}, so it is rejected; a
   * string that merely embeds a descriptor is not a reference this scanner can trust.
   */
  static boolean looksLikeDescriptor(String text) {
    if (text.isEmpty() || !DESCRIPTOR_ALPHABET.matcher(text).matches()) {
      return false;
    }
    char first = text.charAt(0);
    if (first == '(') {
      return text.indexOf(')') > 0;
    }
    if (first == 'L' || first == '[' || first == '<') {
      return text.endsWith(";");
    }
    return false;
  }

  private static void addDescriptorReferences(String signature, String self, Set<String> to) {
    if (!looksLikeDescriptor(signature)) {
      return;
    }
    var names = DESCRIPTOR_CLASS.matcher(signature);
    while (names.find()) {
      String target = names.group(1);
      if (!target.equals(self)) {
        to.add(target);
      }
    }
  }

  private static Set<String> publicApiReferences(java.lang.classfile.ClassModel model) {
    Set<String> targets = new TreeSet<>();
    if (!model.flags().has(java.lang.reflect.AccessFlag.PUBLIC)) {
      return targets;
    }
    model.superclass().ifPresent(superclass -> targets.add(superclass.asInternalName()));
    for (var anInterface : model.interfaces()) {
      targets.add(anInterface.asInternalName());
    }
    addSignatureClasses(targets, model.attributes());
    for (var method : model.methods()) {
      if (isPublicApi(method.flags())) {
        addDescriptorClasses(targets, method.methodType().stringValue());
        addSignatureClasses(targets, method.attributes());
      }
    }
    for (var field : model.fields()) {
      if (isPublicApi(field.flags())) {
        addDescriptorClasses(targets, field.fieldType().stringValue());
        addSignatureClasses(targets, field.attributes());
      }
    }
    return targets;
  }

  private static boolean isPublicApi(java.lang.classfile.AccessFlags flags) {
    return flags.has(java.lang.reflect.AccessFlag.PUBLIC)
        || flags.has(java.lang.reflect.AccessFlag.PROTECTED);
  }

  private static void addSignatureClasses(
      Set<String> targets, List<java.lang.classfile.Attribute<?>> attributes) {
    for (var attribute : attributes) {
      if (attribute instanceof java.lang.classfile.attribute.SignatureAttribute signature) {
        addDescriptorClasses(targets, signature.signature().stringValue());
      }
    }
  }

  private static void addDescriptorClasses(Set<String> targets, String descriptor) {
    var names = DESCRIPTOR_CLASS.matcher(descriptor.replace('<', ';').replace('.', ';'));
    while (names.find()) {
      targets.add(names.group(1));
    }
  }

  /**
   * Records {@code owner.name} for method references; field references share the same constant-pool
   * shape and are not member-level method uses.
   */
  private static void addMethodReference(
      Set<String> methodTargets, java.lang.classfile.constantpool.MemberRefEntry ref) {
    if (ref instanceof java.lang.classfile.constantpool.MethodRefEntry
        || ref instanceof java.lang.classfile.constantpool.InterfaceMethodRefEntry) {
      methodTargets.add(ref.owner().asInternalName() + "." + ref.name().stringValue());
    }
  }

  /** Strongly connected components that span two or more runtime modules. */
  static List<String> crossModulePackageCycles(
      Map<String, Set<String>> refs, Map<String, String> packageModule) {
    Tarjan tarjan = new Tarjan(refs);
    List<String> cycles = new ArrayList<>();
    for (Set<String> component : tarjan.stronglyConnectedComponents()) {
      Set<String> modules = new TreeSet<>();
      for (String pkg : component) {
        modules.add(packageModule.get(pkg));
      }
      if (modules.size() >= 2) {
        cycles.add("packages " + component + " span modules " + modules);
      }
    }
    return cycles;
  }

  /** Tarjan's algorithm over the package reference graph. */
  private static final class Tarjan {
    private final Map<String, Set<String>> graph;
    private final Map<String, Integer> index = new HashMap<>();
    private final Map<String, Integer> low = new HashMap<>();
    private final ArrayDeque<String> stack = new ArrayDeque<>();
    private final Set<String> onStack = new HashSet<>();
    private final List<Set<String>> components = new ArrayList<>();
    private int counter;

    Tarjan(Map<String, Set<String>> graph) {
      this.graph = graph;
      for (String node : new TreeSet<>(graph.keySet())) {
        if (!index.containsKey(node)) {
          strongConnect(node);
        }
      }
    }

    List<Set<String>> stronglyConnectedComponents() {
      return components;
    }

    private void strongConnect(String node) {
      index.put(node, counter);
      low.put(node, counter);
      counter++;
      stack.push(node);
      onStack.add(node);
      for (String successor : graph.getOrDefault(node, Set.of())) {
        if (!index.containsKey(successor)) {
          strongConnect(successor);
          low.put(node, Math.min(low.get(node), low.get(successor)));
        } else if (onStack.contains(successor)) {
          low.put(node, Math.min(low.get(node), index.get(successor)));
        }
      }
      if (low.get(node).equals(index.get(node))) {
        Set<String> component = new TreeSet<>();
        String member;
        do {
          member = stack.pop();
          onStack.remove(member);
          component.add(member);
        } while (!member.equals(node));
        components.add(component);
      }
    }
  }
}
