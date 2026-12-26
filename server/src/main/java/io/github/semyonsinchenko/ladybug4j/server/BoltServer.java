package io.github.semyonsinchenko.ladybug4j.server;

import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.api.Database;
import io.github.semyonsinchenko.ladybug4j.bolt.BoltAuthenticator;
import io.github.semyonsinchenko.ladybug4j.bolt.BoltConnection;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLServerSocketFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The Bolt listener: accepts TCP (or TLS) connections and runs one {@link BoltConnection} per
 * connection on its own virtual thread.
 *
 * <p>Limits: at most {@code maxConnections} connections are open; one beyond is closed at once. A
 * connection silent for longer than the idle timeout between messages is closed, which cancels and
 * releases any result it holds. Shutdown stops accepting, cancels every session's statement, closes
 * their sockets and waits up to the shutdown timeout for the session threads, before Spring closes
 * the database.
 *
 * <p>Threading: one platform thread accepts; sessions run on virtual threads; {@link #stop()} and
 * the counters may be called from any thread.
 */
@Component
public class BoltServer implements SmartLifecycle {

  private static final Logger LOG = LoggerFactory.getLogger(BoltServer.class);
  private static final int BUFFER_BYTES = 64 * 1024;

  private final Database database;
  private final BoltAuthenticator authenticator;
  private final ServerSettings.BoltSettings settings;
  private final ObjectProvider<SslBundles> sslBundles;
  private final Semaphore permits;
  private final Map<Session, Thread> sessions = new ConcurrentHashMap<>();
  private final AtomicLong accepted = new AtomicLong();
  private final AtomicLong refused = new AtomicLong();
  private volatile ServerSocket listener;
  private volatile Thread acceptor;
  private volatile boolean running;

  /** One open connection: its socket and its session. Identity-keyed in the session table. */
  private static final class Session {
    final Socket socket;
    final BoltConnection connection;

    Session(Socket socket, BoltConnection connection) {
      this.socket = socket;
      this.connection = connection;
    }
  }

  public BoltServer(
      Database database,
      BoltAuthenticator authenticator,
      ServerSettings settings,
      ObjectProvider<SslBundles> sslBundles) {
    this.database = database;
    this.authenticator = authenticator;
    this.settings = settings.bolt();
    this.sslBundles = sslBundles;
    if (this.settings.maxConnections() < 1) {
      throw new IllegalStateException("ladybug4j.bolt.max-connections must be at least 1");
    }
    this.permits = new Semaphore(this.settings.maxConnections());
  }

  @Override
  public synchronized void start() {
    if (running) {
      return;
    }
    try {
      ServerSocket socket = openListener();
      socket.bind(new InetSocketAddress(settings.host(), settings.port()));
      listener = socket;
    } catch (IOException failure) {
      throw new UncheckedIOException(
          "Cannot listen for Bolt on " + settings.host() + ":" + settings.port(), failure);
    }
    running = true;
    acceptor = Thread.ofPlatform().name("bolt-accept").daemon().start(this::acceptLoop);
    LOG.info(
        "Bolt listening on {}:{}{}",
        settings.host(),
        listener.getLocalPort(),
        settings.sslBundle().isEmpty() ? "" : " (TLS)");
  }

  private ServerSocket openListener() throws IOException {
    if (settings.sslBundle().isEmpty()) {
      return new ServerSocket();
    }
    SslBundles bundles = sslBundles.getIfAvailable();
    if (bundles == null) {
      throw new IllegalStateException("ladybug4j.bolt.ssl-bundle is set but no SSL bundles exist");
    }
    SSLServerSocketFactory factory =
        bundles.getBundle(settings.sslBundle()).createSslContext().getServerSocketFactory();
    return factory.createServerSocket();
  }

  private void acceptLoop() {
    while (running) {
      Socket socket;
      try {
        socket = listener.accept();
      } catch (IOException failure) {
        if (running) {
          LOG.warn("Bolt accept failed", failure);
        }
        continue;
      }
      if (!permits.tryAcquire()) {
        refused.incrementAndGet();
        LOG.warn(
            "Refused a Bolt connection from {}: {} connections are open",
            socket.getRemoteSocketAddress(),
            settings.maxConnections());
        closeQuietly(socket);
        continue;
      }
      accepted.incrementAndGet();
      startSession(socket);
    }
  }

  private void startSession(Socket socket) {
    BoltConnection connection;
    try {
      socket.setSoTimeout(Math.toIntExact(Math.max(1, settings.idleTimeout().toMillis())));
      socket.setTcpNoDelay(true);
      connection = new BoltConnection(database, authenticator);
    } catch (IOException | RuntimeException failure) {
      LOG.warn("Cannot start a Bolt session", failure);
      closeQuietly(socket);
      permits.release();
      return;
    }
    Session session = new Session(socket, connection);
    Thread serving =
        Thread.ofVirtual().name("bolt-session-" + accepted.get()).unstarted(() -> serve(session));
    sessions.put(session, serving);
    if (!running) {
      // stop() ran between accept and registration and did not see this session.
      end(session);
      return;
    }
    serving.start();
  }

  private void serve(Session session) {
    try {
      session.connection.serve(
          new BufferedInputStream(session.socket.getInputStream(), BUFFER_BYTES),
          new BufferedOutputStream(session.socket.getOutputStream(), BUFFER_BYTES));
    } catch (IOException gone) {
      LOG.debug("Bolt session ended: {}", gone.toString());
    } catch (ClientException | IllegalStateException failure) {
      LOG.warn("Bolt session failed", failure);
    } finally {
      end(session);
    }
  }

  /** Closes a session's statement, connection and socket once, and returns its permit. */
  private void end(Session session) {
    if (sessions.remove(session) == null) {
      return;
    }
    try {
      session.connection.close();
    } catch (RuntimeException failure) {
      LOG.warn("Closing a Bolt session failed", failure);
    } finally {
      closeQuietly(session.socket);
      permits.release();
    }
  }

  @Override
  public void stop() {
    Map<Session, Thread> ending;
    synchronized (this) {
      if (!running) {
        return;
      }
      running = false;
      closeQuietly(listener);
      ending = Map.copyOf(sessions);
    }
    for (Session session : ending.keySet()) {
      // Cancel first: a session blocked waiting for records then fails fast; closing the socket
      // ends one blocked on a read or a write.
      session.connection.interrupt();
      closeQuietly(session.socket);
    }
    long deadline = System.nanoTime() + settings.shutdownTimeout().toNanos();
    for (Thread thread : ending.values()) {
      try {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0 || !thread.join(Duration.ofNanos(remaining))) {
          LOG.warn("A Bolt session did not end within the shutdown timeout");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    for (Session session : ending.keySet()) {
      end(session);
    }
    try {
      Thread thread = acceptor;
      if (thread != null) {
        thread.join(TimeUnit.SECONDS.toMillis(5));
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    LOG.info("Bolt listener stopped");
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  /** The bound port, or {@code -1} before start. */
  public int port() {
    ServerSocket socket = listener;
    return socket == null ? -1 : socket.getLocalPort();
  }

  /** Open connections now. */
  public int openConnections() {
    return sessions.size();
  }

  /** Connections accepted since start. */
  public long acceptedConnections() {
    return accepted.get();
  }

  /** Connections closed at once because {@code maxConnections} were open. */
  public long refusedConnections() {
    return refused.get();
  }

  private static void closeQuietly(java.io.Closeable closeable) {
    try {
      if (closeable != null) {
        closeable.close();
      }
    } catch (IOException ignored) {
      // Already closed or broken: nothing left to release.
    }
  }
}
