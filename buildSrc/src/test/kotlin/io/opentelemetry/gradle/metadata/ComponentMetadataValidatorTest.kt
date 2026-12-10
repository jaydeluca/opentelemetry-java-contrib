/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.gradle.metadata

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ComponentMetadataValidatorTest {

  private val valid = """
    name: my-component
    display_name: My Component
    description: Does `something` useful.
    source_path: my-component
    component_types:
      - library
    docs_url: https://github.com/open-telemetry/opentelemetry-java-contrib/blob/main/my-component/README.md
    usage: Add the artifact to the classpath.
    status:
      stability: alpha
    artifact:
      group_id: io.opentelemetry.contrib
      artifact_id: opentelemetry-my-component
    min_java_version: 8
    distributions:
      - name: javaagent
        repository_url: https://github.com/open-telemetry/opentelemetry-java-instrumentation
    configurations:
      - type: sdk-autoconfiguration
        display_name: SDK autoconfiguration
        description: Set system properties.
        example:
          language: shell
          code: java -Dotel.my.enabled=true -jar app.jar
        settings:
          - name: otel.my.enabled
            type: boolean
            default: false
            description: Enables it.
          - name: otel.my.mode
            type: string
            default: fast
            allowed_values: [fast, slow]
            description: The mode.
      - type: declarative
        component_key: my/development
        location: tracer_provider.processors[]
        display_name: Declarative configuration
        description: Add the processor.
        example:
          language: yaml
          code: |-
            file_format: '1.0'
            tracer_provider:
              processors:
                - batch: {}
                - my/development:
                    timeout: 10
        settings:
          - name: timeout
            type: int
            unit: ms
            default: 5
            description: Timeout.
  """.trimIndent()

  private val validator = ComponentMetadataValidator(
    mapOf("my-component" to "alpha", "other" to "alpha"),
    mapOf(
      "my-component" to ComponentProject(8, "io.opentelemetry.contrib", "opentelemetry-my-component"),
      "unpublished" to ComponentProject(8, null, null),
    ),
  )

  private fun validate(content: String, file: String = "my-component/metadata.yaml") =
    validator.validate(mapOf(file to content))

  @Test
  fun validMetadata() {
    assertThat(validate(valid)).isEmpty()
  }

  @Test
  fun parsesReadmeMaturityTable() {
    val readme = """
      | Status* | Library                                                    |
      | ------- | ---------------------------------------------------------- |
      | beta    | [AWS Resources](./aws-resources/README.md)                 |
      | alpha   | [zstd Compressor](./compressors/compressor-zstd/README.md) |
    """.trimIndent()
    assertThat(ComponentMetadataValidator.parseReadmeStability(readme))
      .containsExactlyInAnyOrderEntriesOf(
        mapOf("aws-resources" to "beta", "compressors/compressor-zstd" to "alpha")
      )
  }

  @Test
  fun invalidYaml() {
    assertThat(validate("name: [")).singleElement().asString().contains("invalid YAML")
    assertThat(validate("$valid\nname: again")).singleElement().asString().contains("invalid YAML")
  }

  @Test
  fun missingAndUnknownFields() {
    val content = valid.replace("usage: Add the artifact to the classpath.\n", "") + "\nextra: true"
    assertThat(validate(content)).containsExactlyInAnyOrder(
      "my-component/metadata.yaml: missing required field 'usage'",
      "my-component/metadata.yaml: extra: unknown field",
    )
  }

  @Test
  fun emptyAndNonStringValues() {
    val content = valid.replace("display_name: My Component", "display_name: \"\"")
      .replace("description: Does `something` useful.", "description: 42")
    assertThat(validate(content)).containsExactlyInAnyOrder(
      "my-component/metadata.yaml: display_name: must not be empty",
      "my-component/metadata.yaml: description: must be a string",
    )
  }

  @Test
  fun sourcePathMustMatchDirectory() {
    assertThat(validate(valid.replace("source_path: my-component", "source_path: my-component/")))
      .containsExactly("my-component/metadata.yaml: source_path: must not have a leading or trailing slash")
    assertThat(validate(valid.replace("source_path: my-component", "source_path: other")))
      .containsExactly(
        "my-component/metadata.yaml: source_path: 'other' does not match the directory containing this file, 'my-component'"
      )
  }

  @Test
  fun componentTypes() {
    val content = valid.replace("  - library", "  - library\n  - library\n  - plugin")
    assertThat(validate(content)).containsExactlyInAnyOrder(
      "my-component/metadata.yaml: component_types[1]: duplicate value 'library'",
      "my-component/metadata.yaml: component_types: unknown type 'plugin', expected one of [agent-extension, library, standalone]",
    )
    assertThat(validate(valid.replace("component_types:\n  - library", "component_types: []")))
      .containsExactly("my-component/metadata.yaml: component_types: must not be empty")
  }

  @Test
  fun docsUrlMustBeHttps() {
    assertThat(validate(valid.replace("docs_url: https://", "docs_url: http://")))
      .containsExactly("my-component/metadata.yaml: docs_url: must be an absolute HTTPS URL")
  }

  @Test
  fun stabilityMustMatchReadme() {
    assertThat(validate(valid.replace("stability: alpha", "stability: beta")))
      .containsExactly(
        "my-component/metadata.yaml: status.stability: 'beta' does not match the root README maturity table ('alpha')"
      )
    assertThat(validate(valid.replace("stability: alpha", "stability: deprecated"))).isEmpty()
    assertThat(validate(valid.replace("stability: alpha", "stability: experimental")))
      .anySatisfy { assertThat(it).contains("unknown stability 'experimental'") }
  }

  @Test
  fun unlistedComponent() {
    val content = valid.replace("source_path: my-component", "source_path: new")
      .replace(Regex("artifact:\n.*\n.*\n"), "")
    assertThat(validate(content, "new/metadata.yaml"))
      .containsExactly("new/metadata.yaml: status.stability: component is not listed in the root README maturity table")
  }

  @Test
  fun replacedBy() {
    val deprecated = valid.replace("stability: alpha", "stability: deprecated\n  replaced_by: other")
    assertThat(validate(deprecated))
      .containsExactly("my-component/metadata.yaml: status.replaced_by: no component named 'other' has metadata in this repository")

    val other = valid.replace("name: my-component", "name: other")
      .replace("source_path: my-component", "source_path: other")
      .replace(Regex("artifact:\n.*\n.*\n"), "")
    assertThat(validator.validate(mapOf("my-component/metadata.yaml" to deprecated, "other/metadata.yaml" to other)))
      .isEmpty()

    assertThat(validate(valid.replace("stability: alpha", "stability: alpha\n  replaced_by: other")))
      .contains("my-component/metadata.yaml: status.replaced_by: only allowed with 'deprecated' stability")
  }

  @Test
  fun duplicateNames() {
    val other = valid.replace("source_path: my-component", "source_path: other")
      .replace(Regex("artifact:\n.*\n.*\n"), "")
    assertThat(validator.validate(mapOf("my-component/metadata.yaml" to valid, "other/metadata.yaml" to other)))
      .containsExactly("other/metadata.yaml: name: 'my-component' is already used by my-component/metadata.yaml")
  }

  @Test
  fun artifactMustMatchBuild() {
    assertThat(validate(valid.replace("artifact_id: opentelemetry-my-component", "artifact_id: wrong")))
      .containsExactly(
        "my-component/metadata.yaml: artifact.artifact_id: 'wrong' does not match the published artifact 'opentelemetry-my-component'"
      )
    assertThat(validate(valid.replace(Regex("artifact:\n.*\n.*\n"), "")))
      .containsExactly(
        "my-component/metadata.yaml: artifact: required because this component publishes io.opentelemetry.contrib:opentelemetry-my-component"
      )

    val unpublished = valid.replace("source_path: my-component", "source_path: unpublished")
      .replace("stability: alpha", "stability: deprecated")
    assertThat(validate(unpublished, "unpublished/metadata.yaml"))
      .containsExactly("unpublished/metadata.yaml: artifact: this component's build does not publish a Maven artifact")
  }

  @Test
  fun minJavaVersionMustMatchBuild() {
    assertThat(validate(valid.replace("min_java_version: 8", "min_java_version: 11")))
      .containsExactly(
        "my-component/metadata.yaml: min_java_version: 11 does not match the build's otelJava.minJavaVersionSupported (8)"
      )
    assertThat(validate(valid.replace("min_java_version: 8", "min_java_version: \"8\"")))
      .containsExactly("my-component/metadata.yaml: min_java_version: must be an integer")
  }

  @Test
  fun distributions() {
    val content = valid.replace(
      "    repository_url: https://github.com/open-telemetry/opentelemetry-java-instrumentation",
      "    repository_url: https://example.com\n  - name: other\n    repository_url: https://example.com"
    )
    assertThat(validate(content)).containsExactlyInAnyOrder(
      "my-component/metadata.yaml: distributions[0].repository_url: must be https://github.com/open-telemetry/opentelemetry-java-instrumentation for distribution 'javaagent'",
      "my-component/metadata.yaml: distributions[1].name: unknown distribution 'other', expected one of [javaagent]",
    )
  }

  @Test
  fun duplicateConfigurationTypes() {
    val content = valid.replace("  - type: declarative", "  - type: sdk-autoconfiguration")
    assertThat(validate(content)).contains(
      "my-component/metadata.yaml: configurations[1].type: duplicate configuration method 'sdk-autoconfiguration'",
      "my-component/metadata.yaml: configurations[1]: component_key and location are only allowed on declarative methods",
    )
  }

  @Test
  fun placementFields() {
    assertThat(validate(valid.replace("    location: tracer_provider.processors[]\n", "")))
      .containsExactly("my-component/metadata.yaml: configurations[1]: component_key and location must be supplied together")
    assertThat(validate(valid.replace("location: tracer_provider.processors[]", "location: tracer_provider..processors")))
      .containsExactly(
        "my-component/metadata.yaml: configurations[1].location: 'tracer_provider..processors' is not a valid location, for example 'tracer_provider.processors[]'"
      )
  }

  @Test
  fun declarativeExampleMustUseYaml() {
    val content = valid.replace("      language: yaml", "      language: properties")
    assertThat(validate(content))
      .containsExactly("my-component/metadata.yaml: configurations[1].example.language: declarative examples must use 'yaml'")
  }

  @Test
  fun exampleMustContainPlacement() {
    assertThat(validate(valid.replace("location: tracer_provider.processors[]", "location: meter_provider.readers[]")))
      .containsExactly(
        "my-component/metadata.yaml: configurations[1].example.code: example does not contain 'my/development' at 'meter_provider.readers[]'"
      )
    // processors is a sequence, so the location must traverse it with []
    assertThat(validate(valid.replace("location: tracer_provider.processors[]", "location: tracer_provider.processors")))
      .containsExactly(
        "my-component/metadata.yaml: configurations[1].example.code: example does not contain 'my/development' at 'tracer_provider.processors'"
      )
  }

  @Test
  fun exampleKeysMustBeListedSettings() {
    val content = valid.replace("                timeout: 10", "                timeout: 10\n                other: 1")
    assertThat(validate(content)).containsExactly(
      "my-component/metadata.yaml: configurations[1].example.code: 'other' inside 'my/development' is not a listed setting"
    )
  }

  @Test
  fun settingTypesAndDefaults() {
    val content = valid.replace("    default: false", "    default: \"false\"")
      .replace("    default: fast", "    default: medium")
      .replace("    default: 5", "    default: 5.5")
    assertThat(validate(content)).containsExactlyInAnyOrder(
      "my-component/metadata.yaml: configurations[0].settings[0].default: must be null or a boolean for a 'boolean' setting",
      "my-component/metadata.yaml: configurations[0].settings[1].default: 'medium' is not one of allowed_values [fast, slow]",
      "my-component/metadata.yaml: configurations[1].settings[0].default: must be null or an integer for a 'int' setting",
    )
  }

  @Test
  fun nullDefaultIsAllowedButRequired() {
    assertThat(validate(valid.replace("    default: false", "    default: null"))).isEmpty()
    assertThat(validate(valid.replace("        default: false\n", "")))
      .containsExactly("my-component/metadata.yaml: configurations[0].settings[0]: missing required field 'default'")
  }

  @Test
  fun unitAndAllowedValuesRestrictions() {
    val content = valid.replace("    type: int", "    type: duration")
      .replace("    default: 5", "    default: \"5ms\"")
      .replace("    type: boolean", "    type: boolean\n        allowed_values: [a]")
    assertThat(validate(content)).containsExactlyInAnyOrder(
      "my-component/metadata.yaml: configurations[0].settings[0].allowed_values: only allowed for 'string' settings",
      "my-component/metadata.yaml: configurations[1].settings[0].unit: only allowed for 'int' and 'double' settings",
    )
  }

  @Test
  fun duplicateSettingNames() {
    val content = valid.replace("  - name: otel.my.mode", "  - name: otel.my.enabled")
    assertThat(validate(content))
      .containsExactly("my-component/metadata.yaml: configurations[0].settings[1].name: duplicate setting 'otel.my.enabled'")
  }

  @Test
  fun markdownMustBeInline() {
    assertThat(validate(valid.replace("description: Does `something` useful.", "description: \"Uses `Predicate<Span>`, see <https://example.com>.\"")))
      .isEmpty()
    assertThat(validate(valid.replace("description: Does `something` useful.", "description: Does <b>something</b>.")))
      .containsExactly("my-component/metadata.yaml: description: raw HTML is not supported")
    assertThat(validate(valid.replace("description: Does `something` useful.", "description: \"First.\\n\\nSecond.\"")))
      .containsExactly("my-component/metadata.yaml: description: block Markdown is not supported, only inline code, emphasis, and links")
    assertThat(validate(valid.replace("usage: Add the artifact to the classpath.", "usage: \"# Heading\"")))
      .containsExactly("my-component/metadata.yaml: usage: block Markdown is not supported, only inline code, emphasis, and links")
  }
}
