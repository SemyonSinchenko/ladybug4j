package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.main.Launcher;
import io.github.semyonsinchenko.ladybug4j.main.StartupValidator;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The process-wide logging configuration of an embedding JVM, behind {@link
 * ClientSession#initializeEmbedded}. Engine code logs through {@link System.Logger} and Arrow
 * through SLF4J; both reach {@code java.util.logging}, so one root handler collects them.
 */
final class EmbeddedInitialization {

  static final String ENGINE_LOG = "ladybug4j.log";
  static final String STDOUT_LOG = "java-stdout.log";
  static final String STDERR_LOG = "java-stderr.log";

  /**
   * The applied configuration, or null. Configuration of the process, not data: it is written once
   * under the class lock and never cleared.
   */
  private static Configuration applied;

  private EmbeddedInitialization() {}

  private record Configuration(Path directory, String level) {}

  static synchronized String initialize(String logDirectory, String level) {
    Level julLevel = julLevel(level);
    Path directory = directory(logDirectory);
    Configuration requested = new Configuration(directory, level);
    if (applied != null) {
      if (applied.equals(requested)) {
        return Launcher.version();
      }
      throw new ClientException(
          ClientErrorCodes.INVALID_STATE,
          "embedded logging is already initialized with directory "
              + applied.directory()
              + " and level "
              + applied.level()
              + "; requested directory "
              + directory
              + " and level "
              + level);
    }
    try {
      StartupValidator.validate();
    } catch (StartupValidator.StartupFailure failure) {
      throw new ClientException(ClientErrorCodes.STARTUP, failure.getMessage());
    }
    FileHandler handler = null;
    PrintStream out = null;
    PrintStream err = null;
    try {
      Files.createDirectories(directory);
      handler = new FileHandler(directory.resolve(ENGINE_LOG).toString(), true);
      handler.setEncoding(StandardCharsets.UTF_8.name());
      handler.setFormatter(new LineFormatter());
      handler.setLevel(julLevel);
      out = printStream(directory.resolve(STDOUT_LOG));
      err = printStream(directory.resolve(STDERR_LOG));
    } catch (IOException | RuntimeException failure) {
      if (handler != null) {
        handler.close();
      }
      if (out != null) {
        out.close();
      }
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "the log directory " + directory + " cannot be created or written: " + failure);
    }
    Logger root = LogManager.getLogManager().getLogger("");
    for (Handler existing : root.getHandlers()) {
      root.removeHandler(existing);
      existing.close();
    }
    root.addHandler(handler);
    root.setLevel(julLevel);
    System.setOut(out);
    System.setErr(err);
    applied = requested;
    return Launcher.version();
  }

  private static Level julLevel(String level) {
    if (level == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "log level is null");
    }
    return switch (level) {
      case "DEBUG" -> Level.FINE;
      case "INFO" -> Level.INFO;
      case "WARNING" -> Level.WARNING;
      case "ERROR" -> Level.SEVERE;
      case "OFF" -> Level.OFF;
      default ->
          throw new ClientException(
              ClientErrorCodes.INVALID_ARGUMENT,
              "log level '" + level + "' is not one of DEBUG, INFO, WARNING, ERROR, OFF");
    };
  }

  private static Path directory(String logDirectory) {
    if (logDirectory == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "log directory is null");
    }
    try {
      return Path.of(logDirectory).toAbsolutePath().normalize();
    } catch (InvalidPathException invalid) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "the log directory '" + logDirectory + "' is not a valid path: " + invalid.getMessage());
    }
  }

  private static PrintStream printStream(Path file) throws IOException {
    return new PrintStream(new FileOutputStream(file.toFile(), true), true, StandardCharsets.UTF_8);
  }

  /** One line per record: UTC time, level, logger, message, then a stack trace if any. */
  private static final class LineFormatter extends Formatter {

    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    @Override
    public String format(LogRecord record) {
      StringBuilder line =
          new StringBuilder()
              .append(TIME.format(Instant.ofEpochMilli(record.getMillis())))
              .append(' ')
              .append(record.getLevel().getName())
              .append(' ')
              .append(record.getLoggerName())
              .append(" - ")
              .append(formatMessage(record))
              .append(System.lineSeparator());
      if (record.getThrown() != null) {
        StringWriter trace = new StringWriter();
        record.getThrown().printStackTrace(new PrintWriter(trace));
        line.append(trace);
      }
      return line.toString();
    }
  }
}
