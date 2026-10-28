package io.github.semyonsinchenko.ladybug4j.codegen;

/** Test access to backends with an explicit species, which production code never chooses. */
public final class CodegenBackends {

  private CodegenBackends() {}

  /**
   * A backend whose generated blocks use the {@code vectorBits} species (128, 256, or 512) instead
   * of the running JVM's preferred one. Species above the hardware's size are emulated by the
   * Vector API: correct, but slow.
   */
  public static CodegenBackend withSpecies(CodegenOptions options, int vectorBits) {
    return new CodegenBackend(options, SpeciesPolicy.of(vectorBits));
  }
}
