package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A compression codec contract for durable column and CSR chunks.
 *
 * <p>Native counterpart: {@code src/include/storage/compression}. Supported codecs, their
 * identifiers, and their bit layouts are fixture-established facts of tag {@code v0.21.1}; unknown
 * codecs are rejected deterministically, never guessed.
 */
public interface Codec {}
