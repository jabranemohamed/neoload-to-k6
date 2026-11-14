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
