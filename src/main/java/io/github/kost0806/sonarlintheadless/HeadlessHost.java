package io.github.kost0806.sonarlintheadless;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import org.sonarsource.sonarlint.core.rpc.client.ClientJsonRpcLauncher;
import org.sonarsource.sonarlint.core.rpc.impl.BackendJsonRpcLauncher;
import org.sonarsource.sonarlint.core.rpc.protocol.SonarLintRpcServer;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.config.binding.BindingConfigurationDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.config.scope.ConfigurationScopeDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.config.scope.DidAddConfigurationScopesParams;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.connection.config.SonarQubeConnectionConfigurationDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.file.DidUpdateFileSystemParams;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.initialize.BackendCapability;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.initialize.ClientConstantInfoDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.initialize.HttpConfigurationDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.initialize.InitializeParams;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.initialize.JsTsRequirementsDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.initialize.LanguageSpecificRequirements;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.initialize.SslConfigurationDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.initialize.TelemetryClientConstantAttributesDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.log.LogLevel;

/**
 * Runs sonarlint-core in this JVM with its embedded HTTP server enabled, so that the SonarQube MCP Server can use it
 * like a running SonarQube for IDE instance ({@code SONARQUBE_IDE_PORT}).
 */
public final class HeadlessHost implements AutoCloseable {

  public static final String PRODUCT_NAME = "SonarLint Headless";
  private static final String VERSION = "0.1.0";

  private final HostConfig config;
  private final HeadlessClient client;
  private final List<ProjectFileIndex> indexes = new ArrayList<>();
  @Nullable
  private BackendJsonRpcLauncher backendLauncher;
  @Nullable
  private ClientJsonRpcLauncher clientLauncher;
  @Nullable
  private SonarLintRpcServer server;
  private int port = -1;

  public HeadlessHost(HostConfig config) {
    this.config = config;
    this.client = new HeadlessClient(config);
  }

  /**
   * Starts the backend and returns the port of the embedded server.
   */
  public int start() throws Exception {
    validate();
    Files.createDirectories(config.storageRoot());
    Files.createDirectories(config.workDir());
    // A port file left by a killed process would announce readiness too early (e.g. to a container health check).
    Files.deleteIfExists(config.portFile());

    // Files must be known before the scopes are added: the backend lists them right away.
    for (var project : config.projects()) {
      var index = new ProjectFileIndex(project, this::onFilesChanged);
      index.initialScan();
      client.register(index);
      indexes.add(index);
    }

    // In-process JSON-RPC. java.nio Pipe instead of PipedInput/OutputStream: the latter break ("Pipe broken") when
    // the last writing thread dies, which happens with lsp4j's short-lived request threads.
    var clientToServer = Pipe.open();
    var serverToClient = Pipe.open();
    backendLauncher = new BackendJsonRpcLauncher(Channels.newInputStream(clientToServer.source()), Channels.newOutputStream(serverToClient.sink()));
    clientLauncher = new ClientJsonRpcLauncher(Channels.newInputStream(serverToClient.source()), Channels.newOutputStream(clientToServer.sink()), client);
    server = clientLauncher.getServerProxy();

    server.initialize(initializeParams()).get(2, TimeUnit.MINUTES);
    server.getConfigurationService().didAddConfigurationScopes(new DidAddConfigurationScopesParams(scopes()));

    port = client.embeddedServerPort().get(30, TimeUnit.SECONDS);
    if (port <= 0) {
      throw new IllegalStateException("Embedded server could not start: ports 64120-64130 are all in use (is SonarQube for IDE running?)");
    }
    indexes.forEach(index -> index.startWatching(config.rescanInterval()));
    Files.writeString(config.portFile(), Integer.toString(port));
    return port;
  }

  public int port() {
    return port;
  }

  public boolean isReady(ProjectSpec project) {
    return client.isReady(project.scopeId());
  }

  /**
   * Forces an immediate rescan of all projects (normally done by file watching / periodic rescan).
   */
  public void rescanNow() {
    indexes.forEach(ProjectFileIndex::rescanNow);
  }

  private void validate() {
    if (config.projects().isEmpty()) {
      throw new IllegalArgumentException("At least one --project is required");
    }
    var bound = config.projects().stream().anyMatch(ProjectSpec::isBound);
    if (bound && !config.isConnected()) {
      throw new IllegalArgumentException("--project <path>=<projectKey> needs --server-url");
    }
    if (config.isConnected() && config.token() == null) {
      throw new IllegalArgumentException("Set the " + config.tokenEnvVar() + " environment variable to a SonarQube user token");
    }
    if (!config.isConnected() && analyzerJars().isEmpty()) {
      throw new IllegalArgumentException("Standalone mode needs analyzer JARs: pass --analyzers-dir, or --server-url to get them from SonarQube");
    }
    var scopeIds = new HashSet<String>();
    for (var project : config.projects()) {
      if (!scopeIds.add(project.scopeId())) {
        throw new IllegalArgumentException("Project registered twice: " + project.root());
      }
    }
  }

