package io.github.semyonsinchenko.ladybug4j.main;

/**
 * The modules {@code main} reads with {@code requires static}: the engine runs without them, and
 * reaches their classes only when {@link #present} is true. On the module path a module is present
 * when it is resolved (a launch adds it with {@code --add-modules}); on the class path when its
 * classes are there.
 */
enum OptionalModule {
  /** Generated stages; without it every region runs interpreted. */
  CODEGEN("io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend"),
  /** The format and WAL inspectors of the launcher. */
  TOOLS("io.github.semyonsinchenko.ladybug4j.tools.Inspector");

  /** Whether the module's classes can be loaded. */
  final boolean present;

  OptionalModule(String probeClass) {
    this.present = loadable(probeClass);
  }

  private static boolean loadable(String className) {
    try {
      Class.forName(className, false, OptionalModule.class.getClassLoader());
      return true;
    } catch (ClassNotFoundException | LinkageError absent) {
      return false;
    }
  }
}
