package io.github.kost0806.sonarlintheadless;

import java.io.PrintStream;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Minimal stderr logger. stdout is reserved for machine-readable status lines (see {@link Main}).
 */
public final class Log {

  public enum Level {
    ERROR, WARN, INFO, DEBUG, TRACE;

    public static Level parse(String value) {
      return valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
  }

  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
  private static volatile Level threshold = Level.INFO;
  private static volatile PrintStream out = System.err;

  private Log() {
  }

  public static void setThreshold(Level level) {
    threshold = level;
  }

  public static Level threshold() {
    return threshold;
  }

  static void setOutput(PrintStream stream) {
    out = stream;
  }

  public static boolean isEnabled(Level level) {
    return level.ordinal() <= threshold.ordinal();
  }

  public static void log(Level level, String source, String message) {
    if (!isEnabled(level)) {
      return;
    }
    out.printf("%s %-5s [%s] %s%n", LocalTime.now().format(TIME), level, source, message);
  }

  public static void error(String message) {
    log(Level.ERROR, "host", message);
  }

  public static void warn(String message) {
    log(Level.WARN, "host", message);
  }

  public static void info(String message) {
    log(Level.INFO, "host", message);
  }

  public static void debug(String message) {
    log(Level.DEBUG, "host", message);
  }
}
