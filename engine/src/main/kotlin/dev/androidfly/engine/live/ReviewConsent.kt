package dev.androidfly.engine.live

// The provider evaluates the meaning of a reply independently. For the final
// irreversible step also require explicit, unqualified consent in the transcript.
// A destination, edit, question, "yes" alone or extra instructions are not a send.
private val sendConsent = Regex(
    """(?ix)
    (?:(?:yes|yeah|ok(?:ay)?|sure|confirmed|i\s+confirm)\s+)?
    (?:(?:please|now)\s+)?(?:(?:go\s+ahead\s+and|confirm)\s+)?
    send(?:\s+(?:it|that|this|(?:the|this|that)\s+(?:message|greeting|draft)))?
    (?:\s+(?:now|please))?
    |
    (?:好的?|可以|是的?|对的?|没问题|嗯|行|同意|确认)?(?:请|帮我|现在|直接|马上|可以|就这样|就)?
    (?:确认)?(?:发送|发出去|发出|发吧|发给我)(?:吧|了|出去|一下|就行)?
    """.trimIndent(),
)
private val navigationConsent = Regex(
    """(?ix)
    (?:(?:yes|yeah|okay|ok|sure|confirmed|absolutely)\s*){1,3}
    (?:(?:please\s+)?(?:go\s+ahead|continue|proceed|do\s+it|allow(?:\s+it)?|tap(?:\s+it)?))?
    |(?:go\s+ahead|allow(?:\s+it)?|tap(?:\s+it)?|continue|proceed|confirm|do\s+it)(?:\s+please)?
    |(?:好的?|是的?|可以|对的?|行|同意|允许|确认|没问题|继续|点吧|点击|点一下|操作|执行){1,4}吧?
    |请(?:继续|点击|点一下|操作|执行)
    """.trimIndent(),
)
private val pauses = Regex("""[\s,，、]+""")

internal fun affirmativeReview(transcript: String, sending: Boolean): Boolean {
    if (transcript.length > 100) return false
    val words = transcript.trim().trimEnd('.', '。', '!', '！').replace(pauses, " ").trim()
    val reply = if (words.any { it in '\u4e00'..'\u9fff' }) words.replace(" ", "") else words
    return (if (sending) sendConsent else navigationConsent).matches(reply)
}
