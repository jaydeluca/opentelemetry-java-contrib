/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.gradle

import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import java.io.Serializable

/** A Gradle project that a component's `source_path` may point at. */
data class ComponentProject(
  val dir: String,
  val group: String?,
  val artifactId: String?,
  val minJavaVersion: Int?,
) : Serializable

/**
 * Validates a component `metadata.yaml` against the format in docs/component-metadata.md, and
 * against the Gradle project at its `source_path`.
 */
class ComponentMetadataValidator(private val projectsByDir: Map<String, ComponentProject>) {

  companion object {
    private val mapper = YAMLMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()

    private val STABILITIES = setOf("development", "alpha", "beta", "stable", "deprecated")
    private val COMPONENT_TYPES = setOf("library", "agent-extension", "standalone")
    private val DISTRIBUTIONS = mapOf("javaagent" to "https://github.com/open-telemetry/opentelemetry-java-instrumentation")
    private val CONFIG_TYPES = setOf("sdk-autoconfiguration", "declarative")
    private val LANGUAGES = setOf("yaml", "shell", "properties", "java", "kotlin", "xml")
    private val SETTING_TYPES = setOf("string", "boolean", "int", "double", "duration", "list", "map")

    private val SOURCE_PATH = Regex("[^/]+(/[^/]+)*")
    private val DOCS_URL = Regex("https://[^/\\s]+\\S*")
    private val LOCATION = Regex("[^.\\[\\]]+(\\[\\])?(\\.[^.\\[\\]]+(\\[\\])?)*")
  }

  /** The parts of a valid file that other files are checked against. */
  data class Result(val errors: List<String>, val name: String?, val replacedBy: String?)

  /**
   * @param actualDir the directory containing the file, relative to the repository root
   */
  fun validate(yaml: String, actualDir: String): Result {
    val errors = mutableListOf<String>()
    val root = try {
      mapper.readTree(yaml)
    } catch (e: Exception) {
      return Result(listOf("invalid YAML: ${e.message?.lineSequence()?.first()}"), null, null)
    }
    Checker(errors, actualDir).root(root)
    return Result(errors, root.path("name").textValue(), root.path("status").path("replaced_by").textValue())
  }

