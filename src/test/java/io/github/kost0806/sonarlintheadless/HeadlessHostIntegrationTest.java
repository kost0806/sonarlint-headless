package io.github.kost0806.sonarlintheadless;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sonarsource.sonarlint.core.rpc.protocol.common.Language;

/**
 * Starts the host in standalone mode with real analyzers and talks to it exactly like the SonarQube MCP Server's
 * SonarQubeIdeBridgeClient does (same paths, body and Host/Origin headers).
 */
class HeadlessHostIntegrationTest {

  @TempDir
  static Path project;
  @TempDir
  static Path home;

  private static HeadlessHost host;
  private static ProjectSpec spec;
  private static final HttpClient http = HttpClient.newHttpClient();

  @BeforeAll
  static void start() throws Exception {
    write("src/main/java/demo/Foo.java", """
      package demo;

      public class Foo {
        public int compute(int a) {
          int unused = 42;
          return a;
        }
      }
      """);
    write("app/util.py", """
      def check(value):
          leftover = 1
          return value
      """);
    spec = ProjectSpec.parse(project.toString());
    var analyzers = Path.of(System.getProperty("test.analyzers.dir"));
    var config = new HostConfig(List.of(spec), null, "SONAR_TOKEN", analyzers, home, Duration.ofSeconds(1), null, null, null,
      Map.of(), EnumSet.of(Language.JAVA, Language.PYTHON), null, Log.Level.WARN);
    Log.setThreshold(Log.Level.WARN);
    host = new HeadlessHost(config);
    host.start();

    var deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (!host.isReady(spec) && System.nanoTime() < deadline) {
      Thread.sleep(100);
    }
    assertThat(host.isReady(spec)).as("backend ready for analysis").isTrue();
  }

  @AfterAll
  static void stop() {
    if (host != null) {
      host.close();
    }
  }

  @Test
  void status_endpoint_answers_like_an_ide() throws Exception {
    var response = http.send(request("/sonarlint/api/status").GET().build(), HttpResponse.BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(JsonParser.parseString(response.body()).getAsJsonObject().get("ideName").getAsString()).isEqualTo(HeadlessHost.PRODUCT_NAME);
  }

  @Test
  void port_file_is_written() throws IOException {
    assertThat(Files.readString(home.resolve("port"))).isEqualTo(Integer.toString(host.port()));
  }

  @Test
  void analyzes_java_and_python_files() throws Exception {
    var findings = analyze(file("src/main/java/demo/Foo.java"), file("app/util.py"));

    assertThat(findings).extracting("ruleKey", "line", "filePath")
      .contains(
        tuple("java:S1481", 5, file("src/main/java/demo/Foo.java").toString()),
        tuple("python:S1481", 2, file("app/util.py").toString()));
  }

  @Test
  void picks_up_edits_without_notification() throws Exception {
    write("src/main/java/demo/Edited.java", "package demo;\nclass Edited {\n  void f() { int a = 1; }\n}\n");
    host.rescanNow();
    // didUpdateFileSystem is an asynchronous notification: wait until the backend knows the new file
    assertThat(awaitFindings(file("src/main/java/demo/Edited.java"))).extracting("ruleKey").contains("java:S1481");

    write("src/main/java/demo/Edited.java", "package demo;\nclass Edited {\n  int f() { return 1; }\n}\n");

    assertThat(analyze(file("src/main/java/demo/Edited.java"))).extracting("ruleKey").doesNotContain("java:S1481");
  }

  @Test
  void indexes_files_created_after_startup() throws Exception {
    write("app/later/created.py", "def g():\n    tmp = 2\n    return 3\n");

    assertThat(awaitFindings(file("app/later/created.py"))).extracting("ruleKey", "line").contains(tuple("python:S1481", 2));
  }

  @Test
  void rejects_files_outside_registered_projects() throws Exception {
    var response = post(List.of(home.resolve("elsewhere.py")));

    assertThat(response.statusCode()).isEqualTo(500);
    assertThat(response.body()).contains("No files were found to be indexed");
  }

  // --- helpers ---------------------------------------------------------------------------------------------------

  record Finding(String ruleKey, String message, String filePath, int line) {
  }

  private static Path file(String relative) {
    return project.resolve(relative);
  }

  private static void write(String relative, String content) throws IOException {
    var path = project.resolve(relative);
    Files.createDirectories(path.getParent());
    Files.writeString(path, content);
  }

  private static HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + host.port() + path))
      .timeout(Duration.ofSeconds(60))
      .header("Host", "localhost")
      .header("Origin", "http://localhost");
  }

  private static HttpResponse<String> post(List<Path> files) throws Exception {
    var paths = new JsonArray();
    files.forEach(f -> paths.add(f.toString()));
    var body = new JsonObject();
    body.add("fileAbsolutePaths", paths);
    var request = request("/sonarlint/api/analysis/files")
      .header("Content-Type", "application/json")
      .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
      .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static List<Finding> analyze(Path... files) throws Exception {
    var response = post(List.of(files));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    return parse(response.body());
  }

  /**
   * Analyzes a file that was just created, retrying until the host has indexed it.
   */
  private static List<Finding> awaitFindings(Path file) throws Exception {
    var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (true) {
      var response = post(List.of(file));
      if (response.statusCode() == 200) {
        return parse(response.body());
      }
      if (System.nanoTime() > deadline) {
        throw new AssertionError("File never got indexed: " + response.body());
      }
      Thread.sleep(200);
    }
  }

  private static List<Finding> parse(String body) {
    var result = new ArrayList<Finding>();
    for (var element : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("findings")) {
      var o = element.getAsJsonObject();
      var line = o.has("textRange") && !o.get("textRange").isJsonNull() ? o.getAsJsonObject("textRange").get("startLine").getAsInt() : 0;
      result.add(new Finding(o.get("ruleKey").getAsString(), o.get("message").getAsString(), o.get("filePath").getAsString(), line));
    }
    return result;
  }
}
