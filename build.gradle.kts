import io.opentelemetry.gradle.OtelJavaExtension
import io.opentelemetry.gradle.metadata.ComponentProject
import io.opentelemetry.gradle.metadata.ValidateComponentMetadata
import java.time.Duration

plugins {
  id("otel.spotless-conventions")

  id("idea")

  id("io.github.gradle-nexus.publish-plugin")
}

apply(from = "version.gradle.kts")

nexusPublishing {
  packageGroup.set("io.opentelemetry")

  repositories {
    // see https://central.sonatype.org/publish/publish-portal-ossrh-staging-api/#configuration
    sonatype {
      nexusUrl.set(uri("https://ossrh-staging-api.central.sonatype.com/service/local/"))
      snapshotRepositoryUrl.set(uri("https://central.sonatype.com/repository/maven-snapshots/"))
      username.set(System.getenv("SONATYPE_USER"))
      password.set(System.getenv("SONATYPE_KEY"))
    }
  }

  connectTimeout.set(Duration.ofMinutes(5))
  clientTimeout.set(Duration.ofMinutes(5))

  transitionCheckOptions {
    // We have many artifacts so Maven Central takes a long time on its compliance checks. This sets
    // the timeout for waiting for the repository to close to a comfortable 50 minutes.
    maxRetries.set(300)
    delayBetween.set(Duration.ofSeconds(10))
  }
}

description = "OpenTelemetry Contrib libraries and utilities for the JVM"

val validateComponentMetadata = tasks.register<ValidateComponentMetadata>("validateComponentMetadata") {
  group = "verification"
  description = "Validates component metadata.yaml files against docs/component-metadata.md."

  metadataFiles.from(
    fileTree(rootDir) {
      include("**/metadata.yaml")
      exclude("**/build/**", "**/.gradle/**", "**/node_modules/**")
    }
  )
  readme.set(layout.projectDirectory.file("README.md"))
  repositoryRoot.set(layout.projectDirectory)
  // resolved after all projects are configured
  projects.putAll(
    provider {
      subprojects
        .filter { it.plugins.hasPlugin("otel.java-conventions") }
        .associate { project ->
          val publication = project.extensions.findByType<PublishingExtension>()
            ?.publications?.findByName("maven") as MavenPublication?
          project.projectDir.relativeTo(rootDir).invariantSeparatorsPath to ComponentProject(
            project.extensions.getByType<OtelJavaExtension>().minJavaVersionSupported.get().majorVersion.toInt(),
            publication?.groupId,
            publication?.artifactId,
          )
        }
    }
  )
  reportFile.set(layout.buildDirectory.file("component-metadata/validated.txt"))
}

tasks.named("check") {
  dependsOn(validateComponentMetadata)
}

if (project.findProperty("skipTests") as String? == "true") {
  subprojects {
    tasks.withType<Test>().configureEach {
      enabled = false
    }
  }
}
