package io.github.semyonsinchenko.ladybug4j.spike;

/**
 * Distribution entry point. Validates mandatory module and platform requirements before anything
 * else and exits non-zero with a diagnostic when they are absent.
 */
public final class Launcher {

  private Launcher() {}

  public static void main(String[] args) {
    try {
      StartupValidator.validate();
    } catch (StartupValidator.StartupFailure failure) {
      System.err.println("ladybug4j: " + failure.getMessage());
      System.exit(1);
    }
    System.out.println("ladybug4j 0.1.0");
  }
}
