package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.processor.StageBackend;
import java.nio.file.Path;

/**
 * The optional {@code codegen} module ({@link OptionalModule#CODEGEN}): {@code main} reaches it
 * only through this class and only when {@link #AVAILABLE}, so the engine runs interpreted without
 * it.
 */
final class CodegenSupport {

  /** Whether the {@code codegen} module's classes can be loaded. */
  static final boolean AVAILABLE = OptionalModule.CODEGEN.present;

  private CodegenSupport() {}

  /** The default code generation options, or {@code null} without the {@code codegen} module. */
  static CodegenOptions defaultOptions() {
    return AVAILABLE ? CodegenOptions.defaults() : null;
  }

  /**
   * The stage backend of {@code options}, keeping its stage profile under {@code profiles} ({@code
   * null}: in memory only); the interpreter for {@code null} options.
   */
  static StageBackend backend(CodegenOptions options, Path profiles) {
    return options == null ? StageBackend.INTERPRETER : new CodegenBackend(options, profiles);
  }
}
