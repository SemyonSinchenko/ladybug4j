/**
 * The {@code s3} byte source plugin: {@link io.github.semyonsinchenko.ladybug4j.s3.S3ByteSources}
 * serves {@code s3://bucket/key} locations from S3 or an S3-compatible store through SigV4-signed
 * ranged GETs over the JDK HTTP client, read-only, with every object pinned to the entity tag seen
 * at open.
 */
package io.github.semyonsinchenko.ladybug4j.s3;
