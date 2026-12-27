/**
 * The unstable model the storage SPI exchanges: scan predicates and row filters, index descriptors,
 * relationship directions, bound captures, temporal bounds, and the scan and index accounting a
 * source records. Exported unqualified; the native provider's engine stays in {@code storage},
 * which only the engine's modules read.
 */
package io.github.semyonsinchenko.ladybug4j.storage.model;
