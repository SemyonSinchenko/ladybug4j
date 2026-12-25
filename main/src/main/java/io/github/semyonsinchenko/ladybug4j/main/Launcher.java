package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.tools.Inspector;
import io.github.semyonsinchenko.ladybug4j.tools.WalInspect;

/**
 * Distribution entry point. Validates mandatory module and platform requirements before anything
 * else and exits non-zero with a diagnostic when they are absent. Version and support-matrix output
 * is generated from the support registry, so compatibility claims never depend on hand-maintained
 * prose. The {@code inspect <file> [--json]} subcommand runs the read-only F0 format inspector and
 * the {@code wal inspect <artifact> [--json]} subcommand runs the read-only W0 WAL inspector. The
 * {@code --jvm-options} flag prints the required JVM options, one per line, without validating
 * them.
 */
public final class Launcher {

  private static final String VERSION = "0.1.0";

  private Launcher() {}

  public static void main(String[] args) {
    // Printed before validation: a launcher asks for the options before it can pass them.
    if (hasFlag(args, "--jvm-options")) {
      System.out.print(jvmOptions());
      return;
    }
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
    if (args.length > 0
        && (args[0].equals("inspect") || args[0].equals("wal"))
        && !OptionalModule.TOOLS.present) {
      System.err.println("ladybug4j: the " + args[0] + " command needs the tools module");
      System.exit(2);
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
    if (args.length > 0 && args[0].equals("wal")) {
      String[] rest = new String[args.length - 1];
      System.arraycopy(args, 1, rest, 0, rest.length);
      if (rest.length == 0 || !rest[0].equals("inspect")) {
        System.err.println("ladybug4j: usage: wal inspect <wal-artifact> [--json]");
        System.exit(2);
      }
      String[] inspectArgs = new String[rest.length - 1];
      System.arraycopy(rest, 1, inspectArgs, 0, inspectArgs.length);
      int exit = WalInspect.run(inspectArgs, System.out, System.err);
      if (exit != 0) {
        System.exit(exit);
      }
      return;
    }
    System.out.println("ladybug4j " + VERSION);
    System.out.print(SupportMatrix.toJson(LadybugSupportRegistry.build()));
  }

  /** The build version, as {@code --version} and the default output print it. */
  public static String version() {
    return VERSION;
  }

  /** The required JVM options, one argument per line, as the {@code --jvm-options} flag prints. */
  static String jvmOptions() {
    StringBuilder text = new StringBuilder();
    for (String option : LaunchJvmOptions.all()) {
      text.append(option).append('\n');
    }
    return text.toString();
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
