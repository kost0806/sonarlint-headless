package io.github.kost0806.sonarlintheadless;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TestFileHeuristicTest {

  @ParameterizedTest
  @ValueSource(strings = {
    "src/test/java/demo/FooTest.java",
    "src/main/java/demo/FooTest.java",
    "src/it/java/demo/FooIT.java",
    "tests/test_util.py",
    "app/util_test.py",
    "conftest.py",
    "web/src/button.test.tsx",
    "web/src/button.spec.ts",
    "web/__tests__/button.js",
    "pkg/server/handler_test.go",
    "spec/models/user_spec.rb",
  })
  void detects_test_files(String path) {
    assertThat(TestFileHeuristic.isTest(Path.of(path))).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {
    "src/main/java/demo/Foo.java",
    "src/main/java/demo/Testing.java",
    "src/main/java/demo/Audit.java",
    "src/main/java/demo/Commit.java",
    "src/main/java/demo/Latest.java",
    "app/contest.py",
    "web/src/button.tsx",
    "pkg/server/handler.go",
    "README.md",
  })
  void keeps_main_files(String path) {
    assertThat(TestFileHeuristic.isTest(Path.of(path))).isFalse();
  }
}
