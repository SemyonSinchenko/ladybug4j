/**
 * The {@code webhdfs} byte source: HDFS and Apache Ozone (HttpFS gateway) through the WebHDFS REST
 * API.
 */
module io.github.semyonsinchenko.ladybug4j.webhdfs {
  requires transitive io.github.semyonsinchenko.ladybug4j.common;
  requires transitive io.github.semyonsinchenko.ladybug4j.storage;
  requires java.net.http;

  exports io.github.semyonsinchenko.ladybug4j.webhdfs;

  provides io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider with
      io.github.semyonsinchenko.ladybug4j.webhdfs.WebHdfsByteSources;
}
