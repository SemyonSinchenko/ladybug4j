package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.StringWriter;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Compiles one emitted Java source class in memory with the JDK compiler ({@code javax.tools}) into
 * its own class loader, reclaimable with the stage. The spike's Java-source variants use it; the
 * engine emits its stages as bytecode and has no source compiler.
 */
final class SourceCompiler {
  private SourceCompiler() {}

  static FusedStage compile(String className, String source) {
    String binaryName = JavaEmitter.PACKAGE + "." + className;
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    if (compiler == null) {
      throw new IllegalStateException("the JDK compiler is not available in this runtime");
    }
    Map<String, ByteArrayOutputStream> classes = new HashMap<>();
    StringWriter diagnostics = new StringWriter();
    try (StandardJavaFileManager files = compiler.getStandardFileManager(null, null, null)) {
      JavaFileManager memory = new MemoryFileManager(files, classes);
      JavaFileObject unit =
          new SimpleJavaFileObject(
              URI.create("string:///" + binaryName.replace('.', '/') + ".java"),
              JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
              return source;
            }
          };
      List<String> options =
          List.of(
              "-classpath",
              System.getProperty("java.class.path"),
              "--add-modules",
              "jdk.incubator.vector",
              "-nowarn",
              "-XDsuppressNotes");
      boolean ok = compiler.getTask(diagnostics, memory, null, options, null, List.of(unit)).call();
      if (!ok) {
        throw new IllegalStateException(
            "javac failed on generated class " + className + ": " + diagnostics);
      }
      ClassLoader loader = new MemoryLoader(classes, SourceCompiler.class.getClassLoader());
      Class<?> type = loader.loadClass(binaryName);
      return (FusedStage) type.getDeclaredConstructor().newInstance();
    } catch (ReflectiveOperationException | java.io.IOException failure) {
      throw new IllegalStateException("cannot load generated class " + className, failure);
    }
  }

  /** Keeps the compiled classes in memory instead of writing class files. */
  private static final class MemoryFileManager
      extends ForwardingJavaFileManager<StandardJavaFileManager> {
    private final Map<String, ByteArrayOutputStream> classes;

    MemoryFileManager(StandardJavaFileManager files, Map<String, ByteArrayOutputStream> classes) {
      super(files);
      this.classes = classes;
    }

    @Override
    public JavaFileObject getJavaFileForOutput(
        Location location, String className, JavaFileObject.Kind kind, FileObject sibling) {
      return new SimpleJavaFileObject(URI.create("mem:///" + className + ".class"), kind) {
        @Override
        public OutputStream openOutputStream() {
          ByteArrayOutputStream bytes = new ByteArrayOutputStream();
          classes.put(className, bytes);
          return bytes;
        }
      };
    }
  }

  /** Defines the compiled classes of one stage. */
  private static final class MemoryLoader extends ClassLoader {
    private final Map<String, ByteArrayOutputStream> classes;

    MemoryLoader(Map<String, ByteArrayOutputStream> classes, ClassLoader parent) {
      super(parent);
      this.classes = classes;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
      ByteArrayOutputStream bytes = classes.get(name);
      if (bytes == null) {
        throw new ClassNotFoundException(name);
      }
      byte[] code = bytes.toByteArray();
      return defineClass(name, code, 0, code.length);
    }
  }
}
