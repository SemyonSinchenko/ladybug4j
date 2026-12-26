package io.github.semyonsinchenko.ladybug4j.s3;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code s3} contract catalog: exactly one support entry for every public contract type of this
 * module. {@code main} adds it to the registry only when the module is present.
 */
public final class S3Contracts {

  /** The {@code s3://} byte source. */
  public static final SupportEntry BYTE_SOURCES =
      partial(
          "s3",
          "S3ByteSources",
          "LBJ-s3-byte-sources",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "read-only s3://bucket/key objects on AWS (virtual-host requests) or an S3-compatible"
              + " endpoint (path-style): HEAD for version and existence, ranged GET pinned to the"
              + " entity tag seen at open, SigV4 signing or anonymous requests, bounded timeouts,"
              + " retries and in-flight requests; no profile files, instance metadata, SSO,"
              + " virtual-host requests for dotted bucket names over TLS, read-ahead or request"
              + " coalescing");

  /** The byte source's configuration. */
  public static final SupportEntry CONFIG =
      implemented(
          "s3",
          "S3Config",
          "LBJ-s3-config",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "endpoint, region, path style, credentials, request timeout, attempts and in-flight"
              + " bound; the standard AWS environment variables");

  /** The SigV4 access key. */
  public static final SupportEntry CREDENTIALS =
      implemented(
          "s3",
          "S3Credentials",
          "LBJ-s3-credentials",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "access key, secret and optional session token; never printed");

  private S3Contracts() {}

  /** Every {@code s3} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(BYTE_SOURCES, CONFIG, CREDENTIALS);
  }
}
