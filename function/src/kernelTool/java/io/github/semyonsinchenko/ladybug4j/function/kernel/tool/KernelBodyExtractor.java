package io.github.semyonsinchenko.ladybug4j.function.kernel.tool;

import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.InstanceOfTree;
import com.sun.source.tree.LabeledStatementTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.SwitchTree;
import com.sun.source.tree.SynchronizedTree;
import com.sun.source.tree.ThrowTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TryTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Extracts and checks the per-value definition bodies of the {@code *Definitions} sources, then
 * writes the generated {@code KernelBodies} class. It is a build tool: it parses with the JDK's
 * {@code com.sun.source} tree API only, without attribution, and fails the build with {@code
 * <Owner>.<method>: <rule>} when a definition breaks the shape rule.
 *
 * <p>The output is reproducible: bodies are sorted by owner and method, imports are sorted, line
 * endings are {@code \n}, and no timestamp is written.
 */
public final class KernelBodyExtractor {

  private static final String PACKAGE = "io.github.semyonsinchenko.ladybug4j.function.kernel";
  private static final String GENERATED = "KernelBodies.java";

  private static final Set<String> PRIMITIVES =
      Set.of("boolean", "byte", "short", "char", "int", "long", "float", "double");

  /**
   * The borrowed structural-access types of list, array, struct, map, and union definitions: an
   * operand's bounded view access, the arguments of a variable-arity kernel, the batch's output
   * cursors, and the nested comparator. They live in the definitions' own package, so they appear
   * unqualified.
   */
  private static final Set<String> STRUCTURAL =
      Set.of(
          "ValueAccess",
          "ArgumentAccess",
          "ListWriter",
          "PatternCache",
          "RegexCache",
          "DistanceScratch",
          "ValueWriter",
          "PathWriter",
          "StructWriter",
          "UnionWriter",
          "NestedComparator");

  private KernelBodyExtractor() {}

  /** Command line: {@code <definitions-dir> <output-dir>}. */
  public static void main(String[] args) throws IOException {
    if (args.length != 2) {
      throw new IllegalArgumentException(
          "usage: KernelBodyExtractor <definitions-dir> <output-dir>");
    }
    generate(Path.of(args[0]), Path.of(args[1]));
  }

  /** Extracts, checks, and writes {@code KernelBodies} into {@code output}. */
  public static void generate(Path definitions, Path output) throws IOException {
    List<Path> sources = definitionFiles(definitions);
    if (sources.isEmpty()) {
      throw new IllegalStateException("no *Definitions.java sources under " + definitions);
    }
    Parsed parsed = parse(sources);
    String source = render(parsed.bodies, parsed.imports);
    Path target = output.resolve(PACKAGE.replace('.', '/')).resolve(GENERATED);
    Files.createDirectories(target.getParent());
    Files.writeString(target, source, StandardCharsets.UTF_8);
  }

  /** The {@code *Definitions.java} files of {@code definitions}, sorted by name. */
  static List<Path> definitionFiles(Path definitions) throws IOException {
    try (var stream = Files.list(definitions)) {
      return stream
          .filter(path -> path.getFileName().toString().endsWith("Definitions.java"))
          .sorted()
          .toList();
    }
  }

