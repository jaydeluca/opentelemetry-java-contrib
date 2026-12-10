/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.gradle.metadata

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** Validates every component `metadata.yaml` against docs/component-metadata.md. */
@CacheableTask
abstract class ValidateComponentMetadata : DefaultTask() {

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val metadataFiles: ConfigurableFileCollection

  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val readme: RegularFileProperty

  // metadata paths are reported relative to this directory
  @get:Internal
  abstract val repositoryRoot: DirectoryProperty

  // keyed by project directory relative to the repository root
  @get:Input
  abstract val projects: MapProperty<String, ComponentProject>

  // written on success so the task can be up to date
  @get:OutputFile
  abstract val reportFile: RegularFileProperty

  @TaskAction
  fun validate() {
    val root = repositoryRoot.get().asFile
    val files = metadataFiles.files.associate {
      it.relativeTo(root).invariantSeparatorsPath to it.readText()
    }
    val validator = ComponentMetadataValidator(
      ComponentMetadataValidator.parseReadmeStability(readme.get().asFile.readText()),
      projects.get(),
    )
    val errors = validator.validate(files)
    if (errors.isNotEmpty()) {
      throw GradleException(
        "Invalid component metadata (see docs/component-metadata.md):\n" +
          errors.joinToString("\n") { "  - $it" }
      )
    }
    reportFile.get().asFile.writeText(files.keys.sorted().joinToString("\n", postfix = "\n"))
  }
}
