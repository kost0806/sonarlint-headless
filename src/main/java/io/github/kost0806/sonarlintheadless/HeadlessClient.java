package io.github.kost0806.sonarlintheadless;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.sonarsource.sonarlint.core.rpc.client.ConfigScopeNotFoundException;
import org.sonarsource.sonarlint.core.rpc.client.ConnectionNotFoundException;
import org.sonarsource.sonarlint.core.rpc.client.SonarLintCancelChecker;
import org.sonarsource.sonarlint.core.rpc.client.SonarLintRpcClientDelegate;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.config.binding.BindingSuggestionDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.plugin.PluginStatusDto;
import org.sonarsource.sonarlint.core.rpc.protocol.backend.tracking.TaintVulnerabilityDto;
import org.sonarsource.sonarlint.core.rpc.protocol.client.binding.AssistBindingParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.binding.AssistBindingResponse;
import org.sonarsource.sonarlint.core.rpc.protocol.client.binding.NoBindingSuggestionFoundParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.connection.AssistCreatingConnectionParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.connection.AssistCreatingConnectionResponse;
import org.sonarsource.sonarlint.core.rpc.protocol.client.connection.ConnectionSuggestionDto;
import org.sonarsource.sonarlint.core.rpc.protocol.client.embeddedserver.EmbeddedServerStartedParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.hotspot.HotspotDetailsDto;
import org.sonarsource.sonarlint.core.rpc.protocol.client.http.GetProxyPasswordAuthenticationResponse;
import org.sonarsource.sonarlint.core.rpc.protocol.client.http.ProxyDto;
import org.sonarsource.sonarlint.core.rpc.protocol.client.http.X509CertificateDto;
import org.sonarsource.sonarlint.core.rpc.protocol.client.issue.IssueDetailsDto;
import org.sonarsource.sonarlint.core.rpc.protocol.client.log.LogParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.message.MessageType;
import org.sonarsource.sonarlint.core.rpc.protocol.client.message.ShowSoonUnsupportedMessageParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.plugin.DidSkipLoadingPluginParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.progress.ReportProgressParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.progress.StartProgressParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.smartnotification.ShowSmartNotificationParams;
import org.sonarsource.sonarlint.core.rpc.protocol.client.telemetry.TelemetryClientLiveAttributesResponse;
import org.sonarsource.sonarlint.core.rpc.protocol.common.ClientFileDto;
import org.sonarsource.sonarlint.core.rpc.protocol.common.Either;
import org.sonarsource.sonarlint.core.rpc.protocol.common.Language;
import org.sonarsource.sonarlint.core.rpc.protocol.common.TokenDto;
import org.sonarsource.sonarlint.core.rpc.protocol.common.UsernamePasswordDto;

/**
 * The "IDE" side of sonarlint-core: answers the backend's callbacks without any UI.
 * Everything interactive (browser, dialogs, binding assistance) is refused or ignored.
 */
final class HeadlessClient implements SonarLintRpcClientDelegate {

  private final HostConfig config;
  private final Map<String, ProjectFileIndex> indexesByScope = new ConcurrentHashMap<>();
  private final Map<String, Boolean> readinessByScope = new ConcurrentHashMap<>();
  private final CompletableFuture<Integer> embeddedServerPort = new CompletableFuture<>();
  private volatile boolean shuttingDown;

  HeadlessClient(HostConfig config) {
    this.config = config;
  }

  void register(ProjectFileIndex index) {
    indexesByScope.put(index.project().scopeId(), index);
  }

  /**
   * From now on the backend's own shutdown noise (e.g. its HTTP client reactor complaining about closed selectors) is
   * logged at DEBUG only.
   */
  void markShuttingDown() {
    shuttingDown = true;
  }

  CompletableFuture<Integer> embeddedServerPort() {
    return embeddedServerPort;
  }

  boolean isReady(String scopeId) {
    return Boolean.TRUE.equals(readinessByScope.get(scopeId));
  }

  static ClientFileDto toDto(ProjectSpec project, Path relativePath) {
    var absolute = project.root().resolve(relativePath);
    return new ClientFileDto(absolute.toUri(), relativePath, project.scopeId(), TestFileHeuristic.isTest(relativePath), null, absolute, null, null, true);
  }