  private inner class Checker(val errors: MutableList<String>, val actualDir: String) {

    fun root(node: JsonNode) {
      val o = obj(
        node,
        "",
        required = setOf(
          "name", "display_name", "description", "source_path", "component_types", "docs_url",
          "usage", "status", "min_java_version", "distributions", "configurations",
        ),
        optional = setOf("artifact"),
      ) ?: return

      text(o, "name")
      text(o, "display_name")
      text(o, "description")
      text(o, "usage")
      sourcePath(o)
      componentTypes(o)
      docsUrl(o)
      status(o)
      artifact(o)
      minJavaVersion(o)
      distributions(o)
      configurations(o)
      crossCheck(o)
    }

    fun sourcePath(o: JsonNode) {
      val sp = text(o, "source_path") ?: return
      if (!SOURCE_PATH.matches(sp)) {
        err("source_path", "must be a relative path without leading or trailing slash")
      } else if (sp != actualDir) {
        err("source_path", "is '$sp' but the file is in '$actualDir'")
      }
    }

    fun componentTypes(o: JsonNode) {
      val types = list(o, "component_types") ?: return
      if (types.isEmpty) err("component_types", "must not be empty")
      unique("component_types", types.mapIndexedNotNull { i, n -> enum(n, "component_types[$i]", COMPONENT_TYPES) })
    }

    fun docsUrl(o: JsonNode) {
      val url = text(o, "docs_url") ?: return
      if (!DOCS_URL.matches(url)) err("docs_url", "must be an absolute https URL")
    }

    fun status(o: JsonNode) {
      val s = obj(o["status"], "status", required = setOf("stability"), optional = setOf("replaced_by")) ?: return
      val stability = enum(s["stability"], "status.stability", STABILITIES)
      text(s, "replaced_by", "status.replaced_by")
      if (s.has("replaced_by") && stability != "deprecated") {
        err("status.replaced_by", "is only allowed with stability 'deprecated'")
      }
    }

    fun artifact(o: JsonNode) {
      if (!o.has("artifact")) return
      val a = obj(o["artifact"], "artifact", required = setOf("group_id", "artifact_id")) ?: return
      text(a, "group_id", "artifact.group_id")
      text(a, "artifact_id", "artifact.artifact_id")
    }

    fun minJavaVersion(o: JsonNode) {
      val v = o["min_java_version"] ?: return
      if (!v.isIntegralNumber || v.asInt() < 8) err("min_java_version", "must be an integer >= 8")
    }

    fun distributions(o: JsonNode) {
      val dists = list(o, "distributions") ?: return
      val names = mutableListOf<String>()
      dists.forEachIndexed { i, d ->
        val p = "distributions[$i]"
        val dist = obj(d, p, required = setOf("name", "repository_url")) ?: return@forEachIndexed
        val name = enum(dist["name"], "$p.name", DISTRIBUTIONS.keys)
        val url = text(dist, "repository_url", "$p.repository_url")
        if (name != null) names.add(name)
        if (name != null && url != null && url != DISTRIBUTIONS[name]) {
          err("$p.repository_url", "must be ${DISTRIBUTIONS[name]} for '$name'")
        }
      }
      unique("distributions[].name", names)
    }

    fun configurations(o: JsonNode) {
      val configs = list(o, "configurations") ?: return
      val types = mutableListOf<String>()
      configs.forEachIndexed { i, c ->
        configuration(c, "configurations[$i]")?.let { types.add(it) }
      }
      unique("configurations[].type", types)
    }

    fun configuration(node: JsonNode, p: String): String? {
      val c = obj(
        node,
        p,
        required = setOf("type", "display_name", "description", "example", "settings"),
        optional = setOf("component_key", "location"),
      ) ?: return null
      val type = enum(c["type"], "$p.type", CONFIG_TYPES)
      text(c, "display_name", "$p.display_name")
      text(c, "description", "$p.description")

      val key = text(c, "component_key", "$p.component_key")
      val location = text(c, "location", "$p.location")
      if (c.has("component_key") != c.has("location")) {
        err(p, "component_key and location must be supplied together")
      }
      if (type != "declarative" && (c.has("component_key") || c.has("location"))) {
        err(p, "component_key and location are only allowed on declarative methods")
      }
      if (location != null && !LOCATION.matches(location)) err("$p.location", "is not a valid location")

      val example = obj(c["example"], "$p.example", required = setOf("language", "code"))
      val language = example?.let { enum(it["language"], "$p.example.language", LANGUAGES) }
      val code = example?.let { text(it, "code", "$p.example.code") }
      if (type == "declarative" && language != null && language != "yaml") {
        err("$p.example.language", "must be 'yaml' for declarative methods")
      }

      val names = mutableListOf<String>()
      list(c, "settings", "$p.settings")?.forEachIndexed { i, s ->
        setting(s, "$p.settings[$i]")?.let { names.add(it) }
      }
      unique("$p.settings[].name", names)

      if (type == "declarative" && language == "yaml" && code != null && key != null && location != null &&
        LOCATION.matches(location)
      ) {
        declarativePlacement(code, key, location, names, p)
      }
      return type
    }

    /** The example must contain the declared placement, and the keys under it must be settings. */
    fun declarativePlacement(code: String, key: String, location: String, settings: List<String>, p: String) {
      val example = try {
        mapper.readTree(code)
      } catch (e: Exception) {
        err("$p.example.code", "is not valid YAML")
        return
      }
      var nodes = listOf(example)
      for (segment in location.split('.')) {
        val name = segment.removeSuffix("[]")
        nodes = nodes.mapNotNull { it.get(name) }.flatMap { if (segment.endsWith("[]")) it.toList() else listOf(it) }
      }
      val component = nodes.mapNotNull { it.get(key) }.firstOrNull()
      if (component == null) {
        err("$p.example.code", "does not contain '$key' at '$location'")
        return
      }
      component.fieldNames().forEach { shown ->
        if (settings.none { it == shown || it.startsWith("$shown.") }) {
          err("$p.example.code", "shows '$shown', which is not a listed setting")
        }
      }
    }

    fun setting(node: JsonNode, p: String): String? {
      val s = obj(
        node,
        p,
        required = setOf("name", "type", "default", "description"),
        optional = setOf("allowed_values", "unit"),
      ) ?: return null
      val name = text(s, "name", "$p.name")
      val type = enum(s["type"], "$p.type", SETTING_TYPES)
      text(s, "description", "$p.description")

      if (s.has("unit")) {
        text(s, "unit", "$p.unit")
        if (type != "int" && type != "double") err("$p.unit", "is only allowed for int and double settings")
      }
      val allowed = if (s.has("allowed_values")) allowedValues(s, p, type) else null

      val default = s["default"]
      if (default != null && !default.isNull && type != null) {
        val ok = when (type) {
          "string", "duration" -> default.isTextual
          "boolean" -> default.isBoolean
          "int" -> default.isIntegralNumber
          "double" -> default.isNumber && default.asDouble().isFinite()
          "list" -> default.isArray
          else -> default.isObject
        }
        if (!ok) {
          err("$p.default", "must be a $type or null")
        } else if (allowed != null && !allowed.contains(default.textValue())) {
          err("$p.default", "must be one of allowed_values")
        }
      }
      return name
    }

    fun allowedValues(s: JsonNode, p: String, type: String?): List<String>? {
      if (type != "string") err("$p.allowed_values", "is only allowed for string settings")
      val values = list(s, "allowed_values", "$p.allowed_values") ?: return null
      if (values.isEmpty) err("$p.allowed_values", "must not be empty")
      val texts = values.mapIndexedNotNull { i, v -> textValue(v, "$p.allowed_values[$i]") }
      unique("$p.allowed_values", texts)
      return texts
    }

    /** Checks against the Gradle project at source_path. */
    fun crossCheck(o: JsonNode) {
      val sourcePath = o["source_path"]?.textValue() ?: return
      if (sourcePath != actualDir) return
      val project = projectsByDir[sourcePath]
      if (project == null) {
        err("source_path", "'$sourcePath' is not a Gradle project directory")
        return
      }

      val artifact = o["artifact"]
      if (project.artifactId == null && artifact != null) {
        err("artifact", "is set but the project does not publish a Maven artifact")
      } else if (project.artifactId != null) {
        if (artifact == null) {
          err("artifact", "is required: the project publishes ${project.group}:${project.artifactId}")
        } else {
          expect("artifact.group_id", artifact["group_id"]?.textValue(), project.group)
          expect("artifact.artifact_id", artifact["artifact_id"]?.textValue(), project.artifactId)
        }
      }

      val min = o["min_java_version"]
      if (min != null && min.isIntegralNumber && project.minJavaVersion != null) {
        expect("min_java_version", min.asText(), project.minJavaVersion.toString(), "otelJava.minJavaVersionSupported")
      }
    }

    fun expect(path: String, actual: String?, expected: String?, source: String = "the build") {
      if (actual != null && actual != expected) err(path, "is '$actual' but $source says '$expected'")
    }

    // --- primitives ---

    fun err(path: String, message: String) {
      errors.add(if (path.isEmpty()) message else "$path: $message")
    }

    fun obj(node: JsonNode?, path: String, required: Set<String>, optional: Set<String> = emptySet()): JsonNode? {
      // a missing node was already reported as a missing required field by the parent
      if (node == null) return null
      if (!node.isObject) {
        err(path, "must be a mapping")
        return null
      }
      val prefix = if (path.isEmpty()) "" else "$path."
      required.filter { !node.has(it) }.forEach { err("$prefix$it", "is required") }
      node.fieldNames().asSequence().filter { it !in required && it !in optional }
        .forEach { err("$prefix$it", "is not a known field") }
      return node
    }

    fun text(parent: JsonNode, field: String, path: String = field): String? {
      val n = parent[field] ?: return null
      return textValue(n, path)
    }

    fun textValue(n: JsonNode, path: String): String? {
      if (!n.isTextual || n.textValue().isBlank()) {
        err(path, "must be a nonempty string")
        return null
      }
      return n.textValue()
    }

    fun list(parent: JsonNode, field: String, path: String = field): JsonNode? {
      val n = parent[field] ?: return null
      if (!n.isArray) {
        err(path, "must be a list")
        return null
      }
      return n
    }

    fun enum(n: JsonNode?, path: String, values: Set<String>): String? {
      if (n == null) return null
      if (!n.isTextual || n.textValue() !in values) {
        err(path, "must be one of ${values.joinToString(", ")}")
        return null
      }
      return n.textValue()
    }

    fun unique(path: String, values: List<String>) {
      values.groupingBy { it }.eachCount().filter { it.value > 1 }.keys.forEach {
        err(path, "'$it' is duplicated")
      }
    }
  }
}
