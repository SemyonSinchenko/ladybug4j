package io.github.semyonsinchenko.ladybug4j.common.support;

/**
 * The stable error type for unsupported host platforms, raised by {@link PlatformSupport} before
 * any native file is opened. The message names the unmet requirement and never embeds file paths.
 */
public class UnsupportedPlatformException extends RuntimeException {

  public UnsupportedPlatformException(String message) {
    super(message);
  }
}
