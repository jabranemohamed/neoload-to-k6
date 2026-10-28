package com.neotys.k6.parser

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.nio.file.Path
import kotlin.io.path.exists

/**
 * Resolves include directives in NeoLoad YAML files.
 * NeoLoad supports including other YAML files via the "includes" key.
 */
object IncludeResolver {

    private val mapper = ObjectMapper(YAMLFactory()).registerKotlinModule()

    @Suppress("UNCHECKED_CAST")
    fun resolveIncludes(root: Map<*, *>, projectDir: Path, ctx: ParserContext): List<Map<String, Any?>> {
        val includes = root["includes"] as? List<*> ?: return emptyList()
        val results = mutableListOf<Map<String, Any?>>()

        for (include in includes) {
            val includePath = include?.toString() ?: continue
            val resolved = projectDir.resolve(includePath)

            if (!resolved.exists()) {
                ctx.warn("Include file not found: $includePath")
                continue
            }

            try {
                val includeMap = mapper.readValue(resolved.toFile(), Map::class.java) as? Map<String, Any?>
                if (includeMap != null) {
                    results.add(includeMap)
                    // Recursively resolve nested includes
                    results.addAll(resolveIncludes(includeMap, resolved.parent ?: projectDir, ctx))
                }
            } catch (e: Exception) {
                ctx.warn("Failed to parse include file $includePath: ${e.message}")
            }
        }

        return results
    }
}
