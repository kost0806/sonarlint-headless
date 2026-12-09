package io.github.kost0806.sonarlintheadless;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectSpecTest {

  @TempDir
  Path dir;

  @Test
  void parses_path_only() {
    var spec = ProjectSpec.parse(dir.toString());

    assertThat(spec.root()).isEqualTo(dir.toAbsolutePath().normalize());
    assertThat(spec.projectKey()).isNull();
    assertThat(spec.isBound()).isFalse();
    assertThat(spec.scopeId()).isEqualTo(spec.root().toString());
  }

  @Test
  void parses_path_and_project_key() {
    var spec = ProjectSpec.parse(dir + "=my-service");

    assertThat(spec.root()).isEqualTo(dir.toAbsolutePath().normalize());
    assertThat(spec.projectKey()).isEqualTo("my-service");
    assertThat(spec.isBound()).isTrue();
  }

  @Test
  void empty_project_key_means_unbound() {
    assertThat(ProjectSpec.parse(dir + "=").projectKey()).isNull();
  }

  @Test
  void normalizes_path() {
    var spec = ProjectSpec.parse(dir.resolve("sub").resolve("..").toString());

    assertThat(spec.root()).isEqualTo(dir.toAbsolutePath().normalize());
  }

  @Test
  void rejects_missing_directory() {
    assertThatThrownBy(() -> ProjectSpec.parse(dir.resolve("missing").toString()))
      .isInstanceOf(IllegalArgumentException.class)
      .hasMessageContaining("does not exist");
  }

  @Test
  void expands_home() {
    assertThat(ProjectSpec.expandHome("~/work")).isEqualTo(System.getProperty("user.home") + "/work");
    assertThat(ProjectSpec.expandHome("/abs/~x")).isEqualTo("/abs/~x");
  }
}