  /** Parses and checks every definition, collecting the extracted bodies. */
  static Parsed parse(List<Path> sources) throws IOException {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    if (compiler == null) {
      throw new IllegalStateException("a JDK compiler is required to extract kernel bodies");
    }
    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
    try (StandardJavaFileManager manager =
        compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
      List<JavaFileObject> units = new ArrayList<>();
      for (Path source : sources) {
        for (JavaFileObject unit : manager.getJavaFileObjectsFromPaths(List.of(source))) {
          units.add(unit);
        }
      }
      JavacTask task =
          (JavacTask)
              compiler.getTask(
                  null, manager, diagnostics, List.of("-proc:none", "-nowarn"), null, units);
      Iterable<? extends CompilationUnitTree> parsed = task.parse();
      if (!diagnostics.getDiagnostics().isEmpty()) {
        throw new IllegalStateException(
            "parsing the definition sources failed: " + diagnostics.getDiagnostics());
      }
      Trees trees = Trees.instance(task);
      SourcePositions positions = trees.getSourcePositions();
      List<Body> bodies = new ArrayList<>();
      List<Failure> failures = new ArrayList<>();
      Map<String, String> imports = new LinkedHashMap<>();
      for (CompilationUnitTree unit : parsed) {
        String source = unit.getSourceFile().getCharContent(true).toString();
        readImports(unit, imports);
        for (Tree declaration : unit.getTypeDecls()) {
          if (!(declaration instanceof ClassTree type)) {
            continue;
          }
          String owner = type.getSimpleName().toString();
          if (!owner.endsWith("Definitions")) {
            continue;
          }
          readClass(owner, type, unit, source, positions, bodies, failures);
        }
      }
      bodies.sort(Comparator.comparing(Body::owner).thenComparing(Body::method));
      checkFailurePairs(bodies, failures);
      List<String> sortedImports = new ArrayList<>(new LinkedHashSet<>(imports.values()));
      sortedImports.sort(String::compareTo);
      return new Parsed(bodies, List.copyOf(sortedImports));
    }
  }

  private static void readImports(CompilationUnitTree unit, Map<String, String> imports) {
    for (ImportTree importTree : unit.getImports()) {
      if (importTree.isStatic()) {
        throw new IllegalStateException("static import: " + importTree);
      }
      String qualified = importTree.getQualifiedIdentifier().toString();
      if (qualified.endsWith(".*")) {
        throw new IllegalStateException("wildcard import: " + qualified);
      }
      int dot = qualified.lastIndexOf('.');
      String simple = dot < 0 ? qualified : qualified.substring(dot + 1);
      String previous = imports.putIfAbsent(simple, qualified);
      if (previous != null && !previous.equals(qualified)) {
        throw new IllegalStateException(
            "conflicting imports: " + previous + " and " + qualified + " as " + simple);
      }
    }
  }

  private static void readClass(
      String owner,
      ClassTree type,
      CompilationUnitTree unit,
      String source,
      SourcePositions positions,
      List<Body> bodies,
      List<Failure> failures) {
    List<MethodTree> methods = new ArrayList<>();
    for (Tree member : type.getMembers()) {
      if (member instanceof MethodTree method && !method.getName().contentEquals("<init>")) {
        methods.add(method);
      }
    }
    for (MethodTree method : methods) {
      String name = method.getName().toString();
      if (name.contains("$")) {
        throw fail(owner, name, "identifier contains `$`");
      }
      boolean failure = name.endsWith("Failure");
      checkModifiers(owner, name, method);
      List<String> parameterTypes = new ArrayList<>();
      List<String> parameterNames = new ArrayList<>();
      boolean sink = false;
      for (VariableTree parameter : method.getParameters()) {
        String parameterType = parameter.getType().toString();
        if (!allowedParameter(parameterType)) {
          throw fail(owner, name, "parameter type " + parameterType);
        }
        if (isErrorSink(parameterType)) {
          if (sink) {
            throw fail(owner, name, "more than one ErrorSink parameter");
          }
          sink = true;
        } else if (sink) {
          throw fail(owner, name, "ErrorSink parameter is not last");
        }
        parameterTypes.add(parameterType);
        parameterNames.add(parameter.getName().toString());
      }
      String returnType = method.getReturnType() == null ? "" : method.getReturnType().toString();
      if (failure) {
        if (!returnType.equals("FunctionValueException")
            && !returnType.endsWith(".FunctionValueException")) {
          throw fail(owner, name, "failure method return type " + returnType);
        }
        if (sink) {
          throw fail(owner, name, "failure method takes an ErrorSink");
        }
      } else {
        if (!PRIMITIVES.contains(returnType)) {
          throw fail(owner, name, "definition return type " + returnType + " is not primitive");
        }
      }
      BlockTree body = method.getBody();
      if (body == null) {
        throw fail(owner, name, "no body");
      }
      List<? extends StatementTree> statements = body.getStatements();
      if (statements.isEmpty() || !(statements.getLast() instanceof ReturnTree result)) {
        throw fail(owner, name, "body does not end with a return");
      }
      for (int i = 0; i < statements.size() - 1; i++) {
        if (statements.get(i) instanceof ReturnTree) {
          throw fail(owner, name, "early return");
        }
        checkEarlyReturns(owner, name, statements.get(i));
      }
      ShapeChecker checker =
          new ShapeChecker(owner, name, sinkNames(parameterNames, parameterTypes));
      for (StatementTree statement : statements) {
        checker.scan(statement, null);
      }
      if (failure) {
        failures.add(new Failure(owner, name, List.copyOf(parameterTypes)));
        continue;
      }
      String statementText = statementsText(unit, source, positions, statements);
      ExpressionTree expression = result.getExpression();
      long start = positions.getStartPosition(unit, expression);
      long end = positions.getEndPosition(unit, expression);
      if (start < 0 || end < start) {
        throw fail(owner, name, "cannot locate the returned expression");
      }
      String resultText = source.substring((int) start, (int) end);
      TotalityScanner totality = new TotalityScanner(sinkNames(parameterNames, parameterTypes));
      for (StatementTree statement : statements) {
        totality.scan(statement, null);
      }
      bodies.add(
          new Body(
              owner,
              name,
              List.copyOf(parameterTypes),
              List.copyOf(parameterNames),
              returnType,
              statementText,
              resultText,
              sink,
              !sink && totality.throwFree,
              totality.throwFree));
    }
  }

