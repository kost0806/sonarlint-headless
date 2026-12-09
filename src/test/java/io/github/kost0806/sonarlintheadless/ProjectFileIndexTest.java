package io.github.kost0806.sonarlintheadless;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectFileIndexTest {

  @TempDir
  Path dir;

  private final List<List<Path>> added = new CopyOnWriteArrayList<>();
  private final List<List<Path>> removed = new CopyOnWriteArrayList<>();

  private ProjectFileIndex newIndex() {
    return new ProjectFileIndex(ProjectSpec.parse(dir.toString()), (project, a, r) -> {
      added.add(a);
      removed.add(r);
    });
  }

  @Test
  void walk_skips_excluded_directories() throws IOException {
    write("src/App.java");
    write("node_modules/lib/index.js");
    write("build/classes/App.class");
    write(".git/config");

    try (var index = newIndex()) {
      index.initialScan();

      assertThat(index.files()).containsExactly(Path.of("src/App.java"));
    }
  }

  @Test
  void git_listing_honours_gitignore_and_includes_untracked_files() throws Exception {
    assumeTrue(git("init", "-q") == 0, "git not available");
    write(".gitignore", "generated/\n");
    write("src/Tracked.java");
    write("generated/Gen.java");
    assertThat(git("add", "-A")).isZero();
    write("src/Untracked.java");

    try (var index = newIndex()) {
      index.initialScan();

      assertThat(index.files()).containsExactlyInAnyOrder(Path.of(".gitignore"), Path.of("src/Tracked.java"), Path.of("src/Untracked.java"));
    }
  }

  @Test
  void git_listing_drops_tracked_files_deleted_from_disk() throws Exception {
    assumeTrue(git("init", "-q") == 0, "git not available");
    write("a.py");
    write("b.py");
    assertThat(git("add", "-A")).isZero();
    Files.delete(dir.resolve("b.py"));

    try (var index = newIndex()) {
      index.initialScan();

      assertThat(index.files()).containsExactly(Path.of("a.py"));
    }
  }

  @Test
  void rescan_reports_added_and_removed_files() throws IOException {
    write("keep.py");
    write("gone.py");
    try (var index = newIndex()) {
      index.initialScan();
      Files.delete(dir.resolve("gone.py"));
      write("deep/new/added.py");

      index.rescanNow();

      assertThat(index.files()).containsExactlyInAnyOrder(Path.of("keep.py"), Path.of("deep/new/added.py"));
      assertThat(added).containsExactly(List.of(Path.of("deep/new/added.py")));
      assertThat(removed).containsExactly(List.of(Path.of("gone.py")));
    }
  }

  @Test
  void rescan_without_changes_does_not_notify() throws IOException {
    write("keep.py");
    try (var index = newIndex()) {
      index.initialScan();

      index.rescanNow();

      assertThat(added).isEmpty();
    }
  }

  @Test
  void watcher_detects_new_file_in_new_directory() throws Exception {
    write("src/a.py");
    try (var index = newIndex()) {
      index.initialScan();
      index.startWatching(Duration.ZERO);

      write("src/pkg/b.py");

      var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
      while (!index.files().contains(Path.of("src/pkg/b.py")) && System.nanoTime() < deadline) {
        Thread.sleep(100);
      }
      assertThat(index.files()).contains(Path.of("src/pkg/b.py"));
    }
  }

  private void write(String relative) throws IOException {
    write(relative, "x = 1\n");
  }

  private void write(String relative, String content) throws IOException {
    var file = dir.resolve(relative);
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
  }

  private int git(String... args) throws Exception {
    var command = new ArrayList<String>();
    command.add("git");
    command.add("-C");
    command.add(dir.toString());
    command.add("-c");
    command.add("user.email=test@example.com");
    command.add("-c");
    command.add("user.name=test");
    command.addAll(List.of(args));
    try {
      return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    } catch (IOException noGit) {
      return -1;
    }
  }
}
