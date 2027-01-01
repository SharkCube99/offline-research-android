package app.offlineresearch.profiles

/** How a question is answered; picked beside the question box, per question. */
enum class AnswerMode {
    /** The profile's answerer, with searches written by the planner. */
    CAREFUL,

    /** The planner's small model answers from fewer passages, and only from them. */
    QUICK;

    companion object {
        /** Lenient parse for values coming from settings or an adb intent; null for unknown text. */
        fun parse(text: String?): AnswerMode? = entries.firstOrNull { it.name.equals(text?.trim(), ignoreCase = true) }
    }
}
