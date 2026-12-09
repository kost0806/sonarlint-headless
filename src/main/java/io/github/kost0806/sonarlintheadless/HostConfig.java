package io.github.kost0806.sonarlintheadless;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.sonarsource.sonarlint.core.rpc.protocol.common.Language;

/**
 * Everything the host needs to start. Built from command line options by {@link Main}.
 */
public record HostConfig(
  List<ProjectSpec> projects,
  @Nullable URI serverUrl,
  String tokenEnvVar,
  @Nullable Path analyzersDir,
  Path home,
  Duration rescanInterval,
  @Nullable Path trustStore,
  @Nullable String trustStorePassword,
  @Nullable String trustStoreType,
  Map<String, String> analysisProperties,
  Set<Language> languages,
  @Nullable Path nodePath,
  Log.Level logLevel) {

  /**
   * Languages enabled by default. Left out: languages that pull extra on-demand downloads (C/C++/Objective-C, C#,
   * VB.NET) or that only exist in commercial editions. Pass {@code --languages} to change.
   */
  public static final Set<Language> DEFAULT_LANGUAGES = EnumSet.of(
    Language.JAVA, Language.JSP, Language.KOTLIN, Language.SCALA, Language.GO, Language.RUBY, Language.PHP,
    Language.PYTHON, Language.IPYTHON,
    Language.JS, Language.TS, Language.CSS, Language.HTML, Language.XML, Language.JSON, Language.YAML,
    Language.SECRETS, Language.TEXT,
    Language.CLOUDFORMATION, Language.TERRAFORM, Language.KUBERNETES, Language.DOCKER, Language.AZURERESOURCEMANAGER,
    Language.ANSIBLE, Language.GITHUBACTIONS);

  public static final String CONNECTION_ID = "sonarqube";

  public boolean isConnected() {
    return serverUrl != null;
  }

  @Nullable
  public String token() {
    var value = System.getenv(tokenEnvVar);
    return value == null || value.isBlank() ? null : value;
  }

  public Path storageRoot() {
    return home.resolve("storage");
  }

  public Path workDir() {
    return home.resolve("work");
  }

  public Path portFile() {
    return home.resolve("port");
  }
}
