package io.github.semyonsinchenko.ladybug4j.webhdfs;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code webhdfs} contract catalog: exactly one support entry for every public contract type of
 * this module. {@code main} adds it to the registry only when the module is present.
 */
public final class WebHdfsContracts {

  /** The {@code webhdfs://} and {@code swebhdfs://} byte sources. */
  public static final SupportEntry BYTE_SOURCES =
      partial(
          "webhdfs",
          "WebHdfsByteSources",
          "LBJ-webhdfs-byte-sources",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "read-only files through the WebHDFS REST API of an HDFS name node (following its"
              + " data-node redirect) or an Apache Ozone HttpFS gateway: GETFILESTATUS for"
              + " version and existence, OPEN with offset and length, simple authentication or a"
              + " delegation token, bounded timeouts, retries and in-flight requests; no Kerberos"
              + " (SPNEGO), name-node failover, conditional reads, read-ahead or the Hadoop RPC"
              + " client");

  /** The byte source's configuration. */
  public static final SupportEntry CONFIG =
      implemented(
          "webhdfs",
          "WebHdfsConfig",
          "LBJ-webhdfs-config",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "user name or delegation token, request timeout, attempts and in-flight bound;"
              + " HADOOP_USER_NAME from the environment");

  private WebHdfsContracts() {}

  /** Every {@code webhdfs} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(BYTE_SOURCES, CONFIG);
  }
}
