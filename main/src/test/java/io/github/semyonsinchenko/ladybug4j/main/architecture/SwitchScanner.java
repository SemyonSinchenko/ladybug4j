package io.github.semyonsinchenko.ladybug4j.main.architecture;

import com.sun.source.tree.CaseLabelTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConstantCaseLabelTree;
import com.sun.source.tree.DefaultCaseLabelTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ForLoopTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.SwitchTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WhileLoopTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Attributes Java sources with the javac Tree API and reports switches over closed selector types
 * (any enum, or a sealed class or interface) that have a {@code default} label, and statement
 * switches over an enum that do not name every constant. Open selectors (primitives, boxes, {@code
 * String}, non-sealed classes) are never reported. The analysis writes no class files.
 */
final class SwitchScanner {

  enum SelectorKind {
    ENUM,
    SEALED,
    OPEN
  }

  /** One switch that breaks the rule; {@code toString} is the reviewable report line. */
  record Violation(String source, long line, String selectorType, String reason) {
    @Override
    public String toString() {
      return source + ":" + line + " " + selectorType + " " + reason;
    }
  }

  /** One {@code default} label, open or not, with the member that encloses it. */
  record DefaultSite(
      String source, long line, String member, String selectorType, SelectorKind kind) {}

  record Report(
      int sourceCount, List<Violation> violations, List<DefaultSite> defaults, List<Site> sites) {}

  /**
   * One switch, statement or expression, with the selector's qualified type, its member, and
   * whether it lies inside a {@code for}, {@code while}, or {@code do} body of that member (a
   * lambda or local class body starts a new member scope).
   */
  record Site(String source, long line, String member, String selectorType, boolean inLoop) {
    @Override
    public String toString() {
      return source + ":" + member + " [" + selectorType + "]";
    }
  }

  private SwitchScanner() {}

