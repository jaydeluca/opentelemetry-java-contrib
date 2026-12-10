/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.gradle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ComponentMetadataValidatorTest {

  private val project = ComponentProject("my-component", "io.opentelemetry.contrib", "opentelemetry-my-component", 8)
  private val validator = ComponentMetadataValidator(mapOf(project.dir to project))

  private val valid = """
    name: my-component
    display_name: My Component
    description: Does things.
    source_path: my-component
    component_types: [library]
    docs_url: https://example.com/docs
    usage: Add the dependency.
    status:
      stability: beta
    artifact:
      group_id: io.opentelemetry.contrib
      artifact_id: opentelemetry-my-component
    min_java_version: 8
    distributions: []
    configurations:
      - type: declarative
        component_key: my/development
        location: tracer_provider.processors[]
        display_name: Declarative
        description: Configure it.
        example:
          language: yaml
          code: |-
            tracer_provider:
              processors:
                - my/development:
                    threshold: 10
        settings:
          - name: threshold
            type: int
            unit: ms
            default: 5
            description: Threshold.
          - name: mode
            type: string
            default: null
            allowed_values: [a, b]
            description: Mode.
  """.trimIndent()

  private fun errors(yaml: String, dir: String = "my-component") = validator.validate(yaml, dir).errors

  private fun assertError(yaml: String, expected: String) {
    val errors = errors(yaml)
    assertTrue(errors.any { it.contains(expected) }, "expected '$expected' in $errors")
  }

  private fun String.replacing(old: String, new: String): String {
    check(contains(old)) { "test setup: '$old' not found" }
    return replace(old, new)
  }

  @Test
  fun valid() {
    val result = validator.validate(valid, "my-component")
    assertEquals(emptyList<String>(), result.errors)
    assertEquals("my-component", result.name)
  }

  @Test
  fun unknownField() = assertError(valid + "\nextra: 1", "extra: is not a known field")

  @Test
  fun missingField() = assertError(valid.replacing("usage: Add the dependency.\n", ""), "usage: is required")

  @Test
  fun blankString() = assertError(valid.replacing("Does things.", "' '"), "description: must be a nonempty string")

  @Test
  fun duplicateKey() = assertError(valid + "\nname: other", "invalid YAML")

  @Test
  fun badStability() = assertError(valid.replacing("beta", "great"), "status.stability: must be one of")

  @Test
  fun replacedByRequiresDeprecated() =
    assertError(valid.replacing("stability: beta", "stability: beta\n  replaced_by: other"), "only allowed with stability 'deprecated'")

  @Test
  fun javaagentRepositoryUrl() =
    assertError(
      valid.replacing("distributions: []", "distributions:\n  - name: javaagent\n    repository_url: https://example.com"),
      "repository_url: must be https://github.com/open-telemetry/opentelemetry-java-instrumentation",
    )

  @Test
  fun componentKeyWithoutLocation() = assertError(valid.replacing("    location: tracer_provider.processors[]\n", ""), "must be supplied together")

  @Test
  fun declarativeExampleMustBeYaml() = assertError(valid.replacing("language: yaml", "language: java"), "must be 'yaml'")

  @Test
  fun examplePlacementMissing() = assertError(valid.replacing("- my/development:", "- other/development:"), "does not contain 'my/development'")

  @Test
  fun exampleShowsUnknownSetting() = assertError(valid.replacing("threshold: 10", "bogus: 10"), "shows 'bogus'")

  @Test
  fun duplicateSettingName() = assertError(valid.replacing("name: mode", "name: threshold"), "'threshold' is duplicated")

  @Test
  fun defaultTypeMismatch() = assertError(valid.replacing("default: 5", "default: \"5\""), "default: must be a int or null")

  @Test
  fun defaultNotInAllowedValues() = assertError(valid.replacing("default: null", "default: c"), "must be one of allowed_values")

  @Test
  fun unitOnlyForNumbers() = assertError(valid.replacing("allowed_values: [a, b]", "unit: ms"), "unit: is only allowed for int and double")

  @Test
  fun allowedValuesOnlyForStrings() =
    assertError(valid.replacing("unit: ms\n", "allowed_values: [a]\n"), "allowed_values: is only allowed for string")

  @Test
  fun sourcePathMustMatchDirectory() {
    val errors = errors(valid, "elsewhere")
    assertTrue(errors.any { it.contains("source_path: is 'my-component' but the file is in 'elsewhere'") }, "$errors")
  }

  @Test
  fun notAGradleProject() {
    val yaml = valid.replacing("source_path: my-component", "source_path: other")
    assertTrue(errors(yaml, "other").any { it.contains("is not a Gradle project directory") })
  }

  @Test
  fun artifactMismatch() = assertError(valid.replacing("opentelemetry-my-component", "opentelemetry-nope"), "artifact.artifact_id: is 'opentelemetry-nope'")

  @Test
  fun artifactRequiredWhenPublished() {
    val yaml = valid.replacing("artifact:\n  group_id: io.opentelemetry.contrib\n  artifact_id: opentelemetry-my-component\n", "")
    assertError(yaml, "artifact: is required")
  }

  @Test
  fun artifactForbiddenWhenNotPublished() {
    val unpublished = ComponentMetadataValidator(mapOf(project.dir to project.copy(group = null, artifactId = null)))
    assertTrue(unpublished.validate(valid, "my-component").errors.any { it.contains("does not publish") })
  }

  @Test
  fun minJavaVersionMismatch() = assertError(valid.replacing("min_java_version: 8", "min_java_version: 11"), "min_java_version: is '11'")
}
