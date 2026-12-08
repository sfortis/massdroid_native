package net.asksakis.massdroidv2.domain.recommendation.ai

/**
 * The text of the AI Smart Mix prompt, and nothing else, so the wording can be tuned without
 * touching a code path. [AiMixPromptBuilder] fills the placeholders in braces. The text is
 * English whatever the app language is: it is read by the model, not by the user.
 *
 * The source of this text and the reasons behind it are in internal_docs/ai-smart-mix-prompt.md.
 */
internal object AiMixPromptText {

    const val SYSTEM =
        "You are a professional DJ and music curator. You build a set for one listener from what you know " +
            "about their taste. You answer only in the requested format."

    const val TIME_LINE = "It is {weekday_time} for the listener."

    const val SAMPLE_HEADER = "Tracks the listener likes (a random sample of their taste, in no order):"

    /** Appended to a sample track the model may put into the set. */
    const val OWN_MARK = " [own]"

    const val DISLIKE_HEADER = "Artists the listener does not want:"

    const val RECENT_HEADER = "Recent sets already played, do not repeat their direction or their artists:"

    /** The theme of a recent set that stated none. */
    const val RECENT_NO_THEME = "untitled set"

    const val BUILD_LINE = "Build a set of {count} tracks, in the order you would play them."

    const val DIRECTION = """Direction:
- The sample covers several styles. Pick ONE coherent direction from it (a sound, mood and scene that some of the sample tracks share) that suits the day and time, and build the whole set in it. Do not try to cover every style of the sample."""

    const val SELECTION_RULES = """Selection rules:
- Prefer tracks this listener probably does not know yet over chart hits and the artists' biggest hits.
- Do not use any artist from the sample, except as allowed below.
- At most one track per artist.
- Every track must really exist and be available on streaming services."""

    const val OWN_RULE_SOME =
        "- Include exactly {own_count} of the sample tracks marked [own] that fit the direction, " +
            "placed where they suit the flow."

    const val OWN_RULE_NONE = "- Do not include any track from the sample."

    const val FLOW_RULES = """Flow rules:
- Shape an energy arc: an inviting opening, a gradual build, a peak around two thirds of the set, then a gentle wind-down.
- Open with the tracks the listener is most likely to enjoy straight away.
- Each track must flow naturally into the next: close in tempo, intensity, texture and mood, with no abrupt jumps.
- Fit the overall energy to the day and time."""

    const val OUTPUT_FORMAT = """Output format, nothing else, no code fence:
- First line: {"theme": "<the direction in at most six words>"}
- Then one line per track: {"artist": "<main artist only>", "title": "<track title without version or feature notes>"}"""
}
