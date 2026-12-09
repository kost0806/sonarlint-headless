package io.github.kost0806.sonarlintheadless;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;

/**
 * Keeps the list of analyzable files of one project up to date.
 * <p>
 * sonarlint-core only analyzes files it was told about ({@code listFiles} / {@code didUpdateFileSystem}), so files the
 * agent creates after startup must be reported. Content is never sent: the core reads files from disk at analysis time,
 * so edits are picked up without notifications.
 * <p>
 * Listing uses {@code git ls-files --cached --others --exclude-standard} when the project is a git work tree (honours
 * .gitignore), otherwise a directory walk with a fixed exclusion list. Changes are detected with a {@link WatchService}
 * (debounced rescan) plus a periodic rescan as a safety net.
 */
final class ProjectFileIndex implements Closeable {

  interface Listener {
    void onFilesChanged(ProjectSpec project, List<Path> added, List<Path> removed);
  }

  static final Set<String> DEFAULT_EXCLUDED_DIRS = Set.of(
    ".git", ".hg", ".svn", "node_modules", ".gradle", ".idea", ".vscode", "build", "target", "out", "dist",
    ".venv", "venv", "__pycache__", ".mypy_cache", ".pytest_cache", ".tox", ".next", ".nuxt", "coverage");

  private static final Duration DEBOUNCE = Duration.ofMillis(300);
  private static final Duration GIT_TIMEOUT = Duration.ofSeconds(60);

  private final ProjectSpec project;
  private final Listener listener;
  private final ScheduledExecutorService executor;
  private final Set<Path> watchedDirs = new HashSet<>();
  private volatile Set<Path> files = Set.of();
  @Nullable
  private Boolean useGit;
  @Nullable
  private WatchService watchService;
  @Nullable
  private Thread watchThread;
  @Nullable
  private ScheduledFuture<?> pendingRescan;
  private volatile boolean closed;

