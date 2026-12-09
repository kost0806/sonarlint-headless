package io.github.kost0806.sonarlintheadless;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import org.sonarsource.sonarlint.core.rpc.protocol.common.Language;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

@Command(
  name = "sonarlint-headless",
  mixinStandardHelpOptions = true,
  version = "sonarlint-headless " + "0.1.0",
  description = {
    "Runs sonarlint-core without an IDE and exposes its embedded server (ports 64120-64130),",
    "so that the SonarQube MCP Server can analyze local files with analyze_file_list.",
    "Start this first, then start the MCP server with SONARQUBE_IDE_PORT set to the printed port."
  })
public final class Main implements Callable<Integer> {

  @Option(names = {"-p", "--project"}, required = true, paramLabel = "<path>[=<projectKey>]",
    description = "Project root to index. Add =<projectKey> to bind it to the SonarQube project. Repeatable.")
  List<String> projects = new ArrayList<>();

  @Option(names = "--server-url", paramLabel = "<url>", description = "SonarQube (Community Build) URL. Omit for standalone mode.")
  URI serverUrl;

  @Option(names = "--token-env", defaultValue = "SONAR_TOKEN", paramLabel = "<name>",
    description = "Environment variable holding the SonarQube user token (default: ${DEFAULT-VALUE}).")
  String tokenEnv;

  @Option(names = "--analyzers-dir", paramLabel = "<dir>", description = "Directory of analyzer JARs for standalone mode.")
  Path analyzersDir;

  @Option(names = "--home", paramLabel = "<dir>", description = "State directory (default: ~/.sonarlint-headless).")
  Path home;

  @Option(names = "--rescan-interval", defaultValue = "10", paramLabel = "<seconds>",
    description = "Periodic file rescan, in addition to file watching. 0 disables it (default: ${DEFAULT-VALUE}).")
  long rescanSeconds;

  @Option(names = "--trust-store", paramLabel = "<file>", description = "Trust store with the company CA for the SonarQube server.")
  Path trustStore;

  @Option(names = "--trust-store-password-env", paramLabel = "<name>", description = "Environment variable holding the trust store password.")
  String trustStorePasswordEnv;

  @Option(names = "--trust-store-type", defaultValue = "PKCS12", paramLabel = "<type>", description = "Trust store type (default: ${DEFAULT-VALUE}).")
  String trustStoreType;

  @Option(names = {"-D", "--property"}, paramLabel = "<key>=<value>",
    description = "Analysis property for every analysis, e.g. sonar.java.binaries=build/classes. Repeatable.")
  Map<String, String> properties = new LinkedHashMap<>();

  @Option(names = "--languages", split = ",", paramLabel = "<LANG>",
    description = "Enabled languages (default: Java, Kotlin, Go, Ruby, PHP, Python, JS/TS/CSS/HTML, XML/JSON/YAML, IaC, secrets).")
  List<String> languages;

  @Option(names = "--node", paramLabel = "<path>", description = "Node.js executable for JS/TS/CSS analysis (default: auto-detect).")
  Path node;

  @Option(names = "--log-level", defaultValue = "INFO", paramLabel = "<level>", description = "ERROR, WARN, INFO, DEBUG or TRACE (default: ${DEFAULT-VALUE}).")
  String logLevel;

  @Override
  public Integer call() throws Exception {
    var level = Log.Level.parse(logLevel);
    Log.setThreshold(level);
    var config = toConfig(level);

    var host = new HeadlessHost(config);
    var stopped = new CountDownLatch(1);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      Log.info("Shutting down...");
      host.close();
      stopped.countDown();
    }, "shutdown"));

    int port;
    try {
      port = host.start();
    } catch (IllegalArgumentException e) {
      Log.error(e.getMessage());
      return 2;
    }
    // Machine-readable line on stdout; everything else goes to stderr.
    System.out.println("READY port=" + port);
    System.out.flush();
    Log.info("Embedded server listening on 127.0.0.1:" + port + " (port also written to " + config.portFile() + ")");
    Log.info("Start the SonarQube MCP Server with SONARQUBE_IDE_PORT=" + port);
    stopped.await();
    return 0;
  }

  HostConfig toConfig(Log.Level level) {
    var specs = projects.stream().map(ProjectSpec::parse).toList();
    var resolvedHome = home != null ? home : Path.of(System.getProperty("user.home"), ".sonarlint-headless");
    var password = trustStorePasswordEnv == null ? null : System.getenv(trustStorePasswordEnv);
    return new HostConfig(
      specs,
      serverUrl,
      tokenEnv,
      analyzersDir == null ? null : analyzersDir.toAbsolutePath(),
      resolvedHome.toAbsolutePath(),
      Duration.ofSeconds(rescanSeconds),
      trustStore == null ? null : trustStore.toAbsolutePath(),
      password,
      trustStore == null ? null : trustStoreType,
      Map.copyOf(properties),
      parseLanguages(languages),
      node == null ? null : node.toAbsolutePath(),
      level);
  }

  static Set<Language> parseLanguages(List<String> values) {
    if (values == null || values.isEmpty()) {
      return HostConfig.DEFAULT_LANGUAGES;
    }
    var result = EnumSet.noneOf(Language.class);
    for (var value : values) {
      result.add(Language.valueOf(value.trim().toUpperCase(Locale.ROOT)));
    }
    return result;
  }

  public static void main(String... args) {
    var commandLine = new CommandLine(new Main());
    var exitCode = commandLine.execute(args);
    // The backend keeps non-daemon threads alive; exit explicitly.
    System.exit(exitCode);
  }
}
