/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.gradle.metadata

import java.io.Serializable
import java.math.BigInteger
import java.net.URI
import java.net.URISyntaxException
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException

/** Build facts for a Gradle project, used to cross-check its metadata. */
data class ComponentProject(
  val minJavaVersion: Int,
  // null when the project does not publish a Maven artifact
  val groupId: String?,
  val artifactId: String?,
) : Serializable

/** Validates `metadata.yaml` files against the rules in docs/component-metadata.md. */
class ComponentMetadataValidator(
  // component maturity listing from the root README, keyed by source path
  private val readmeStability: Map<String, String>,
  // keyed by project directory relative to the repository root
  private val projects: Map<String, ComponentProject>,
) {

  companion object {
    private val TOP_LEVEL_REQUIRED = setOf(
      "name", "display_name", "description", "source_path", "component_types", "docs_url",
      "usage", "status", "min_java_version", "distributions", "configurations",
    )
    private val TOP_LEVEL_OPTIONAL = setOf("artifact")
    private val COMPONENT_TYPES = setOf("library", "agent-extension", "standalone")
    private val STABILITIES = setOf("development", "alpha", "beta", "stable", "deprecated")
    private val DISTRIBUTIONS = mapOf(
      "javaagent" to "https://github.com/open-telemetry/opentelemetry-java-instrumentation",
    )
    private val CONFIGURATION_TYPES = setOf("sdk-autoconfiguration", "declarative")
    private val EXAMPLE_LANGUAGES = setOf("yaml", "shell", "properties", "java", "kotlin", "xml")
    private val SETTING_TYPES = setOf("string", "boolean", "int", "double", "duration", "list", "map")

    private val README_ROW = Regex("""^\|\s*(\w+)\s*\|\s*\[[^\]]*]\(\./(.+?)/README\.md\)\s*\|""")
    private val LOCATION = Regex("""^[^.\[\]]+(\[])?(\.[^.\[\]]+(\[])?)*$""")
    private val CODE_SPAN = Regex("(`+).*?\\1", RegexOption.DOT_MATCHES_ALL)
    private val AUTOLINK = Regex("""<[A-Za-z][A-Za-z0-9+.-]*:[^\s<>]*>|<[^\s<>@]+@[^\s<>]+>""")
    private val HTML_TAG = Regex("""<[A-Za-z/!?][^>]*>""")
    private val BLOCK_MARKER = Regex("""^\s*(#|>|[-*+]\s|\d+[.)]\s|```|~~~)""")

    /** Parses the component maturity table of the root README into source path to stability. */
    fun parseReadmeStability(readme: String): Map<String, String> =
      readme.lineSequence()
        .mapNotNull { README_ROW.find(it) }
        .associate { it.groupValues[2] to it.groupValues[1] }

    private fun newYaml(): Yaml {
      val options = LoaderOptions()
      options.setAllowDuplicateKeys(false)
      return Yaml(SafeConstructor(options))
    }
  }

  /**
   * Validates metadata files, keyed by path relative to the repository root, and returns the
   * errors found.
   */
  fun validate(files: Map<String, String>): List<String> {
    val errors = mutableListOf<String>()
    val components = mutableMapOf<String, Pair<String, String?>>() // name -> (file, replaced_by)
    for ((file, content) in files.toSortedMap()) {
      val checker = FileChecker(file, errors)
      val doc = try {
        newYaml().load<Any?>(content)
      } catch (e: YAMLException) {
        checker.error("", "invalid YAML: ${e.message}")
        continue
      }
      val result = checker.checkDocument(doc) ?: continue
      val existing = components[result.name]
      if (existing != null) {
        checker.error("name", "'${result.name}' is already used by ${existing.first}")
      } else {
        components[result.name] = file to result.replacedBy
      }
    }
    for ((name, entry) in components) {
      val replacedBy = entry.second ?: continue
      if (replacedBy == name) {
        errors.add("${entry.first}: status.replaced_by: must name another component")
      } else if (replacedBy !in components) {
        errors.add("${entry.first}: status.replaced_by: no component named '$replacedBy' has metadata in this repository")
      }
    }
    return errors
  }

  private class CheckResult(val name: String, val replacedBy: String?)

  private inner class FileChecker(private val file: String, private val errors: MutableList<String>) {

    fun error(path: String, message: String) {
      errors.add(if (path.isEmpty()) "$file: $message" else "$file: $path: $message")
    }

    fun checkDocument(doc: Any?): CheckResult? {
      val root = mapping(doc, "") ?: return null
      checkKeys(root, "", TOP_LEVEL_REQUIRED, TOP_LEVEL_OPTIONAL)

      val name = string(root, "name", "name")
      string(root, "display_name", "display_name")
      markdown(root, "description", "description")
      markdown(root, "usage", "usage")

      val expectedSourcePath = file.substringBeforeLast('/', "")
      string(root, "source_path", "source_path")?.let { sourcePath ->
        if (sourcePath.startsWith("/") || sourcePath.endsWith("/")) {
          error("source_path", "must not have a leading or trailing slash")
        } else if (sourcePath != expectedSourcePath) {
          error("source_path", "'$sourcePath' does not match the directory containing this file, '$expectedSourcePath'")
        }
      }

      stringList(root, "component_types", "component_types", requireNonEmpty = true)?.forEach {
        if (it !in COMPONENT_TYPES) {
          error("component_types", "unknown type '$it', expected one of ${COMPONENT_TYPES.sorted()}")
        }
      }

      string(root, "docs_url", "docs_url")?.let { httpsUrl(it, "docs_url") }

      val replacedBy = checkStatus(root, expectedSourcePath)

      val project = projects[expectedSourcePath]
      checkArtifact(root, project)

      if (root.containsKey("min_java_version")) {
        val minJava = root["min_java_version"]
        if (minJava !is Int) {
          error("min_java_version", "must be an integer")
        } else if (project != null && minJava != project.minJavaVersion) {
          error("min_java_version", "$minJava does not match the build's otelJava.minJavaVersionSupported (${project.minJavaVersion})")
        }
      }

      checkDistributions(root)
      checkConfigurations(root)

      return name?.let { CheckResult(it, replacedBy) }
    }

    private fun checkStatus(root: Map<String, Any?>, sourcePath: String): String? {
      if (!root.containsKey("status")) {
        return null
      }
      val status = mapping(root["status"], "status") ?: return null
      checkKeys(status, "status", setOf("stability"), setOf("replaced_by"))
      val stability = string(status, "stability", "status.stability")
      if (stability != null && stability !in STABILITIES) {
        error("status.stability", "unknown stability '$stability', expected one of ${STABILITIES.sorted()}")
      }
      // an explicit deprecation notice takes precedence over the README listing
      if (stability != null && stability != "deprecated") {
        val listed = readmeStability[sourcePath]
        if (listed == null) {
          error("status.stability", "component is not listed in the root README maturity table")
        } else if (listed != stability) {
          error("status.stability", "'$stability' does not match the root README maturity table ('$listed')")
        }
      }
      if (!status.containsKey("replaced_by")) {
        return null
      }
      val replacedBy = string(status, "replaced_by", "status.replaced_by") ?: return null
      if (stability != "deprecated") {
        error("status.replaced_by", "only allowed with 'deprecated' stability")
      }
      return replacedBy
    }

    private fun checkArtifact(root: Map<String, Any?>, project: ComponentProject?) {
      if (!root.containsKey("artifact")) {
        if (project?.artifactId != null) {
          error("artifact", "required because this component publishes ${project.groupId}:${project.artifactId}")
        }
        return
      }
      val artifact = mapping(root["artifact"], "artifact") ?: return
      checkKeys(artifact, "artifact", setOf("group_id", "artifact_id"), emptySet())
      val groupId = string(artifact, "group_id", "artifact.group_id")
      val artifactId = string(artifact, "artifact_id", "artifact.artifact_id")
      if (project == null) {
        return
      }
      if (project.artifactId == null) {
        error("artifact", "this component's build does not publish a Maven artifact")
        return
      }
      if (groupId != null && groupId != project.groupId) {
        error("artifact.group_id", "'$groupId' does not match the published group '${project.groupId}'")
      }
      if (artifactId != null && artifactId != project.artifactId) {
        error("artifact.artifact_id", "'$artifactId' does not match the published artifact '${project.artifactId}'")
      }
    }

    private fun checkDistributions(root: Map<String, Any?>) {
      if (!root.containsKey("distributions")) {
        return
      }
      val distributions = list(root["distributions"], "distributions") ?: return
      val seen = mutableSetOf<String>()
      distributions.forEachIndexed { i, element ->
        val path = "distributions[$i]"
        val distribution = mapping(element, path) ?: return@forEachIndexed
        checkKeys(distribution, path, setOf("name", "repository_url"), emptySet())
        val name = string(distribution, "name", "$path.name")
        val url = string(distribution, "repository_url", "$path.repository_url")
        if (name == null) {
          return@forEachIndexed
        }
        if (!seen.add(name)) {
          error("$path.name", "duplicate distribution '$name'")
        }
        val expectedUrl = DISTRIBUTIONS[name]
        if (expectedUrl == null) {
          error("$path.name", "unknown distribution '$name', expected one of ${DISTRIBUTIONS.keys.sorted()}")
        } else if (url != null && url != expectedUrl) {
          error("$path.repository_url", "must be $expectedUrl for distribution '$name'")
        }
      }
    }

    private fun checkConfigurations(root: Map<String, Any?>) {
      if (!root.containsKey("configurations")) {
        return
      }
      val configurations = list(root["configurations"], "configurations") ?: return
      val seen = mutableSetOf<String>()
      configurations.forEachIndexed { i, element ->
        val path = "configurations[$i]"
        val method = mapping(element, path) ?: return@forEachIndexed
        checkConfiguration(method, path, seen)
      }
    }

    private fun checkConfiguration(method: Map<String, Any?>, path: String, seen: MutableSet<String>) {
      checkKeys(
        method,
        path,
        setOf("type", "display_name", "description", "example", "settings"),
        setOf("component_key", "location"),
      )
      val type = string(method, "type", "$path.type")
      if (type != null) {
        if (type !in CONFIGURATION_TYPES) {
          error("$path.type", "unknown type '$type', expected one of ${CONFIGURATION_TYPES.sorted()}")
        } else if (!seen.add(type)) {
          error("$path.type", "duplicate configuration method '$type'")
        }
      }
      string(method, "display_name", "$path.display_name")
      markdown(method, "description", "$path.description")

      val declarative = type == "declarative"
      val hasKey = method.containsKey("component_key")
      val hasLocation = method.containsKey("location")
      if ((hasKey || hasLocation) && !declarative) {
        error(path, "component_key and location are only allowed on declarative methods")
      } else if (hasKey != hasLocation) {
        error(path, "component_key and location must be supplied together")
      }
      val componentKey = if (hasKey) string(method, "component_key", "$path.component_key") else null
      val location = if (hasLocation) string(method, "location", "$path.location") else null
      if (location != null && !LOCATION.matches(location)) {
        error("$path.location", "'$location' is not a valid location, for example 'tracer_provider.processors[]'")
      }

      val settingNames = if (method.containsKey("settings")) checkSettings(method["settings"], "$path.settings") else null

      if (!method.containsKey("example")) {
        return
      }
      val example = mapping(method["example"], "$path.example") ?: return
      checkKeys(example, "$path.example", setOf("language", "code"), emptySet())
      val language = string(example, "language", "$path.example.language")
      if (language != null && language !in EXAMPLE_LANGUAGES) {
        error("$path.example.language", "unknown language '$language', expected one of ${EXAMPLE_LANGUAGES.sorted()}")
      }
      if (declarative && language != null && language != "yaml") {
        error("$path.example.language", "declarative examples must use 'yaml'")
      }
      val code = string(example, "code", "$path.example.code")
      if (code == null || language != "yaml") {
        return
      }
      val parsed = try {
        newYaml().load<Any?>(code)
      } catch (e: YAMLException) {
        error("$path.example.code", "invalid YAML: ${e.message}")
        return
      }
      if (componentKey != null && location != null && LOCATION.matches(location)) {
        checkPlacement(parsed, componentKey, location, settingNames, "$path.example.code")
      }
    }

    private fun checkPlacement(
      example: Any?,
      componentKey: String,
      location: String,
      settingNames: Set<String>?,
      path: String,
    ) {
      var candidates = listOf(example)
      for (segment in location.split('.')) {
        val sequence = segment.endsWith("[]")
        val key = segment.removeSuffix("[]")
        candidates = candidates.flatMap { node ->
          val value = (node as? Map<*, *>)?.get(key)
          when {
            value == null -> emptyList()
            sequence -> value as? List<*> ?: emptyList()
            else -> listOf(value)
          }
        }
      }
      val components = candidates.filterIsInstance<Map<*, *>>().filter { it.containsKey(componentKey) }
      if (components.isEmpty()) {
        error(path, "example does not contain '$componentKey' at '$location'")
        return
      }
      for (component in components) {
        val settings = component[componentKey] ?: continue
        if (settings !is Map<*, *>) {
          error(path, "'$componentKey' must be a mapping")
          continue
        }
        if (settingNames == null) {
          continue
        }
        for (key in settings.keys) {
          if (key !in settingNames) {
            error(path, "'$key' inside '$componentKey' is not a listed setting")
          }
        }
      }
    }

    // returns the setting names, or null when settings could not be read
    private fun checkSettings(value: Any?, path: String): Set<String>? {
      val settings = list(value, path) ?: return null
      val names = mutableSetOf<String>()
      settings.forEachIndexed { i, element ->
        val settingPath = "$path[$i]"
        val setting = mapping(element, settingPath) ?: return@forEachIndexed
        checkKeys(setting, settingPath, setOf("name", "type", "default", "description"), setOf("allowed_values", "unit"))
        val name = string(setting, "name", "$settingPath.name")
        if (name != null && !names.add(name)) {
          error("$settingPath.name", "duplicate setting '$name'")
        }
        markdown(setting, "description", "$settingPath.description")
        val type = string(setting, "type", "$settingPath.type")
        if (type != null && type !in SETTING_TYPES) {
          error("$settingPath.type", "unknown type '$type', expected one of ${SETTING_TYPES.sorted()}")
          return@forEachIndexed
        }

        var allowedValues: List<String>? = null
        if (setting.containsKey("allowed_values")) {
          if (type != null && type != "string") {
            error("$settingPath.allowed_values", "only allowed for 'string' settings")
          }
          allowedValues = stringList(setting, "allowed_values", "$settingPath.allowed_values", requireNonEmpty = true)
        }
        if (setting.containsKey("unit")) {
          if (type != null && type != "int" && type != "double") {
            error("$settingPath.unit", "only allowed for 'int' and 'double' settings")
          }
          string(setting, "unit", "$settingPath.unit")
        }
        if (type != null && setting.containsKey("default")) {
          checkDefault(setting["default"], type, allowedValues, "$settingPath.default")
        }
      }
      return names
    }

    private fun checkDefault(value: Any?, type: String, allowedValues: List<String>?, path: String) {
      if (value == null) {
        return
      }
      val valid = when (type) {
        "string", "duration" -> value is String && value.isNotEmpty()
        "boolean" -> value is Boolean
        "int" -> value is Int || value is Long || value is BigInteger
        "double" -> value is Int || value is Long || value is BigInteger || (value is Double && value.isFinite())
        "list" -> value is List<*>
        "map" -> value is Map<*, *>
        else -> true
      }
      if (!valid) {
        val expected = when (type) {
          "string", "duration" -> "a nonempty string"
          "double" -> "a finite number"
          "int" -> "an integer"
          "boolean" -> "a boolean"
          "list" -> "a sequence"
          else -> "a mapping"
        }
        error(path, "must be null or $expected for a '$type' setting")
      } else if (type == "string" && allowedValues != null && value !in allowedValues) {
        error(path, "'$value' is not one of allowed_values $allowedValues")
      }
    }

    private fun checkKeys(map: Map<String, Any?>, path: String, required: Set<String>, optional: Set<String>) {
      val prefix = if (path.isEmpty()) "" else "$path."
      for (key in required) {
        if (!map.containsKey(key)) {
          error(path, "missing required field '$key'")
        }
      }
      for (key in map.keys) {
        if (key !in required && key !in optional) {
          error("$prefix$key", "unknown field")
        }
      }
    }

    @Suppress("UNCHECKED_CAST")
    private fun mapping(value: Any?, path: String): Map<String, Any?>? {
      if (value !is Map<*, *>) {
        error(path, "must be a mapping")
        return null
      }
      if (value.keys.any { it !is String }) {
        error(path, "mapping keys must be strings")
        return null
      }
      return value as Map<String, Any?>
    }

    private fun list(value: Any?, path: String): List<*>? {
      if (value !is List<*>) {
        error(path, "must be a list")
        return null
      }
      return value
    }

    // missing keys are reported by checkKeys
    private fun string(map: Map<String, Any?>, key: String, path: String): String? {
      if (!map.containsKey(key)) {
        return null
      }
      val value = map[key]
      if (value !is String) {
        error(path, "must be a string")
        return null
      }
      if (value.isBlank()) {
        error(path, "must not be empty")
        return null
      }
      return value
    }

    private fun stringList(map: Map<String, Any?>, key: String, path: String, requireNonEmpty: Boolean): List<String>? {
      if (!map.containsKey(key)) {
        return null
      }
      val values = list(map[key], path) ?: return null
      if (requireNonEmpty && values.isEmpty()) {
        error(path, "must not be empty")
        return null
      }
      val result = mutableListOf<String>()
      values.forEachIndexed { i, value ->
        if (value !is String || value.isBlank()) {
          error("$path[$i]", "must be a nonempty string")
        } else if (value in result) {
          error("$path[$i]", "duplicate value '$value'")
        } else {
          result.add(value)
        }
      }
      return result
    }

    private fun markdown(map: Map<String, Any?>, key: String, path: String) {
      val value = string(map, key, path) ?: return
      if (value.contains(Regex("\n\\s*\n")) || value.lines().any { BLOCK_MARKER.containsMatchIn(it) }) {
        error(path, "block Markdown is not supported, only inline code, emphasis, and links")
      }
      val outsideCode = CODE_SPAN.replace(value, "").let { AUTOLINK.replace(it, "") }
      if (HTML_TAG.containsMatchIn(outsideCode)) {
        error(path, "raw HTML is not supported")
      }
    }

    private fun httpsUrl(value: String, path: String) {
      val uri = try {
        URI(value)
      } catch (e: URISyntaxException) {
        null
      }
      if (uri == null || uri.scheme != "https" || uri.host.isNullOrEmpty()) {
        error(path, "must be an absolute HTTPS URL")
      }
    }
  }
}
