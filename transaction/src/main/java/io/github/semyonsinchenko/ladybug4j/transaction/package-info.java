/**
 * Transaction contracts: transactions, read snapshots, and MVCC versioning.
 *
 * <p>Native counterpart: {@code src/transaction} and {@code src/include/transaction} of Ladybug
 * {@code v0.21.1}. Write behavior is initially a placeholder per the roadmap: commit raises the
 * stable unsupported-feature diagnostic before any durable state is allocated or published.
 */
package io.github.semyonsinchenko.ladybug4j.transaction;
