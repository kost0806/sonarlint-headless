package io.github.kost0806.sonarlintheadless;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Decides whether a file is test code. sonarlint-core treats files as MAIN unless told otherwise, and several rules
 * behave differently on test code, so a cheap path-based guess is better than nothing.
 */
final class TestFileHeuristic {

  private static final Set<String> TEST_DIRS = Set.of("test", "tests", "__tests__", "spec", "specs", "testing", "androidtest", "testfixtures");

  // Case-sensitive on purpose: "FooIT.java" is a test, "Audit.java" / "Commit.java" / "Latest.java" are not.
  private static final Pattern TEST_FILE = Pattern.compile(
    "^(?:"
      + ".+(?:Test|Tests|IT|TestCase|Spec)\\.(?:java|kt|kts|scala|groovy|php|cs)"
      + "|(?i:test_.+\\.py|.+_test\\.py|conftest\\.py)"
      + "|(?i:.+[.-](?:test|spec)\\.(?:js|jsx|ts|tsx|mjs|cjs))"
      + "|.+_test\\.go"
      + "|.+_spec\\.rb|.+_test\\.rb"
      + ")$");

  private TestFileHeuristic() {
  }

  static boolean isTest(Path relativePath) {
    var fileName = relativePath.getFileName();
    if (fileName != null && TEST_FILE.matcher(fileName.toString()).matches()) {
      return true;
    }
    var parent = relativePath.getParent();
    if (parent == null) {
      return false;
    }
    for (var segment : parent) {
      if (TEST_DIRS.contains(segment.toString().toLowerCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }
}