  private ProjectFileIndex index(String configScopeId) throws ConfigScopeNotFoundException {
    var index = indexesByScope.get(configScopeId);
    if (index == null) {
      throw new ConfigScopeNotFoundException();
    }
    return index;
  }

  // --- files ---------------------------------------------------------------------------------------------------

  @Override
  public List<ClientFileDto> listFiles(String configScopeId) throws ConfigScopeNotFoundException {
    var index = index(configScopeId);
    return index.files().stream().map(p -> toDto(index.project(), p)).toList();
  }

  @Override
  public Path getBaseDir(String configScopeId) throws ConfigScopeNotFoundException {
    return index(configScopeId).project().root();
  }

  @Override
  public Map<String, String> getInferredAnalysisProperties(String configScopeId, List<URI> filesToAnalyze) {
    return config.analysisProperties();
  }

  // --- connection ----------------------------------------------------------------------------------------------

  @Override
  public Either<TokenDto, UsernamePasswordDto> getCredentials(String connectionId) throws ConnectionNotFoundException {
    if (!HostConfig.CONNECTION_ID.equals(connectionId)) {
      throw new ConnectionNotFoundException();
    }
    var token = config.token();
    if (token == null) {
      Log.error("No SonarQube token: set the " + config.tokenEnvVar() + " environment variable");
      throw new ConnectionNotFoundException();
    }
    return Either.forLeft(new TokenDto(token));
  }

  @Override
  public String matchSonarProjectBranch(String configurationScopeId, String mainBranchName, Set<String> allBranchesNames,
    SonarLintCancelChecker cancelChecker) {
    // Community Build analyses the main branch only
    return mainBranchName;
  }

  @Override
  public void didChangeMatchedSonarProjectBranch(String configScopeId, String newMatchedBranchName) {
    Log.debug("Matched branch for " + configScopeId + ": " + newMatchedBranchName);
  }

  @Override
  public void didSynchronizeConfigurationScopes(Set<String> configurationScopeIds) {
    Log.info("Synchronized with SonarQube: " + configurationScopeIds);
  }

  @Override
  public void invalidToken(String connectionId) {
    Log.error("SonarQube rejected the token (" + config.tokenEnvVar() + ")");
  }

  @Override
  public List<ProxyDto> selectProxies(URI uri) {
    var selector = ProxySelector.getDefault();
    if (selector == null) {
      return List.of(ProxyDto.NO_PROXY);
    }
    var proxies = selector.select(uri).stream()
      .map(proxy -> {
        if (proxy.type() == Proxy.Type.DIRECT || !(proxy.address() instanceof InetSocketAddress address)) {
          return ProxyDto.NO_PROXY;
        }
        return new ProxyDto(proxy.type(), address.getHostString(), address.getPort());
      })
      .toList();
    return proxies.isEmpty() ? List.of(ProxyDto.NO_PROXY) : proxies;
  }

  @Override
  public GetProxyPasswordAuthenticationResponse getProxyPasswordAuthentication(String host, int port, String protocol, String prompt, String scheme,
    URL targetHost) {
    return new GetProxyPasswordAuthenticationResponse(null, null);
  }

  @Override
  public boolean checkServerTrusted(List<X509CertificateDto> chain, String authType) {
    Log.error("The SonarQube server certificate is not trusted. Pass --trust-store with your company CA.");
    return false;
  }

  // --- analysis lifecycle --------------------------------------------------------------------------------------

  @Override
  public void didChangeAnalysisReadiness(Set<String> configurationScopeIds, boolean areReadyForAnalysis) {
    configurationScopeIds.forEach(id -> readinessByScope.put(id, areReadyForAnalysis));
    Log.info((areReadyForAnalysis ? "Ready for analysis: " : "Not ready for analysis: ") + configurationScopeIds);
  }

  @Override
  public void embeddedServerStarted(EmbeddedServerStartedParams params) {
    embeddedServerPort.complete(params.getPort());
  }

