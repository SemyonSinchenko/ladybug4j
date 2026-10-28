package io.github.semyonsinchenko.ladybug4j.tools;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code tools} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class ToolsContracts {

  /** Interactive shell entry placeholder. */
  public static final SupportEntry SHELL =
      placeholder("tools", "Shell", "LBJ-tools-shell", Set.of(StateOwnership.EXECUTION_GLOBAL));

  /** Offline database format inspector entry. */
  public static final SupportEntry INSPECTOR =
      partial(
          "tools",
          "Inspector",
          "LBJ-tools-inspector",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          CapabilityLevel.F1.publishedName()
              + " catalog/metadata and node/CSR inspection on validated "
              + CapabilityLevel.F0.publishedName()
              + " headers of Ladybug v0.21.1 "
              + "storage-version-47 database files; index declarations and storage entries are "
              + "reported from metadata, data/index content pages stay unread, and WAL artifacts "
              + "are inspected by WalInspect instead");

  /** The read-only W0 WAL inspection command. */
  public static final SupportEntry WAL_INSPECT =
      implemented(
          "tools",
          "WalInspect",
          "LBJ-tools-wal-inspect",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          CapabilityLevel.W0.publishedName()
              + ": wal inspect <wal-artifact> [--json] renders deterministic human/JSON reports"
              + " over one explicitly selected active or frozen WAL; no query execution and no"
              + " replay");

  private ToolsContracts() {}

  /** Every {@code tools} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(SHELL, INSPECTOR, WAL_INSPECT);
  }
}
