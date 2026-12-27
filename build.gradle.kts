import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

plugins {
    id("java")
    id("com.gradleup.shadow") version "9.4.1"
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.23"
    id("xyz.jpenilla.run-paper") version "3.0.2"
    id("com.diffplug.spotless") version "7.0.3"
    id("com.modrinth.minotaur") version "2.10.0"
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

configurations.compileClasspath {
    attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
}

tasks.compileJava {
    options.release.set(21)
    options.compilerArgs.add("-Xlint:deprecation")
}

group = "me.bill.fpp"
version = "2.1.10"

repositories {
    mavenCentral()
    maven("https://maven.enginehub.org/repo/")
    maven("https://repo.extendedclip.com/content/repositories/placeholderapi/")
    maven("https://repo.faststats.dev/releases")
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.lucko.me/")
}

dependencies {
    paperweight.paperDevBundle("26.4.build.67-alpha")

    implementation("dev.faststats.metrics:bukkit:0.22.0")

    compileOnly("me.clip:placeholderapi:2.12.2")
    compileOnly("com.sk89q.worldguard:worldguard-bukkit:7.0.12") {
        exclude("com.google.code.gson", "gson")
        exclude("com.google.guava", "guava")
        exclude("it.unimi.dsi", "fastutil")
    }
    compileOnly("me.lucko:spark-api:0.1-SNAPSHOT")

    // nLogin (nickuc.com's closed-source auth plugin) is a paid plugin with no public Maven
    // artifact, so its API (com.nickuc.login.api.nLoginAPI, used by auth.BotAuthManager's
    // nLogin-specific integration) is deliberately NOT a compile-time dependency here - that would
    // make the whole plugin fail to build for anyone without a private copy of nLogin.jar. See
    // compat.nlogin.NLoginIntegration: it resolves nLogin's API entirely through reflection at
    // runtime instead, so this build has nothing to depend on and nothing to add here.
}

// -- Build ID -----------------------------------------------------------------------------------
// Every build stamps a fresh ID into the jar (fpp-build.properties), read back at runtime by
// util/BuildInfo and shown in the startup banner, /fpp and the GUI credit head - so a jar can always
// be told apart from another with the same version. Format: D<yyMMdd>-<HHmmss UTC>-<4 random hex>.
val buildInfoFile = layout.buildDirectory.file("generated/buildinfo/fpp-build.properties")
val generateBuildInfo =
    tasks.register("generateBuildInfo") {
        description = "Generates a fresh build ID (runs on every build - never up-to-date)."
        val outFile = buildInfoFile.get().asFile
        outputs.file(outFile)
        outputs.upToDateWhen { false }
        val versionString = project.version.toString()
        doLast {
            outFile.parentFile.mkdirs()
            val stamp = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyMMdd-HHmmss"))
            val rnd =
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(4)
            outFile.writeText(
                "build-id=D" + stamp + "-" + rnd + "\n" +
                    "build-type=dev\n" +
                    "build-time=" + Instant.now() + "\n" +
                    "version=" + versionString + "\n",
                Charsets.UTF_8,
            )
            logger.lifecycle("generateBuildInfo: " + outFile.readLines().first())
        }
    }

tasks.processResources {
    dependsOn(generateBuildInfo)
    from(buildInfoFile)
}

// Without the bundled libraries; the plugin to install or upload is the shadow jar below.
tasks.jar {
    archiveClassifier.set("plain")
}

tasks.shadowJar {
    archiveBaseName.set("fake-player-plugin")
    archiveClassifier.set("")
    manifest {
        attributes["Main-Class"] = "me.bill.fakePlayerPlugin.Launcher"
    }
}

tasks.runServer {
    minecraftVersion("26.4")
    jvmArgs("-Xms1G", "-Xmx4G")
}

runPaper.folia.registerTask {
    // Folia has no 26.4 build yet; move this up once one is published.
    minecraftVersion("26.3")
    jvmArgs("-Xms1G", "-Xmx4G")
}

// -- Modrinth -----------------------------------------------------------------------------------
// `./gradlew modrinth` uploads the shadow jar as a release with everything filled in. Modrinth's
// upload page guesses the Minecraft versions from plugin.yml's api-version ('1.21'), so it only finds
// 1.21.x; the list below is what the plugin supports. The auto updater relies on it: servers only
// install releases that list their version. Add `-PmodrinthDebug` for a dry run without uploading.
val supportedMinecraft =
    listOf("1.21") + (1..11).map { "1.21.$it" } +
        listOf("26.1", "26.1.1", "26.1.2", "26.2", "26.3", "26.4", "26.4.1")

modrinth {
    token.set(providers.environmentVariable("MODRINTH_TOKEN"))
    projectId.set("fake-player-plugin-fpp")
    versionNumber.set(project.version.toString())
    versionName.set("Fake Player Plugin 2.0 (FPP) ${project.version}")
    versionType.set("release")
    uploadFile.set(tasks.shadowJar)
    gameVersions.set(supportedMinecraft)
    loaders.set(listOf("paper", "purpur", "folia"))
    detectLoaders.set(false)
    changelog.set(
        providers.fileContents(layout.projectDirectory.file("frontend/wiki/Changelog.md")).asText.map { text ->
            // This version's section, without its heading.
            text
                .replace("\r\n", "\n")
                .substringAfter("## v${project.version} ", "")
                .substringAfter("\n")
                .substringBefore("\n---\n")
                .trim()
                .ifEmpty { throw GradleException("Changelog.md has no section for v${project.version}") }
        },
    )
    debugMode.set(providers.gradleProperty("modrinthDebug").isPresent)
}

spotless {
    java {
        target("src/**/*.java")
        palantirJavaFormat("2.56.0")
        importOrder("java", "javax", "org", "com", "me.bill")
        removeUnusedImports()
        trimTrailingWhitespace()
        endWithNewline()
    }
    kotlinGradle {
        target("*.gradle.kts")
        ktlint()
    }
}
