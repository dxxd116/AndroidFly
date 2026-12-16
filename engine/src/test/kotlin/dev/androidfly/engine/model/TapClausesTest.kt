package dev.androidfly.engine.model

import org.junit.Assert.assertEquals
import org.junit.Test

class TapClausesTest {
    @Test fun parsesTheLiveMandarinClockCommands() {
        assertEquals(listOf("世界时钟", "秒表"), namedTapClauses("打开世界时钟 先点秒表 停在秒表页面"))
        assertEquals(listOf("世界时钟", "秒表"), namedTapClauses("在时钟里，先点世界时钟，再点秒表，不让它开始计时。"))
        assertEquals(listOf("世界时钟", "秒表"), namedTapClauses("在时钟里先点世界时钟再点秒表"))
    }

    @Test fun supportsPositiveEnglishAndQuotedControlNames() {
        assertEquals(listOf("Start"), namedTapClauses("Tap Start"))
        assertEquals(listOf("Start"), namedTapClauses("Go back, then select Start."))
        assertEquals(listOf("Clock", "World Clock", "Stopwatch"),
            namedTapClauses("Open Clock and tap World Clock, then tap Stopwatch"))
        assertEquals(listOf("Tea and coffee", "Hello, world", "开始"),
            namedTapClauses("Tap 'Tea and coffee', click \"Hello, world\", 然后点击“开始”"))
        assertEquals(listOf("开始"), namedTapClauses("先点一下开始。"))
    }

    @Test fun ignoresNegatedOrDescriptivePhrases() {
        for (goal in listOf("Don't tap Start", "Do not tap Start", "不要点击开始", "先不要点击开始",
            "不要 先点击开始", "别点开始", "不再点开始", "不想先点开始", "不许在这个时候再点开始",
            "Do not ever tap Start", "Never accidentally tap Start", "不要点开始 and click Start",
            "提到开始这个词", "不让它开始计时。")) {
            assertEquals(goal, emptyList<String>(), namedTapClauses(goal))
        }
        assertEquals(listOf("秒表"), namedTapClauses("不要点开始，再点秒表"))
        assertEquals(listOf("秒表"), namedTapClauses("不要 先点击开始 再点击秒表"))
        assertEquals(listOf("Stopwatch"), namedTapClauses("Don't tap Start, then tap Stopwatch"))
    }

    @Test fun retainsTheWholeTargetAndDoesNotParseWordsInsideQuotes() {
        assertEquals(listOf("Start later"), namedTapClauses("Tap Start later"))
        assertEquals(listOf("Starter"), namedTapClauses("Click Starter"))
        assertEquals(listOf("Apple and Pear"), namedTapClauses("Tap Apple and Pear"))
        assertEquals(emptyList<String>(), namedTapClauses("Read “then tap Start, then tap Stop”"))
        assertEquals(emptyList<String>(), namedTapClauses("Tap “unclosed"))
        assertEquals(emptyList<String>(), namedTapClauses("Tap 'unclosed"))
    }
}
