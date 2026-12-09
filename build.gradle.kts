plugins {
    java
    application
}

group = "io.github.kost0806"
version = "0.1.0-SNAPSHOT"

val sonarlintCoreVersion: String by project

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories {
    mavenCentral()
}

// Analyzer JARs used only by the integration tests (never bundled: they are SSAL-licensed).
val testAnalyzers: Configuration by configurations.creating {
    isTransitive = false
}

dependencies {
    implementation("org.sonarsource.sonarlint.core:sonarlint-rpc-java-client:$sonarlintCoreVersion")
    implementation("org.sonarsource.sonarlint.core:sonarlint-rpc-impl:$sonarlintCoreVersion")
    implementation("info.picocli:picocli:4.7.7")
    compileOnly("com.google.code.findbugs:jsr305:3.0.2")

    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:3.27.6")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    testAnalyzers("org.sonarsource.java:sonar-java-plugin:8.25.0.42802@jar")
    testAnalyzers("org.sonarsource.python:sonar-python-plugin:5.18.0.31561@jar")
}

val copyTestAnalyzers by tasks.registering(Sync::class) {
    from(testAnalyzers)
    into(layout.buildDirectory.dir("test-analyzers"))
}

application {
    mainClass = "io.github.kost0806.sonarlintheadless.Main"
    applicationName = "sonarlint-headless"
    applicationDefaultJvmArgs = listOf("-Djava.awt.headless=true")
}

// Optional bundled JRE, taken from SonarSource's own sonarlint-backend-cli distribution for the platform:
//   ./gradlew installDist -PjrePlatform=auto        (or linux_x64, linux_aarch64, macosx_x64, macosx_aarch64, windows_x64)
// Without the property the start script uses JAVA_HOME / java on PATH (Java 21+).
val jrePlatform: String? = (findProperty("jrePlatform") as String?)?.let { requested ->
    if (requested != "auto") return@let requested
    val os = System.getProperty("os.name").lowercase()
    val arm = System.getProperty("os.arch").let { it == "aarch64" || it == "arm64" }
    when {
        os.contains("mac") -> if (arm) "macosx_aarch64" else "macosx_x64"
        os.contains("win") -> "windows_x64"
        else -> if (arm) "linux_aarch64" else "linux_x64"
    }
}

val backendDist: Configuration by configurations.creating {
    isTransitive = false
}

if (jrePlatform != null) {
    val ext = if (jrePlatform.startsWith("windows")) "zip" else "tar.gz"
    dependencies {
        backendDist("org.sonarsource.sonarlint.core:sonarlint-backend-cli:$sonarlintCoreVersion:$jrePlatform@$ext")
    }
    distributions.named("main") {
        contents {
            from({ backendDist.map { if (it.name.endsWith(".zip")) zipTree(it) else tarTree(it) } }) {
                include("jre/**")
            }
        }
    }
}

// Prefer the bundled JRE when present.
tasks.startScripts {
    doLast {
        unixScript.writeText(unixScript.readText().replaceFirst(
            "# Determine the Java command to use to start the JVM.",
            "if [ -x \"\$APP_HOME/jre/bin/java\" ] ; then JAVA_HOME=\"\$APP_HOME/jre\" ; fi\n\n# Determine the Java command to use to start the JVM."))
        windowsScript.writeText(windowsScript.readText().replaceFirst(
            "@rem Find java.exe",
            "if exist \"%APP_HOME%\\jre\\bin\\java.exe\" set JAVA_HOME=%APP_HOME%\\jre\r\n\r\n@rem Find java.exe"))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-Xlint:all,-processing,-serial", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    dependsOn(copyTestAnalyzers)
    systemProperty("test.analyzers.dir", layout.buildDirectory.dir("test-analyzers").get().asFile.absolutePath)
    // the MCP server sends "Host: localhost"; the JDK client needs this to do the same
    systemProperty("jdk.httpclient.allowRestrictedHeaders", "host")
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