  private static String statementsText(
      CompilationUnitTree unit,
      String source,
      SourcePositions positions,
      List<? extends StatementTree> statements) {
    if (statements.size() <= 1) {
      return "";
    }
    // Verbatim from the first statement to the last non-return statement, so the text keeps the
    // source's own line breaks and indentation and can be inlined without re-typing it.
    StatementTree first = statements.getFirst();
    StatementTree last = statements.get(statements.size() - 2);
    long start = positions.getStartPosition(unit, first);
    long end = positions.getEndPosition(unit, last);
    if (start < 0 || end < start) {
      throw new IllegalStateException("cannot locate the statements of the definition");
    }
    return source.substring((int) start, (int) end);
  }

  private static void checkEarlyReturns(String owner, String name, StatementTree statement) {
    new TreeScanner<Void, Void>() {
      @Override
      public Void visitReturn(ReturnTree node, Void unused) {
        throw fail(owner, name, "early return");
      }
    }.scan(statement, null);
  }

  private static Set<String> sinkNames(List<String> names, List<String> types) {
    Set<String> sinks = new LinkedHashSet<>();
    for (int i = 0; i < types.size(); i++) {
      if (isErrorSink(types.get(i))) {
        sinks.add(names.get(i));
      }
    }
    return sinks;
  }

  private static boolean allowedParameter(String type) {
    return PRIMITIVES.contains(type)
        || type.equals("MemorySegment")
        || type.endsWith(".MemorySegment")
        || isErrorSink(type)
        || STRUCTURAL.contains(type);
  }

  private static boolean isErrorSink(String type) {
    return type.equals("ErrorSink") || type.endsWith(".ErrorSink");
  }

  private static void checkModifiers(String owner, String name, MethodTree method) {
    Set<javax.lang.model.element.Modifier> modifiers = method.getModifiers().getFlags();
    if (!modifiers.contains(javax.lang.model.element.Modifier.PUBLIC)
        || !modifiers.contains(javax.lang.model.element.Modifier.STATIC)) {
      throw fail(owner, name, "not public static");
    }
  }

