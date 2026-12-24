package dev.pinch.app.data

import org.json.JSONObject

/** The name of the plan an account is on, from Anthropic's profile answer. */
object Plan {

    /**
     * "Pro", "Max 5x", "Max 20x", "Team"..., or "" when the answer does not say: no name is
     * better than a wrong one. `plan_display_name` comes first, as newer plans keep the type and
     * tier of the plan they are built on.
     */
    fun nameFrom(profile: JSONObject): String {
        val org = profile.optJSONObject("organization")
        val account = profile.optJSONObject("account")
        val type = org?.optStr("organization_type")
        val byType = when {
            type == "claude_max" || (type == null && account?.optBoolean("has_claude_max") == true) ->
                when (org?.optStr("rate_limit_tier")) {
                    "default_claude_max_5x" -> "Max 5x"
                    "default_claude_max_20x" -> "Max 20x"
                    else -> "Max"
                }
            type == "claude_pro" || (type == null && account?.optBoolean("has_claude_pro") == true) -> "Pro"
            type == "claude_team" -> "Team"
            type == "claude_enterprise" -> "Enterprise"
            type == "claude_free" -> "Free"
            else -> ""
        }
        val shown = org?.optStr("plan_display_name")?.trim()?.removePrefix("Claude ")?.take(MAX_LENGTH).orEmpty()
        // "Max" from the one and "Max 20x" from the other: the longer says more.
        return if (shown.isEmpty() || byType.startsWith(shown)) byType else shown
    }

    /** The header has room for a short name only. */
    private const val MAX_LENGTH = 16
}
