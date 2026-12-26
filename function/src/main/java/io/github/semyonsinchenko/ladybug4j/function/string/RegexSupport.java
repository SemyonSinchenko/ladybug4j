package io.github.semyonsinchenko.ladybug4j.function.string;

/**
 * Whether the optional {@code re2j} module, which the regex functions run on, is present: resolved
 * in the boot layer on the module path, or its classes loadable on the class path. The binder tests
 * this before it binds a regex call, so without the module no class that imports {@code re2j} is
 * ever loaded.
 */
public final class RegexSupport {

  /** Whether the regex functions can run. */
  public static final boolean AVAILABLE = probe();

  private RegexSupport() {}

  private static boolean probe() {
    try {
      Class<?> matcher =
          Class.forName(
              "io.github.semyonsinchenko.ladybug4j.re2j.Utf8Matcher",
              false,
              RegexSupport.class.getClassLoader());
      return RegexSupport.class.getModule().canRead(matcher.getModule());
    } catch (ClassNotFoundException | LinkageError absent) {
      return false;
    }
  }
}