  private static void checkFailurePairs(List<Body> bodies, List<Failure> failureMethods) {
    Map<String, Body> definitions = new LinkedHashMap<>();
    for (Body body : bodies) {
      definitions.put(body.owner() + "." + body.method(), body);
    }
    Map<String, Failure> failures = new LinkedHashMap<>();
    for (Failure failure : failureMethods) {
      failures.put(failure.owner() + "." + failure.method(), failure);
    }
    for (Body definition : definitions.values()) {
      Failure failure = failures.get(definition.owner() + "." + definition.method() + "Failure");
      if (definition.fallible()) {
        if (failure == null) {
          throw fail(definition.owner(), definition.method(), "missing failure method");
        }
        int expected = definition.parameterTypes().size() - 1;
        if (failure.parameterTypes().size() != expected) {
          throw fail(definition.owner(), definition.method(), "missing failure method");
        }
      } else if (failure != null) {
        throw fail(definition.owner(), definition.method(), "unexpected failure method");
      }
    }
    for (Failure failure : failureMethods) {
      String definitionName = failure.method().substring(0, failure.method().length() - 7);
      if (!definitions.containsKey(failure.owner() + "." + definitionName)) {
        throw fail(failure.owner(), failure.method(), "unexpected failure method");
      }
    }
  }

  /** Checks one method body against the shape rule. */
  private static final class ShapeChecker extends TreeScanner<Void, Void> {
    private final String owner;
    private final String method;
    private final Set<String> sinks;

    ShapeChecker(String owner, String method, Set<String> sinks) {
      this.owner = owner;
      this.method = method;
      this.sinks = sinks;
    }

    @Override
    public Void visitNewClass(NewClassTree node, Void unused) {
      throw fail(owner, method, "forbidden `new`");
    }

    @Override
    public Void visitNewArray(NewArrayTree node, Void unused) {
      throw fail(owner, method, "forbidden array creation");
    }

    @Override
    public Void visitLambdaExpression(LambdaExpressionTree node, Void unused) {
      throw fail(owner, method, "forbidden lambda");
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree node, Void unused) {
      throw fail(owner, method, "forbidden method reference");
    }

    @Override
    public Void visitSwitch(SwitchTree node, Void unused) {
      throw fail(owner, method, "forbidden `switch`");
    }

    @Override
    public Void visitSwitchExpression(SwitchExpressionTree node, Void unused) {
      throw fail(owner, method, "forbidden `switch`");
    }

    @Override
    public Void visitTry(TryTree node, Void unused) {
      throw fail(owner, method, "forbidden `try`");
    }

    @Override
    public Void visitThrow(ThrowTree node, Void unused) {
      throw fail(owner, method, "forbidden `throw`");
    }

    @Override
    public Void visitSynchronized(SynchronizedTree node, Void unused) {
      throw fail(owner, method, "forbidden `synchronized`");
    }

    @Override
    public Void visitLabeledStatement(LabeledStatementTree node, Void unused) {
      throw fail(owner, method, "forbidden label");
    }

    @Override
    public Void visitInstanceOf(InstanceOfTree node, Void unused) {
      throw fail(owner, method, "forbidden `instanceof`");
    }

    @Override
    public Void visitLiteral(LiteralTree node, Void unused) {
      if (node.toString().startsWith("\"\"\"")) {
        throw fail(owner, method, "forbidden text block");
      }
      return super.visitLiteral(node, unused);
    }

    @Override
    public Void visitVariable(VariableTree node, Void unused) {
      if (node.getType() == null || node.getType().toString().equals("var")) {
        throw fail(owner, method, "`var` local");
      }
      return super.visitVariable(node, unused);
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
      if (node.getMethodSelect() instanceof IdentifierTree call) {
        throw fail(owner, method, "unqualified call " + call.getName());
      }
      if (!(node.getMethodSelect() instanceof MemberSelectTree select)
          || !(select.getExpression() instanceof IdentifierTree target)) {
        throw fail(owner, method, "unqualified call");
      }
      String name = target.getName().toString();
      if (!sinks.contains(name) && (name.isEmpty() || !Character.isUpperCase(name.charAt(0)))) {
        throw fail(owner, method, "unqualified call " + name + "." + select.getIdentifier());
      }
      return super.visitMethodInvocation(node, unused);
    }

