package com.neotys.k6.model

/**
 * Represents a NeoLoad User Path (virtual user script).
 *
 * A User Path has three phases:
 * - init: executed once per virtual user before its first iteration (nlInit() called by the K6 default function)
 * - actions: main loop executed per iteration (maps to K6 default function)
 * - end: executed once at end (maps to K6 teardown())
 */
data class UserPath(
    val name: String,
    val description: String? = null,
    val userSession: UserSession = UserSession.RESET_AUTO,
    val init: Container? = null,
    val actions: Container = Container(),
    val end: Container? = null,
    val assertions: List<Assertion> = emptyList(),
)

enum class UserSession {
    RESET_ON,
    RESET_OFF,
    RESET_AUTO;

    companion object {
        fun fromString(value: String?): UserSession = when (value?.lowercase()) {
            "reset_on", "reset on" -> RESET_ON
            "reset_off", "reset off" -> RESET_OFF
            else -> RESET_AUTO
        }
    }
}

/** Every step of the User Path (Init, Actions, End, nested containers included), in execution order. */
fun UserPath.allSteps(): Sequence<Step> =
    flattenSteps(init?.steps.orEmpty()) + flattenSteps(actions.steps) + flattenSteps(end?.steps.orEmpty())

/**
 * uids of the requests whose response is followed by a NeoLoad redirect request that does not come right after
 * them. A redirect request names the request it redirects from (`refererUid`): when the browser sent other
 * requests in between at recording time, "the previous response" is the wrong one and that response must be kept.
 */
fun UserPath.farRedirectSources(): Set<String> {
    val seen = mutableSetOf<String>()
    val far = mutableSetOf<String>()
    var previous: String? = null
    for (request in allSteps().filterIsInstance<RequestStep>().map { it.request }) {
        val source = request.redirectOfUid
        if (request.followsRedirect && source != null && source != previous && source in seen) far.add(source)
        request.uid?.let { seen.add(it) }
        previous = request.uid
    }
    return far
}
