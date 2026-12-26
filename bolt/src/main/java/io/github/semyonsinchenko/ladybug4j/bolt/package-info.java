/**
 * The Bolt protocol plugin. {@link io.github.semyonsinchenko.ladybug4j.bolt.BoltResultFormat}
 * encodes result rows as Bolt {@code RECORD} messages; {@link
 * io.github.semyonsinchenko.ladybug4j.bolt.BoltConnection} runs one client's Bolt 5.0-5.4 session
 * over streams the host provides. Sockets, TLS and authentication back-ends belong to the host.
 */
package io.github.semyonsinchenko.ladybug4j.bolt;