    @Override
    public Void visitIdentifier(IdentifierTree node, Void unused) {
      if (node.getName().toString().contains("$")) {
        throw fail(owner, method, "identifier contains `$`");
      }
      return super.visitIdentifier(node, unused);
    }

    @Override
    public Void visitAssignment(AssignmentTree node, Void unused) {
      return super.visitAssignment(node, unused);
    }

    @Override
    public Void visitCompoundAssignment(CompoundAssignmentTree node, Void unused) {
      return super.visitCompoundAssignment(node, unused);
    }
  }

  private static String render(List<Body> bodies, List<String> imports) throws IOException {
    String fingerprint = fingerprint(bodies, imports);
    StringBuilder out = new StringBuilder();
    out.append("package ").append(PACKAGE).append(";\n\n");
    out.append("/**\n");
    out.append(
        " * Generated by the kernel body extractor from the committed *Definitions sources.\n");
    out.append(" * Do not edit: regeneration must be byte-identical.\n");
    out.append(" */\n");
    out.append("public final class KernelBodies {\n\n");
    out.append("  /** The sorted union of the definition files' imports, fully qualified. */\n");
    out.append("  public static final java.util.List<String> IMPORTS = java.util.List.of(");
    for (int i = 0; i < imports.size(); i++) {
      out.append(i == 0 ? "" : ", ").append(javaString(imports.get(i)));
    }
    out.append(");\n\n");
    out.append("  /** The SHA-256 of the canonical rendering of every body and import. */\n");
    out.append("  public static final String FINGERPRINT = ")
        .append(javaString(fingerprint))
        .append(";\n\n");
    out.append("  private static final java.util.Map<String, KernelBody> BODIES = bodies();\n\n");
    out.append(
        "  /** The body of {@code owner.method}, or {@code null} when no definition has it. */\n");
    out.append("  public static KernelBody body(String owner, String method) {\n");
    out.append("    return BODIES.get(owner + \".\" + method);\n");
    out.append("  }\n\n");
    out.append("  private static java.util.Map<String, KernelBody> bodies() {\n");
    out.append("    java.util.Map<String, KernelBody> bodies = new java.util.HashMap<>();\n");
    for (Body body : bodies) {
      out.append("    bodies.put(")
          .append(javaString(body.owner() + "." + body.method()))
          .append(", new KernelBody(")
          .append(javaString(body.owner()))
          .append(", ")
          .append(javaString(body.method()))
          .append(", java.util.List.of(");
      appendStrings(out, body.parameterTypes());
      out.append("), java.util.List.of(");
      appendStrings(out, body.parameterNames());
      out.append("), ")
          .append(javaString(body.returnType()))
          .append(", ")
          .append(javaString(body.statements()))
          .append(", ")
          .append(javaString(body.resultExpression()))
          .append(", ")
          .append(body.fallible())
          .append(", ")
          .append(body.total())
          .append(", ")
          .append(body.throwFree())
          .append("));\n");
    }
    out.append("    return java.util.Map.copyOf(bodies);\n");
    out.append("  }\n\n");
    out.append("  private KernelBodies() {}\n");
    out.append("}\n");
    return out.toString();
  }

  private static void appendStrings(StringBuilder out, List<String> values) {
    for (int i = 0; i < values.size(); i++) {
      out.append(i == 0 ? "" : ", ").append(javaString(values.get(i)));
    }
  }

