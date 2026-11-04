package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelEmitter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The canonical cache key of one generated stage: the canonical stage IR text (which names every
 * column and output physical type, nullability, encoding, kernel version, and kernel ABI version),
 * the kernel emitter's ABI version, the extracted definition-body fingerprint, the JDK feature
 * release, and the verification and fault modes. Literal values are not part of it.
 *
 * <p>Equality is over the full text; the hash code only buckets. The SHA-256 of the text names the
 * generated class and appears in explain, never in a lookup.
 *
 * <p>Lifetime: immutable.
 */
final class StageCacheKey {

  private final String text;
  private final int hash;

  StageCacheKey(String text, int hash) {
    this.text = text;
    this.hash = hash;
  }

  /** The key of {@code ir} compiled under {@code options}. */
  static StageCacheKey of(StageIR ir, CodegenOptions options) {
    return of(ir, options, KernelEmitter.VERSION, KernelBodies.FINGERPRINT);
  }

  /** The key under an explicit emitter version and body fingerprint, for key tests. */
  static StageCacheKey of(
      StageIR ir, CodegenOptions options, int emitterVersion, String bodyFingerprint) {
    String text =
        ir.canonical()
            + "emitter="
            + emitterVersion
            + " bodies="
            + bodyFingerprint
            + "\njdk="
            + Runtime.version().feature()
            + "\nverify="
            + options.verify()
            + " fault="
            + options.fault()
            + "\n";
    return new StageCacheKey(text, text.hashCode());
  }

  String text() {
    return text;
  }

  /** The hex SHA-256 of the key text. */
  String digest() {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by every JDK", e);
    }
  }

  /** The generated class's simple name: {@code Stage_} and 16 hex digits of the digest. */
  String className() {
    return "Stage_" + digest().substring(0, 16);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof StageCacheKey that && hash == that.hash && text.equals(that.text);
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public String toString() {
    return className();
  }
}
