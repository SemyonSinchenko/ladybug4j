package io.github.semyonsinchenko.ladybug4j.common.contract;

/**
 * Support status of a public Ladybug4j contract. The meanings are fixed:
 *
 * <ul>
 *   <li>{@code IMPLEMENTED}: all behavior currently declared by the contract is supported for its
 *       listed scope.
 *   <li>{@code PARTIAL}: the supported subset is listed in the entry's scope, and every public path
 *       outside that subset fails deterministically through {@link
 *       io.github.semyonsinchenko.ladybug4j.common.support.Placeholder#fail}.
 *   <li>{@code PLACEHOLDER}: the contract provides only metadata and deterministic rejection; no
 *       behavior is claimed.
 * </ul>
 *
 * <p>A status never claims behavior assigned to a later roadmap stage.
 */
public enum SupportStatus {
  IMPLEMENTED,
  PARTIAL,
  PLACEHOLDER
}
