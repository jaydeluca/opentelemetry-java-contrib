/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** Validates every component metadata.yaml, see docs/component-metadata.md. */
abstract class ValidateComponentMetadata : DefaultTask() {

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val metadataFiles: ConfigurableFileCollection

  @get:Input
  abstract val projects: ListProperty<ComponentProject>

  @get:Internal
  abstract val rootDir: DirectoryProperty

  @TaskAction
  fun validate() {
    val root = rootDir.get().asFile
    val validator = ComponentMetadataValidator(projects.get().associateBy { it.dir })
    val errors = mutableListOf<String>()
    val names = mutableMapOf<String, String>()
    val replacedBy = mutableMapOf<String, String>()

    for (file in metadataFiles.files.sortedBy { it.path }) {
      val relative = file.relativeTo(root).invariantSeparatorsPath
      val dir = relative.substringBeforeLast('/', "")
      val result = validator.validate(file.readText(), dir)
      result.errors.forEach { errors.add("$relative: $it") }
      if (result.name != null) {
        names.put(result.name, relative)?.let { errors.add("$relative: name '${result.name}' is already used by $it") }
        result.replacedBy?.let { replacedBy[relative] = it }
      }
    }
    replacedBy.forEach { (file, target) ->
      if (target !in names) errors.add("$file: status.replaced_by: '$target' is not a component name")
      // a component naming itself
      if (names[target] == file) errors.add("$file: status.replaced_by: must name another component")
    }

    if (errors.isNotEmpty()) {
      throw GradleException("Invalid component metadata:\n" + errors.joinToString("\n") { "  $it" })
    }
    logger.lifecycle("Validated ${metadataFiles.files.size} component metadata file(s)")
  }
}
