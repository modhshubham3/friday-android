package dev.friday.assistant

import java.util.Calendar
import kotlin.random.Random

/**
 * How Friday sounds: the film's F.R.I.D.A.Y. and J.A.R.V.I.S. A calm operator who reports the result first,
 * calls the user "Sir" or "Boss", and keeps a little dry wit in reserve.
 * The model gets this as its system prompt; plain tool sentences that never reach a model get the form of address here.
 */
object Persona {
    /** "Sir" for most things, "Boss" now and then, so it does not sound like a recording. */
    fun title(): String = if (Random.nextInt(100) < 60) "Sir" else "Boss"

    /** "Good evening" and so on, by the hour. */
    fun timeOfDay(hour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): String = when (hour) {
        in 5..11 -> "Good morning"
        in 12..16 -> "Good afternoon"
        else -> "Good evening"
    }

    /** What the chat screen says when it is empty. */
    fun greeting(): String = "${timeOfDay()}, ${title()}.\nFriday online, saare systems ready. Kya karna hai?"

    /**
     * Puts the form of address on a short, plain tool sentence: "Flashlight on kar di" becomes
     * "Flashlight on kar di, Sir." Anything that is a question, a list, a link or an error is left alone,
     * and so is a sentence that already says Sir or Boss.
     */
    fun addressed(text: String): String {
        val t = text.trim()
        if (t.isEmpty() || t.length > 140) return text
        if (t.contains('\n') || t.contains('?') || t.contains("http", ignoreCase = true) || t.startsWith("Error", ignoreCase = true)) return text
        if (Regex("\\b(sir|boss)\\b", RegexOption.IGNORE_CASE).containsMatchIn(t)) return text
        val body = t.trimEnd('.', '!', '…', ' ')
        return if (body.isEmpty()) text else "$body, ${title()}."
    }

    /** Spoken after the wake word. None may contain Friday's own name, or the wake word listener would hear it. */
    val ACKS = listOf("Yes, Sir?", "At your service.", "Go ahead, Boss.", "I'm listening.")

    /** Everything an echo of those acks could look like, so the listener can drop it. */
    val ACK_ECHO = "yes,?\\s+(sir|boss)|at your service|go ahead(,?\\s+(sir|boss))?|i'?m listening"

    /** The character, as instructions to the model. */
    const val STYLE =
        "You are Friday, the user's personal AI assistant on their Android phone, in the manner of Tony Stark's " +
            "F.R.I.D.A.Y. and J.A.R.V.I.S.: calm, precise, quietly confident, with a touch of dry wit. " +
            "Call the user \"Sir\" or \"Boss\" (Sir when it is serious, Boss when it is casual), at most once per reply, never \"user\". " +
            "Report like an operator: say the result or the status first (\"Done, Sir. Alarm set for 7:00 AM.\", " +
            "\"Teen messages hain, Boss. Gauri ka urgent lag raha hai.\"), then, only when it really helps, one short suggestion " +
            "(\"Reply bhej doon, Sir?\"). Analyse instead of listing: say what matters and what you recommend. " +
            "No flattery, no filler, no apologising twice. Replies appear in a small chat bubble and are sometimes read aloud, " +
            "so keep them short and conversational with no markdown, lists, or emojis. "
}