  ProjectFileIndex(ProjectSpec project, Listener listener) {
    this.project = project;
    this.listener = listener;
    this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
      var t = new Thread(r, "file-index-" + project.name());
      t.setDaemon(true);
      return t;
    });
  }

  ProjectSpec project() {
    return project;
  }

  /**
   * Relative paths of the files currently known.
   */
  Set<Path> files() {
    return files;
  }

  /**
   * Synchronous first listing. Must run before the configuration scope is added to the backend.
   */
  void initialScan() {
    files = Collections.unmodifiableSet(list());
    Log.info("Indexed " + files.size() + " files in " + project.root() + (Boolean.TRUE.equals(useGit) ? " (git)" : " (walk)"));
  }

  /**
   * Starts change detection. A non-positive interval disables the periodic rescan.
   */
  void startWatching(Duration rescanInterval) {
    try {
      watchService = project.root().getFileSystem().newWatchService();
      // synchronously, so that nothing created right after startup is missed
      registerDirectories(files);
      watchThread = new Thread(this::watchLoop, "file-watch-" + project.name());
      watchThread.setDaemon(true);
      watchThread.start();
    } catch (IOException e) {
      Log.warn("File watching unavailable for " + project.root() + ", relying on periodic rescan: " + e.getMessage());
    }
    if (!rescanInterval.isZero() && !rescanInterval.isNegative()) {
      executor.scheduleWithFixedDelay(this::rescanSafely, rescanInterval.toMillis(), rescanInterval.toMillis(), TimeUnit.MILLISECONDS);
    }
  }

  /**
   * Rescans now and waits for the result. Used by tests and on demand.
   */
  void rescanNow() {
    CompletableFuture.runAsync(this::rescanSafely, executor).join();
  }

  private void watchLoop() {
    var service = watchService;
    while (!closed && service != null) {
      WatchKey key;
      try {
        key = service.take();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (Exception closedService) {
        return;
      }
      var dir = (Path) key.watchable();
      for (var event : key.pollEvents()) {
        // Watch new directories right away: files written into them before the debounced rescan runs would
        // otherwise only be found by the periodic rescan.
        if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && event.context() instanceof Path name) {
          var child = dir.resolve(name);
          if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
            registerTree(child);
          }
        }
      }
      if (!key.reset()) {
        synchronized (watchedDirs) {
          watchedDirs.remove((Path) key.watchable());
        }
      }
      scheduleRescan();
    }
  }

  private synchronized void scheduleRescan() {
    if (closed) {
      return;
    }
    if (pendingRescan != null) {
      pendingRescan.cancel(false);
    }
    pendingRescan = executor.schedule(this::rescanSafely, DEBOUNCE.toMillis(), TimeUnit.MILLISECONDS);
  }

  private void rescanSafely() {
    if (closed) {
      return;
    }
    try {
      rescan();
    } catch (Exception e) {
      Log.warn("Rescan of " + project.root() + " failed: " + e.getMessage());
    }
  }

  private void rescan() {
    var current = list();
    var previous = files;
    var added = new ArrayList<Path>();
    for (var path : current) {
      if (!previous.contains(path)) {
        added.add(path);
      }
    }
    var removed = new ArrayList<Path>();
    for (var path : previous) {
      if (!current.contains(path)) {
        removed.add(path);
      }
    }
    files = Collections.unmodifiableSet(current);
    if (!added.isEmpty() || !removed.isEmpty()) {
      Log.debug(project.name() + ": " + added.size() + " file(s) added, " + removed.size() + " removed");
      registerDirectories(added);
      listener.onFilesChanged(project, added, removed);
    }
  }

  private void registerDirectories(Iterable<Path> relativeFiles) {
    if (watchService == null) {
      return;
    }
    var dirs = new HashSet<Path>();
    dirs.add(project.root());
    for (var relative : relativeFiles) {
      var parent = project.root().resolve(relative).getParent();
      while (parent != null && parent.startsWith(project.root()) && dirs.add(parent)) {
        parent = parent.getParent();
      }
    }
    dirs.forEach(this::watch);
  }

  private void registerTree(Path start) {
    try {
      Files.walkFileTree(start, new SimpleFileVisitor<>() {
        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
          if (DEFAULT_EXCLUDED_DIRS.contains(String.valueOf(dir.getFileName()))) {
            return FileVisitResult.SKIP_SUBTREE;
          }
          watch(dir);
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException exc) {
          return FileVisitResult.CONTINUE;
        }
      });
    } catch (IOException e) {
      Log.debug("Cannot watch " + start + ": " + e.getMessage());
    }
  }

  private void watch(Path dir) {
    var service = watchService;
    if (service == null) {
      return;
    }
    synchronized (watchedDirs) {
      if (watchedDirs.contains(dir)) {
        return;
      }
      try {
        dir.register(service, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE);
        watchedDirs.add(dir);
      } catch (IOException e) {
        // e.g. inotify watch limit reached: the periodic rescan still covers this directory
        Log.debug("Cannot watch " + dir + ": " + e.getMessage());
      }
    }
  }

  private Set<Path> list() {
    if (useGit == null || useGit) {
      var fromGit = listWithGit();
      if (fromGit != null) {
        useGit = true;
        return fromGit;
      }
      useGit = false;
    }
    return listWithWalk();
  }

  @Nullable
  private Set<Path> listWithGit() {
    try {
      var process = new ProcessBuilder("git", "-C", project.root().toString(), "ls-files", "-z", "--cached", "--others", "--exclude-standard")
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start();
      byte[] output;
      try (InputStream in = process.getInputStream()) {
        output = readAll(in);
      }
      if (!process.waitFor(GIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        return null;
      }
      if (process.exitValue() != 0) {
        return null;
      }
      var result = new HashSet<Path>();
      for (var entry : new String(output, StandardCharsets.UTF_8).split("\0")) {
        if (entry.isEmpty()) {
          continue;
        }
        var relative = Path.of(entry);
        // --cached also lists tracked files deleted from the work tree, and submodules
        if (Files.isRegularFile(project.root().resolve(relative))) {
          result.add(relative);
        }
      }
      return result;
    } catch (IOException e) {
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    }
  }

  private Set<Path> listWithWalk() {
    var result = new HashSet<Path>();
    var root = project.root();
    try {
      Files.walkFileTree(root, new SimpleFileVisitor<>() {
        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
          if (!dir.equals(root) && DEFAULT_EXCLUDED_DIRS.contains(String.valueOf(dir.getFileName()))) {
            return FileVisitResult.SKIP_SUBTREE;
          }
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
          if (attrs.isRegularFile()) {
            result.add(root.relativize(file));
          }
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException exc) {
          return FileVisitResult.CONTINUE;
        }
      });
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return result;
  }

  private static byte[] readAll(InputStream in) throws IOException {
    var buffer = new ByteArrayOutputStream();
    in.transferTo(buffer);
    return buffer.toByteArray();
  }

  @Override
  public void close() {
    closed = true;
    executor.shutdownNow();
    var service = watchService;
    if (service != null) {
      try {
        service.close();
      } catch (IOException ignored) {
        // best effort
      }
    }
  }
}
