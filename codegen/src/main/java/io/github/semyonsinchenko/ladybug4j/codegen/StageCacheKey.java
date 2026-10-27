package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StringOps;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorOps;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The canonical cache key of one generated stage (design D8): the canonical stage IR text (which
 * already names every column and output physical type, nullability, encoding, kernel version, and
 * kernel template ABI version) plus the template and helper ABI versions, the JDK feature release,
 * the {@code jdk.incubator.vector} module version, the species policy, the string-kernel and date
 * semantics versions, and the verification and fault modes. Literal values are not part of it.
 *
 * <p>Equality is over the full text; the hash code only buckets. The SHA-256 of the text names the
 * generated class and appears in explain, never in a lookup.
 *
 * <p>Lifetime: immutable.
 */
final class StageCacheKey {

  /** The date conversion semantics version: {@code DateParser} of stage 18. */
  static final int DATE_SEMANTICS_VERSION = 1;

  private final String text;
  private final int hash;

  StageCacheKey(String text, int hash) {
    this.text = text;
    this.hash = hash;
  }

  /** The key of {@code ir} compiled under {@code policy} and {@code options}. */
  static StageCacheKey of(StageIR ir, SpeciesPolicy policy, CodegenOptions options) {
    String text =
        ir.canonical()
            + "templates="
            + CodegenTemplates.ABI_VERSION
            + " vector-ops="
            + VectorOps.VERSION
            + " string-ops="
            + StringOps.VERSION
            + " date="
            + DATE_SEMANTICS_VERSION
            + "\njdk="
            + Runtime.version().feature()
            + " vector-module="
            + vectorModuleVersion()
            + "\n"
            + policy.render()
            + "\nverify="
            + options.verify()
            + " fault="
            + options.fault()
            + "\n";
    return new StageCacheKey(text, text.hashCode());
  }

  private static String vectorModuleVersion() {
    return ModuleLayer.boot()
        .findModule("jdk.incubator.vector")
        .flatMap(module -> module.getDescriptor().rawVersion())
        .orElse(Runtime.version().toString());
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