  private InitializeParams initializeParams() {
    var capabilities = EnumSet.of(BackendCapability.EMBEDDED_SERVER, BackendCapability.SECURITY_HOTSPOTS);
    if (config.isConnected()) {
      capabilities.add(BackendCapability.FULL_SYNCHRONIZATION);
      capabilities.add(BackendCapability.PROJECT_SYNCHRONIZATION);
    }
    var connections = config.isConnected()
      ? List.of(new SonarQubeConnectionConfigurationDto(HostConfig.CONNECTION_ID, config.serverUrl().toString(), true))
      : List.<SonarQubeConnectionConfigurationDto>of();
    var jsTs = config.nodePath() == null ? null : new JsTsRequirementsDto(config.nodePath(), null);
    return new InitializeParams(
      new ClientConstantInfoDto(PRODUCT_NAME, "sonarlint-headless/" + VERSION),
      new TelemetryClientConstantAttributesDto("sonarlint-headless", PRODUCT_NAME, VERSION, VERSION, Map.of()),
      httpConfiguration(),
      null,
      capabilities,
      config.storageRoot(),
      config.workDir(),
      analyzerJars(),
      Map.of(),
      config.languages(),
      Set.of(),
      Set.of(),
      connections,
      List.of(),
      config.home().toString(),
      Map.of(),
      false,
      new LanguageSpecificRequirements(jsTs, false),
      false,
      null,
      toBackendLogLevel(config.logLevel()));
  }

  private HttpConfigurationDto httpConfiguration() {
    if (config.trustStore() == null) {
      return HttpConfigurationDto.defaultConfig();
    }
    var defaults = HttpConfigurationDto.defaultConfig();
    var ssl = new SslConfigurationDto(config.trustStore(), config.trustStorePassword(), config.trustStoreType(), null, null, null);
    return new HttpConfigurationDto(ssl, defaults.getConnectTimeout(), defaults.getSocketTimeout(), defaults.getConnectionRequestTimeout(), defaults.getResponseTimeout());
  }

  private List<ConfigurationScopeDto> scopes() {
    return config.projects().stream()
      .map(p -> new ConfigurationScopeDto(p.scopeId(), null, p.isBound(), p.name(),
        p.isBound() ? new BindingConfigurationDto(HostConfig.CONNECTION_ID, p.projectKey(), true) : null))
      .toList();
  }

  private Set<Path> analyzerJars() {
    var dir = config.analyzersDir();
    if (dir == null) {
      return Set.of();
    }
    try (var stream = Files.list(dir)) {
      return stream.filter(p -> p.getFileName().toString().endsWith(".jar")).collect(java.util.stream.Collectors.toSet());
    } catch (IOException e) {
      throw new IllegalArgumentException("Cannot read analyzers directory " + dir + ": " + e.getMessage(), e);
    }
  }

  private static LogLevel toBackendLogLevel(Log.Level level) {
    return switch (level) {
      case ERROR -> LogLevel.ERROR;
      case WARN -> LogLevel.WARN;
      case INFO -> LogLevel.INFO;
      case DEBUG -> LogLevel.DEBUG;
      case TRACE -> LogLevel.TRACE;
    };
  }

  private void onFilesChanged(ProjectSpec project, List<Path> added, List<Path> removed) {
    var rpc = server;
    if (rpc == null) {
      return;
    }
    var addedDtos = added.stream().map(p -> HeadlessClient.toDto(project, p)).toList();
    var removedUris = removed.stream().map(p -> project.root().resolve(p).toUri()).toList();
    rpc.getFileService().didUpdateFileSystem(new DidUpdateFileSystemParams(addedDtos, List.of(), removedUris));
  }

  @Override
  public void close() {
    client.markShuttingDown();
    indexes.forEach(ProjectFileIndex::close);
    var rpc = server;
    if (rpc != null) {
      try {
        // also stops the backend side (BackendJsonRpcLauncher.close() is a deprecated no-op)
        rpc.shutdown().get(20, TimeUnit.SECONDS);
      } catch (Exception e) {
        Log.debug("Backend shutdown: " + e.getMessage());
      }
    }
    if (clientLauncher != null) {
      // The backend still writes a few log messages after answering shutdown; closing our end right away makes it
      // print "Broken pipe". Give it a moment.
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      clientLauncher.close();
    }
    try {
      Files.deleteIfExists(config.portFile());
    } catch (IOException ignored) {
      // best effort
    }
  }
}
