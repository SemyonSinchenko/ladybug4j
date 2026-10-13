package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.tools.Inspector;

/**
 * Distribution entry point. Validates mandatory module and platform requirements before anything
 * else and exits non-zero with a diagnostic when they are absent. Version and support-matrix output
 * is generated from the support registry, so compatibility claims never depend on hand-maintained
 * prose. The {@code inspect <file> [--json]} subcommand runs the read-only F0 format inspector.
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
    if (args.length > 0 && args[0].equals("inspect")) {
      String[] rest = new String[args.length - 1];
      System.arraycopy(args, 1, rest, 0, rest.length);
      int exit = Inspector.run(rest, System.out, System.err);
      if (exit != 0) {
        System.exit(exit);
      }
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
