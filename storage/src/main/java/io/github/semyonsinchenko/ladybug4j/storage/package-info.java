/**
 * Storage contracts: tables, node groups, CSR groups, codecs, indexes, WAL/recovery, and spilling.
 *
 * <p>Native counterpart: {@code src/storage} and {@code src/include/storage} of Ladybug {@code
 * v0.22.1}. This module is read-only in the initial roadmap: index lookups load validated native
 * hash/ART pages or rebuild process-local indexes; writes, checkpoint application, WAL replay, and
 * spilling are explicit placeholders that fail before any durable identifier allocation, file
 * access, or partial-state publication.
 */
package io.github.semyonsinchenko.ladybug4j.storage;
