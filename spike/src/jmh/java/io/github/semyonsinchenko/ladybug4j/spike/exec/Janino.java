package io.github.semyonsinchenko.ladybug4j.spike.exec;

import org.codehaus.janino.SimpleCompiler;

/** Compiles one emitted class with Janino into its own class loader, reclaimable with the stage. */
final class Janino {
  private Janino() {}

  static FusedStage compile(String className, String source) {
    SimpleCompiler compiler = new SimpleCompiler();
    compiler.setParentClassLoader(Janino.class.getClassLoader());
    try {
      compiler.cook(source);
      Class<?> type = compiler.getClassLoader().loadClass(JavaEmitter.PACKAGE + "." + className);
      return (FusedStage) type.getDeclaredConstructor().newInstance();
    } catch (Exception failure) {
      throw new IllegalStateException("Janino failed on generated class " + className, failure);
    }
  }
}
