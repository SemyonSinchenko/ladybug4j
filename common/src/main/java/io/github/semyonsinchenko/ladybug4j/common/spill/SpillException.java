package io.github.semyonsinchenko.ladybug4j.common.spill;

/**
 * The managed failure of a spill: the spill quota or the disk is exhausted, a spill file failed a
 * validation check, or the file system failed. The processor reports it as {@code
 * LBJ-processor-spill-failed}; it is never a memory denial, so callers that fall back on memory
 * denials do not treat it as one. The message names the file or limit and the failed check, and is
 * built only on the failure path.
 */
public class SpillException extends RuntimeException {

  public SpillException(String message) {
    super(message);
  }

  public SpillException(String message, Throwable cause) {
    super(message, cause);
  }
}
