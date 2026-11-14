package com.neotys.k6.transform

import com.neotys.k6.model.*

/**
 * Resolves server name references in requests to full URLs.
 * Produces a map of server name → base URL for K6 constant declarations.
 */
class ServerResolver(private val servers: List<Server>) {

    private val serverMap: Map<String, Server> = servers.associateBy { it.name }

    /**
     * Resolves a request URL using its server reference.
     * If the request has a server reference, prepends the server's base URL.
     * If the URL is already absolute, returns it as-is.
     */
    fun resolveUrl(request: Request): String {
        val server = request.server?.let { serverMap[it] }
        return when {
            request.url.startsWith("http://") || request.url.startsWith("https://") -> request.url
            server != null -> "${server.toBaseUrl()}${ensureLeadingSlash(request.url)}"
            else -> request.url
        }
    }

    /**
     * Returns the server for a given request, if any.
     */
    fun getServer(request: Request): Server? = request.server?.let { serverMap[it] }

    /** Server declared under [name] (uid), if any. */
    fun serverNamed(name: String?): Server? = name?.let { serverMap[it] }

    /**
     * Returns all unique servers referenced by the requests.
     * Used to generate BASE_URL constants in K6.
     */
    fun getReferencedServers(userPath: UserPath): List<Server> {
        val referencedNames = mutableSetOf<String>()
        collectServerRefs(userPath.actions.steps, referencedNames)
        userPath.init?.let { collectServerRefs(it.steps, referencedNames) }
        userPath.end?.let { collectServerRefs(it.steps, referencedNames) }
        return referencedNames.mapNotNull { serverMap[it] }
    }

    private fun collectServerRefs(steps: List<Step>, refs: MutableSet<String>) {
        for (step in steps) {
            when (step) {
                is RequestStep -> step.request.server?.let { refs.add(it) }
                is TransactionStep -> collectServerRefs(step.transaction.steps, refs)
                is LoopStep -> collectServerRefs(step.loop.steps, refs)
                is WhileStep -> collectServerRefs(step.whileLoop.steps, refs)
                is IfStep -> {
                    collectServerRefs(step.ifThenElse.then.steps, refs)
                    step.ifThenElse.elseContainer?.let { collectServerRefs(it.steps, refs) }
                }
                is SwitchStep -> {
                    step.switch.cases.forEach { collectServerRefs(it.steps, refs) }
                    step.switch.defaultCase?.let { collectServerRefs(it.steps, refs) }
                }
                is TryStep -> { collectServerRefs(step.steps, refs); collectServerRefs(step.catchSteps, refs) }
                else -> {} // No server refs in other step types
            }
        }
    }

    /**
     * Returns auth info for a server, to be used in K6 headers.
     */
    fun getBasicAuthHeader(server: Server): String? {
        val auth = server.basicAuthentication ?: return null
        val encoded = java.util.Base64.getEncoder()
            .encodeToString("${auth.login}:${auth.password}".toByteArray())
        return "Basic $encoded"
    }

    private fun ensureLeadingSlash(path: String): String {
        return if (path.startsWith("/")) path else "/$path"
    }
}
