package io.github.semyonsinchenko.ladybug4j.tools;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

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

  /** Offline database/WAL inspector entry. */
  public static final SupportEntry INSPECTOR =
      partial(
          "tools",
          "Inspector",
          "LBJ-tools-inspector",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "F0: read-only inspection of Ladybug v0.21.1 storage-version-47 database files; "
              + "WAL inspection arrives with the storage/wal-read capability");

  private ToolsContracts() {}

  /** Every {@code tools} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(SHELL, INSPECTOR);
  }
}
