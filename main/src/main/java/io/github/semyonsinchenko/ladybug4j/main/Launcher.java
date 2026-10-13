package io.github.semyonsinchenko.ladybug4j.main;

/**
 * Distribution entry point. Validates mandatory module and platform requirements before anything
 * else and exits non-zero with a diagnostic when they are absent. Version and support-matrix output
 * is generated from the support registry, so compatibility claims never depend on hand-maintained
 * prose.
 */
public final class Launcher {

  private static final String VERSION = "0.1.0";

  private Launcher() {}

  public static void main(String[] args) {
    try {
      StartupValidator.validate();
    } catch (StartupValidator.StartupFailure failure) {
      System.err.println("ladybug4j: " + failure.getMessage());
      System.exit(1);
    }
    if (hasFlag(args, "--support-matrix")) {
      System.out.print(SupportMatrix.toJson(LadybugSupportRegistry.build()));
      return;
    }
    System.out.println("ladybug4j " + VERSION);
    System.out.print(SupportMatrix.toJson(LadybugSupportRegistry.build()));
  }

  private static boolean hasFlag(String[] args, String flag) {
    for (String arg : args) {
      if (flag.equals(arg)) {
        return true;
      }
    }
    return false;
  }
}
