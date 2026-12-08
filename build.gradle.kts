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

dependencies {
    implementation("org.sonarsource.sonarlint.core:sonarlint-rpc-java-client:$sonarlintCoreVersion")
    implementation("org.sonarsource.sonarlint.core:sonarlint-rpc-impl:$sonarlintCoreVersion")
    implementation("info.picocli:picocli:4.7.7")

    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:3.27.6")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "io.github.kost0806.sonarlintcli.Main"
    applicationName = "sonarlint-cli"
}

tasks.test {
    useJUnitPlatform()
}