  @Override
  public void didSkipLoadingPlugin(String configurationScopeId, Language language, DidSkipLoadingPluginParams.SkipReason reason, String minVersion,
    String currentVersion) {
    Log.warn("Analyzer for " + language + " not loaded (" + reason + ", required " + minVersion + ", found " + currentVersion + ")");
  }

  @Override
  public void didChangePluginStatuses(String configurationScopeId, List<PluginStatusDto> pluginStatuses) {
    if (Log.isEnabled(Log.Level.DEBUG)) {
      pluginStatuses.forEach(s -> Log.debug("Analyzer " + s.getPluginName() + " " + s.getState() + " " + s.getActualVersion() + " (" + s.getSource() + ")"));
    }
  }

  @Override
  public void startProgress(StartProgressParams params) {
    Log.debug("Progress: " + params.getTitle());
  }

  @Override
  public void reportProgress(ReportProgressParams params) {
    // not shown
  }

  // --- logging and messages ------------------------------------------------------------------------------------

  @Override
  public void log(LogParams params) {
    var level = switch (params.getLevel()) {
      case ERROR -> Log.Level.ERROR;
      case WARN -> Log.Level.WARN;
      case INFO -> Log.Level.INFO;
      case DEBUG -> Log.Level.DEBUG;
      case TRACE -> Log.Level.TRACE;
    };
    if (shuttingDown && level.ordinal() < Log.Level.DEBUG.ordinal()) {
      level = Log.Level.DEBUG;
    }
    if (!Log.isEnabled(level)) {
      return;
    }
    var message = params.getMessage();
    if (params.getStackTrace() != null && Log.isEnabled(Log.Level.DEBUG)) {
      message = message + System.lineSeparator() + params.getStackTrace();
    }
    Log.log(level, "core", message);
  }

  @Override
  public void showMessage(MessageType type, String text) {
    var level = switch (type) {
      case ERROR -> Log.Level.ERROR;
      case WARNING -> Log.Level.WARN;
      case INFO -> Log.Level.INFO;
    };
    Log.log(level, "core", text);
  }

  @Override
  public void showSoonUnsupportedMessage(ShowSoonUnsupportedMessageParams params) {
    Log.warn(params.getText());
  }

  @Override
  public String getClientLiveDescription() {
    return "sonarlint-headless";
  }

  @Override
  public TelemetryClientLiveAttributesResponse getTelemetryLiveAttributes() {
    return new TelemetryClientLiveAttributesResponse(Map.of());
  }

  // --- IDE interactions that do not exist headless -------------------------------------------------------------

  @Override
  public void suggestBinding(Map<String, List<BindingSuggestionDto>> suggestionsByConfigScope) {
    // bindings come from --project path=key
  }

  @Override
  public void suggestConnection(Map<String, List<ConnectionSuggestionDto>> suggestionsByConfigScope) {
    // connection comes from --server-url
  }

  @Override
  public void noBindingSuggestionFound(NoBindingSuggestionFoundParams params) {
    // ignored
  }

  @Override
  public void openUrlInBrowser(URL url) {
    Log.info("(not opening browser) " + url);
  }

  @Override
  public void showSmartNotification(ShowSmartNotificationParams params) {
    Log.info(params.getText());
  }

  @Override
  public void showHotspot(String configurationScopeId, HotspotDetailsDto hotspotDetails) {
    // no UI
  }

  @Override
  public void showIssue(String configurationScopeId, IssueDetailsDto issueDetails) {
    // no UI
  }

  @Override
  public AssistCreatingConnectionResponse assistCreatingConnection(AssistCreatingConnectionParams params, SonarLintCancelChecker cancelChecker) {
    throw new CancellationException("Interactive connection creation is not supported");
  }

  @Override
  public AssistBindingResponse assistBinding(AssistBindingParams params, SonarLintCancelChecker cancelChecker) {
    throw new CancellationException("Interactive binding is not supported");
  }

  @Override
  public void didChangeTaintVulnerabilities(String configurationScopeId, Set<UUID> closedTaintVulnerabilityIds, List<TaintVulnerabilityDto> addedTaintVulnerabilities,
    List<TaintVulnerabilityDto> updatedTaintVulnerabilities) {
    // taint analysis is not part of Community Build
  }
}
