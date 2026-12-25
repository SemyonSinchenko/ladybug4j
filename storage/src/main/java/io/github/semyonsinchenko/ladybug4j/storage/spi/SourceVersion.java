package io.github.semyonsinchenko.ladybug4j.storage.spi;

/**
 * The version of a storage object as its byte source reports it, compared with an open-time
 * baseline to detect a change: an identity (device and inode for a local file, an entity tag or
 * object version for a blob), the size, and the last-modification time in nanoseconds since the
 * epoch. Identity compares with {@code equals} and may be null when the source has none.
 */
public record SourceVersion(Object identity, long sizeBytes, long modifiedNanos) {}
