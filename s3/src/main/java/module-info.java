/** The {@code s3} byte source: S3 and S3-compatible object stores through ranged GETs. */
module io.github.semyonsinchenko.ladybug4j.s3 {
  requires transitive io.github.semyonsinchenko.ladybug4j.storage;
  requires transitive io.github.semyonsinchenko.ladybug4j.common;
  requires java.net.http;

  exports io.github.semyonsinchenko.ladybug4j.s3;

  provides io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider with
      io.github.semyonsinchenko.ladybug4j.s3.S3ByteSources;
}