  private static String fingerprint(List<Body> bodies, List<String> imports) {
    StringBuilder canonical = new StringBuilder();
    for (String imported : imports) {
      canonical.append("import ").append(imported).append('\n');
    }
    for (Body body : bodies) {
      canonical
          .append(body.owner())
          .append('.')
          .append(body.method())
          .append('(')
          .append(String.join(",", body.parameterTypes()))
          .append(")->")
          .append(body.returnType())
          .append(body.fallible() ? " fallible" : "")
          .append(body.total() ? " total" : "")
          .append(body.throwFree() ? " throw-free\n" : "\n");
      if (!body.statements().isEmpty()) {
        canonical.append(body.statements()).append('\n');
      }
      canonical.append("return ").append(body.resultExpression()).append(";\n");
    }
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by every JDK", e);
    }
  }

  /** A Java string literal, escaping everything that is not printable ASCII. */
  static String javaString(String value) {
    StringBuilder out = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20 || c > 0x7e) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }

  private static IllegalStateException fail(String owner, String method, String rule) {
    return new IllegalStateException(owner + "." + method + ": " + rule);
  }

  /** One extracted definition body, before it is rendered. */
  record Body(
      String owner,
      String method,
      List<String> parameterTypes,
      List<String> parameterNames,
      String returnType,
      String statements,
      String resultExpression,
      boolean fallible,
      boolean total,
      boolean throwFree) {}

  /**
   * The JDK methods a total definition may call: each returns a value for every argument bit
   * pattern and throws nothing.
   */
  private static final Set<String> TOTAL_CALLS =
      Set.of(
          "Boolean.compare",
          "Byte.compare",
          "Byte.toUnsignedInt",
          "Byte.toUnsignedLong",
          "Double.compare",
          "Double.doubleToRawLongBits",
          "Double.isNaN",
          "Float.compare",
          "Float.floatToRawIntBits",
          "Float.isNaN",
          "Integer.compare",
          "Integer.compareUnsigned",
          "Integer.toUnsignedLong",
          "Long.compare",
          "Long.compareUnsigned",
          "Math.abs",
          "Math.max",
          "Math.min",
          "Math.multiplyHigh",
          "Math.rint",
          "Short.compare",
          "Short.toUnsignedInt",
          "Short.toUnsignedLong");

  /**
   * Decides whether a definition body is throw-free: it uses no integer or floating division or
   * remainder (whose operand types the scan does not resolve), and calls only {@link #TOTAL_CALLS}
   * and its error sink's {@code fail()}, so evaluating it on any bit pattern of its inputs returns
   * a value and throws nothing; it may record a failure. A throw-free body without a sink is total.
   * Dense kernel loops read unselected and null lanes for total definitions, and for throw-free
   * fallible ones whose failures they check once per word.
   */
  private static final class TotalityScanner extends TreeScanner<Void, Void> {
    private final Set<String> sinkCalls;
    boolean throwFree = true;

    TotalityScanner(Set<String> sinkNames) {
      Set<String> calls = new java.util.HashSet<>();
      for (String name : sinkNames) {
        calls.add(name + ".fail");
      }
      this.sinkCalls = Set.copyOf(calls);
    }

    @Override
    public Void visitBinary(BinaryTree node, Void unused) {
      if (node.getKind() == Tree.Kind.DIVIDE || node.getKind() == Tree.Kind.REMAINDER) {
        throwFree = false;
      }
      return super.visitBinary(node, unused);
    }

    @Override
    public Void visitCompoundAssignment(CompoundAssignmentTree node, Void unused) {
      if (node.getKind() == Tree.Kind.DIVIDE_ASSIGNMENT
          || node.getKind() == Tree.Kind.REMAINDER_ASSIGNMENT) {
        throwFree = false;
      }
      return super.visitCompoundAssignment(node, unused);
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
      String call = node.getMethodSelect().toString();
      if (!TOTAL_CALLS.contains(call) && !sinkCalls.contains(call)) {
        throwFree = false;
      }
      return super.visitMethodInvocation(node, unused);
    }
  }

  /** One failure method, used only to pair it with its fallible definition. */
  record Failure(String owner, String method, List<String> parameterTypes) {}

  /** The extracted bodies and the sorted import union. */
  record Parsed(List<Body> bodies, List<String> imports) {}
}
