package io.github.kost0806.sonarlintheadless;

import java.nio.file.Files;
import java.nio.file.Path;
import javax.annotation.Nullable;

/**
 * A project root registered as one sonarlint-core configuration scope.
 *
 * @param root       absolute, normalized project directory. Symlinks are NOT resolved: the MCP server sends the
 *                   absolute paths the agent uses, so the root must be spelled the same way the agent spells it.
 * @param projectKey SonarQube project key to bind to, or {@code null} for standalone analysis
 * @param scopeId    configuration scope id used in sonarlint-core
 */
public record ProjectSpec(Path root, @Nullable String projectKey, String scopeId) {

  /**
   * Parses {@code <path>[=<projectKey>]}.
   */
  public static ProjectSpec parse(String value) {
    var separator = value.lastIndexOf('=');
    String pathPart = value;
    String key = null;
    if (separator > 0) {
      pathPart = value.substring(0, separator);
      key = value.substring(separator + 1).trim();
      if (key.isEmpty()) {
        key = null;
      }
    }
    var root = Path.of(expandHome(pathPart.trim())).toAbsolutePath().normalize();
    if (!Files.isDirectory(root)) {
      throw new IllegalArgumentException("Project directory does not exist: " + root);
    }
    return new ProjectSpec(root, key, scopeIdFor(root));
  }

  public String name() {
    var fileName = root.getFileName();
    return fileName == null ? root.toString() : fileName.toString();
  }

  public boolean isBound() {
    return projectKey != null;
  }

  static String scopeIdFor(Path root) {
    // The absolute path is unique per project and readable in logs.
    return root.toString();
  }

  static String expandHome(String path) {
    if (path.equals("~") || path.startsWith("~/")) {
      return System.getProperty("user.home") + path.substring(1);
    }
    return path;
  }
}
