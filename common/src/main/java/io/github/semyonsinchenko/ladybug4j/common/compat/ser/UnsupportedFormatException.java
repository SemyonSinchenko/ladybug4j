package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

/**
 * The stable error type for well-formed input that names a native format this build does not
 * support: other storage versions, header format versions, or ABI/byte-order assumptions. Raised
 * before any decoded content is exposed, and distinct from {@link FormatException} so callers can
 * separate "this file is corrupt" from "this file is not version 49".
 */
public class UnsupportedFormatException extends FormatException {

  public UnsupportedFormatException(String message) {
    super(message);
  }
}
