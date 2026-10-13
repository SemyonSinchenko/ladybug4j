/**
 * JVM-specific shell and inspector entry contracts.
 *
 * <p>Native counterparts are the native repository-root tools ({@code tools/shell} and {@code
 * tools/wal_dump}), which are not {@code src/} runtime layers. This module depends only on {@code
 * common} and never on {@code main}: tools are entry surfaces over the runtime, not part of it.
 */
package io.github.semyonsinchenko.ladybug4j.tools;
