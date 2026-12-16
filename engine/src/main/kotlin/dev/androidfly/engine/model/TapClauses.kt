package dev.androidfly.engine.model

/**
 * Extract explicit positive control names as hints for the current screen. These names
 * do not authorize a tap, and the caller must still match and validate an actual control.
 */
internal fun namedTapClauses(goal: String): List<String> {
    val clauses = mutableListOf<String>()
    val current = StringBuilder()
    var closingQuote: Char? = null

    fun finishClause() {
        current.toString().trim().takeIf { it.isNotEmpty() }?.let(clauses::add)
        current.clear()
    }

    for (index in goal.indices) {
        val char = goal[index]
        if (closingQuote != null) {
            current.append(char)
            if (char == closingQuote) closingQuote = null
            continue
        }
        val quote = when (char) {
            '“' -> '”'
            '‘' -> '’'
            '"' -> '"'
            '\'' -> if (index == 0 || !goal[index - 1].isLetterOrDigit()) '\'' else null
            else -> null
        }
        if (quote != null) {
            closingQuote = quote
            current.append(char)
            continue
        }
        if (char in CLAUSE_PUNCTUATION) {
            finishClause()
            continue
        }
        // A new spoken step can have only whitespace between its words. Keep the
        // intervening words inside quotes and avoid splitting a negated prefix.
        val content = current.toString().trimEnd()
        val remaining = goal.substring(index).trimStart()
        val startsSequence = char in "先再然接" && SEQUENCE.find(goal, index)?.range?.first == index
        val startsAfterSpace = char.isWhitespace() && NEXT_STEP.containsMatchIn(remaining)
        // In a negated clause, the first verb belongs to the negation even if
        // other words intervene. An explicit later sequence may start a new step.
        val followsNegation = NEGATION.containsMatchIn(content)
        val startsAfterNegativeAction = !followsNegation ||
            (NEGATIVE_ACTION.containsMatchIn(content) && STRONG_SEQUENCE.containsMatchIn(remaining))
        if (content.isNotEmpty() && !NEGATED_END.containsMatchIn(content) &&
            !CONNECTOR_END.containsMatchIn(content) && startsAfterNegativeAction &&
            (startsSequence || startsAfterSpace)
        ) {
            finishClause()
        }
        current.append(char)
    }
    finishClause()

    return clauses.mapNotNull { clause ->
        val match = POSITIVE_COMMAND.matchEntire(clause) ?: return@mapNotNull null
        val target = match.groupValues[1].trim()
        if (target.length >= 2 && target.first() to target.last() in QUOTES) {
            target.substring(1, target.lastIndex).trim().takeIf { it.isNotEmpty() }
        } else target.takeIf { it.isNotEmpty() && it.first() !in "\"'“‘" && it.none { char -> char in "\"“”‘’" } }
    }
}

private const val CLAUSE_PUNCTUATION = "，,。.;；!?！？、\n"
private val QUOTES = setOf('“' to '”', '‘' to '’', '"' to '"', '\'' to '\'')
private const val CHINESE_ACTION = "(?:打开|点一下|点击|点|轻触|选择|选中|选|切换到|切到)"
private const val PREFIX = "(?:(?:请|先|再|然后|接着)|(?:please|first|then|next|and)\\s+)*"
private const val ENGLISH_ACTION = "(?:tap|click|press|select|open)\\s+(?:on\\s+)?"
private val POSITIVE_COMMAND = Regex("(?i)^$PREFIX(?:$CHINESE_ACTION|$ENGLISH_ACTION)\\s*(.+?)\\s*$")
private val SEQUENCE = Regex("(?:先|再|然后|接着)(?:请|先|再)?$CHINESE_ACTION")
private val NEXT_STEP = Regex(
    "(?i)^(?:(?:(?:请)?(?:先|再|然后|接着)|(?:(?:and\\s+)?then|and|next|first)\\s+)" +
        "$PREFIX(?:$CHINESE_ACTION|$ENGLISH_ACTION)|停在|保持|不要|不让|别)",
)
private val NEGATED_END = Regex("(?i)(?:不(?:要|再|能|可|许|用|让)?|别|勿|禁止|never|not|don't|do not)\\s*$")
private val CONNECTOR_END = Regex("(?i)(?:\\b(?:and|then|next|please|first)|先|再|然后|接着|请)\\s*$")
private val NEGATION = Regex("(?i)(?:不|没|别|勿|禁止|避免|\\b(?:never|not|don't|without)\\b)")
private val NEGATIVE_ACTION = Regex("(?i)(?:$CHINESE_ACTION\\s*\\S|$ENGLISH_ACTION\\S)")
private val STRONG_SEQUENCE = Regex("(?i)^(?:再|然后|接着|(?:(?:and\\s+)?then|next)\\s+)")