  /**
   * Analyzes {@code sources} against {@code classpath}. {@code sourceName} maps a file object to
   * the name used in the report. Fails if the sources do not compile.
   */
  static Report scan(
      List<? extends JavaFileObject> sources,
      String classpath,
      StandardJavaFileManager fileManager,
      Function<JavaFileObject, String> sourceName)
      throws IOException {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
    List<String> options =
        List.of(
            "-proc:none",
            "--release",
            "25",
            "--add-modules",
            "jdk.incubator.vector",
            "-implicit:none",
            "-classpath",
            classpath);
    JavacTask task =
        (JavacTask) compiler.getTask(null, fileManager, diagnostics, options, null, sources);
    Iterable<? extends CompilationUnitTree> units = task.parse();
    task.analyze();
    List<String> errors = new ArrayList<>();
    for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
      if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
        errors.add(diagnostic.toString());
      }
    }
    if (!errors.isEmpty()) {
      throw new IllegalStateException(
          "switch scanner sources do not compile:\n" + String.join("\n", errors));
    }
    Trees trees = Trees.instance(task);
    List<Violation> violations = new ArrayList<>();
    List<DefaultSite> defaults = new ArrayList<>();
    List<Site> sites = new ArrayList<>();
    for (CompilationUnitTree unit : units) {
      new Visitor(trees, unit, sourceName.apply(unit.getSourceFile()), violations, defaults, sites)
          .scan(unit, null);
    }
    violations.sort(
        Comparator.comparing(Violation::source)
            .thenComparingLong(Violation::line)
            .thenComparing(Violation::reason));
    defaults.sort(Comparator.comparing(DefaultSite::source).thenComparingLong(DefaultSite::line));
    sites.sort(
        Comparator.comparing(Site::source)
            .thenComparingLong(Site::line)
            .thenComparing(Site::member));
    return new Report(
        sources.size(), List.copyOf(violations), List.copyOf(defaults), List.copyOf(sites));
  }

  private static final class Visitor extends TreePathScanner<Void, Void> {
    private final Trees trees;
    private final CompilationUnitTree unit;
    private final SourcePositions positions;
    private final String source;
    private final List<Violation> violations;
    private final List<DefaultSite> defaults;
    private final List<Site> sites;

    Visitor(
        Trees trees,
        CompilationUnitTree unit,
        String source,
        List<Violation> violations,
        List<DefaultSite> defaults,
        List<Site> sites) {
      this.trees = trees;
      this.unit = unit;
      this.positions = trees.getSourcePositions();
      this.source = source;
      this.violations = violations;
      this.defaults = defaults;
      this.sites = sites;
    }

    @Override
    public Void visitSwitch(SwitchTree tree, Void unused) {
      check(tree, tree.getExpression(), tree.getCases(), true);
      return super.visitSwitch(tree, unused);
    }

    @Override
    public Void visitSwitchExpression(SwitchExpressionTree tree, Void unused) {
      check(tree, tree.getExpression(), tree.getCases(), false);
      return super.visitSwitchExpression(tree, unused);
    }

    private void check(
        Tree switchTree,
        ExpressionTree selector,
        List<? extends CaseTree> cases,
        boolean statement) {
      TypeMirror type = trees.getTypeMirror(new TreePath(getCurrentPath(), selector));
      TypeElement element = typeElement(type);
      SelectorKind kind = kindOf(element);
      String typeName = element == null ? String.valueOf(type) : element.getSimpleName().toString();
      String qualifiedName =
          element == null ? String.valueOf(type) : element.getQualifiedName().toString();
      sites.add(new Site(source, line(switchTree), enclosingMember(), qualifiedName, insideLoop()));
      for (CaseTree caseTree : cases) {
        for (CaseLabelTree label : caseTree.getLabels()) {
          if (label instanceof DefaultCaseLabelTree) {
            long line = line(caseTree);
            defaults.add(new DefaultSite(source, line, enclosingMember(), typeName, kind));
            if (kind != SelectorKind.OPEN) {
              violations.add(
                  new Violation(
                      source, line, typeName, "default over " + kind.name().toLowerCase()));
            }
          }
        }
      }
      if (statement && kind == SelectorKind.ENUM) {
        Set<String> missing = new TreeSet<>();
        for (Element member : element.getEnclosedElements()) {
          if (member.getKind() == ElementKind.ENUM_CONSTANT) {
            missing.add(member.getSimpleName().toString());
          }
        }
        for (CaseTree caseTree : cases) {
          for (CaseLabelTree label : caseTree.getLabels()) {
            if (label instanceof ConstantCaseLabelTree constant) {
              missing.remove(constantName(constant.getConstantExpression()));
            }
          }
        }
        if (!missing.isEmpty()) {
          violations.add(
              new Violation(
                  source,
                  line(switchTree),
                  typeName,
                  "statement switch missing " + String.join(",", missing)));
        }
      }
    }

    private static TypeElement typeElement(TypeMirror type) {
      if (type != null
          && type.getKind() == TypeKind.DECLARED
          && ((DeclaredType) type).asElement() instanceof TypeElement element) {
        return element;
      }
      return null;
    }

    private static SelectorKind kindOf(TypeElement element) {
      if (element == null) {
        return SelectorKind.OPEN;
      }
      if (element.getKind() == ElementKind.ENUM) {
        return SelectorKind.ENUM;
      }
      if (!element.getPermittedSubclasses().isEmpty()) {
        return SelectorKind.SEALED;
      }
      return SelectorKind.OPEN;
    }

    private static String constantName(ExpressionTree expression) {
      return switch (expression) {
        case IdentifierTree identifier -> identifier.getName().toString();
        case MemberSelectTree select -> select.getIdentifier().toString();
        default -> expression.toString();
      };
    }

    private long line(Tree tree) {
      return unit.getLineMap().getLineNumber(positions.getStartPosition(unit, tree));
    }

    /** Whether the current switch lies in a loop body of its enclosing method or lambda. */
    private boolean insideLoop() {
      for (TreePath path = getCurrentPath().getParentPath();
          path != null;
          path = path.getParentPath()) {
        Tree leaf = path.getLeaf();
        if (leaf instanceof MethodTree
            || leaf instanceof ClassTree
            || leaf instanceof LambdaExpressionTree) {
          return false;
        }
        if (leaf instanceof ForLoopTree
            || leaf instanceof EnhancedForLoopTree
            || leaf instanceof WhileLoopTree
            || leaf instanceof DoWhileLoopTree) {
          return true;
        }
      }
      return false;
    }

    /** The enclosing method, field, or (for initializers) class of the current switch. */
    private String enclosingMember() {
      for (TreePath path = getCurrentPath(); path != null; path = path.getParentPath()) {
        Tree leaf = path.getLeaf();
        Tree parent = path.getParentPath() == null ? null : path.getParentPath().getLeaf();
        if (leaf instanceof MethodTree method) {
          return method.getName().toString();
        }
        if (leaf instanceof VariableTree field && parent instanceof ClassTree) {
          return field.getName().toString();
        }
        if (leaf instanceof ClassTree type) {
          return type.getSimpleName() + ".<init>";
        }
      }
      return "-";
    }
  }
}
