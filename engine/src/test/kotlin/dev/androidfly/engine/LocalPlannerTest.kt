package dev.androidfly.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPlannerTest {
    @Test
    fun `parses natural English and Chinese action chains`() {
        assertEquals(
            Plan.Commands(listOf(Step.Open("Settings"), Step.Tap("Display"))),
            LocalPlanner.parse("Open Settings and tap Display"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("Clock"), Step.Tap("Stopwatch"), Step.Tap("Start"))),
            LocalPlanner.parse("Open Clock, tap Stopwatch, then tap Start."),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("设置"), Step.Tap("显示"))),
            LocalPlanner.parse("打开设置，然后点击显示。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("设置"), Step.Tap("显示"))),
            LocalPlanner.parse("打开设置并点击显示"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("设置"), Step.Tap("显示"), Step.Back)),
            LocalPlanner.parse("请打开设置再点击显示，接着返回！"),
        )
    }

    @Test
    fun `parses spoken action chains with pauses and natural spacing`() {
        val clock = Plan.Commands(listOf(Step.Open("时钟"), Step.Tap("秒表")))
        listOf(
            "打开时钟，然后点击秒表。",
            "打开时钟点击秒表",
            "打开时钟，点击秒表。",
            "打开时钟然后点一下秒表",
            "打开 时钟 然后 点 一下 秒表",
            "打开 时钟 点击 秒表",
            "打开时钟再点一下秒表",
            "请 打开 时钟 再 请 点 一下 秒表",
            "打开时钟，再点一下秒表",
        ).forEach { assertEquals(it, clock, LocalPlanner.parse(it)) }

        assertEquals(
            Plan.Commands(listOf(Step.Open("设置"), Step.Search("电池"))),
            LocalPlanner.parse("打开设置，搜索电池。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("Clock"), Step.Tap("Stopwatch"))),
            LocalPlanner.parse("Open Clock, and tap Stopwatch."),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("clock"), Step.Tap("stop watch"))),
            LocalPlanner.parse("Open clock and tap stop watch."),
        )
    }

    @Test
    fun `keeps quoted labels and typed text literal while splitting commands`() {
        assertEquals(
            Plan.Commands(listOf(Step.Open("时钟点击秒表"))),
            LocalPlanner.parse("打开“时钟点击秒表”"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("时 钟"), Step.Tap("秒 表"))),
            LocalPlanner.parse("打开“时 钟”然后点一下“秒 表”"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("点击科技"), Step.Tap("点击"))),
            LocalPlanner.parse("打开“点击科技”点击“点击”"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Type("打开时钟点击秒表。"))),
            LocalPlanner.parse("输入打开时钟点击秒表。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Type("我再点一下就离开。"))),
            LocalPlanner.parse("输入我再点一下就离开。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Type("我再 点击确认。"))),
            LocalPlanner.parse("输入我再 点击确认。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Search("如何点击秒表"))),
            LocalPlanner.parse("搜索如何点击秒表。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Search("我再点一下就离开"))),
            LocalPlanner.parse("搜索我再点一下就离开。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Search("电池。"))),
            LocalPlanner.parse("搜索“电池。”。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("设置"), Step.Search("电池"))),
            LocalPlanner.parse("在设置中搜索电池。"),
        )
    }

    @Test
    fun `rejects incomplete or ambiguous implicit action chains as a whole`() {
        listOf(
            "打开时钟点击",
            "打开时钟点一下",
            "打开时钟然后点一下",
            "打开时钟点击秒表点击开始",
            "打开时钟点击秒表，然后删除数据",
            "打开时钟然后点一下秒表并删除数据",
            "再点一下秒表",
            "请再点一下秒表",
        ).forEach { instruction ->
            val result = LocalPlanner.parse(instruction)
            assertTrue("Expected Unsupported for: $instruction, got $result", result is Plan.Unsupported)
        }
    }

    @Test
    fun `preserves text and case including quoted separators and punctuation`() {
        assertEquals(
            Plan.Commands(listOf(Step.Type("Hello, World! and goodbye"), Step.Tap("Send"))),
            LocalPlanner.parse("type \"Hello, World! and goodbye\", then tap Send"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Type("Don't stop, please!"))),
            LocalPlanner.parse("type 'Don\\'t stop, please!'"),
        )
        assertEquals(Plan.Commands(listOf(Step.Type("Hello."))), LocalPlanner.parse("type Hello."))
        assertEquals(
            Plan.Commands(listOf(Step.Type("  大家好，然后见！  "))),
            LocalPlanner.parse("输入“  大家好，然后见！  ”。"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Tap("Music and audio"))),
            LocalPlanner.parse("tap \"Music and audio\""),
        )
    }

    @Test
    fun `types into a named field in both languages`() {
        assertEquals(
            Plan.Commands(listOf(Step.Type("Ada Lovelace", "Full Name"))),
            LocalPlanner.parse("Type \"Ada Lovelace\" into the Full Name field."),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Type("abc123", "Password"))),
            LocalPlanner.parse("enter abc123 in the Password field"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Type("张三", "姓名"))),
            LocalPlanner.parse("在姓名输入框输入张三"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Type("明天到家", "备注"))),
            LocalPlanner.parse("输入明天到家到备注输入框"),
        )
    }

    @Test
    fun `searches current or explicitly named app`() {
        assertEquals(
            Plan.Commands(listOf(Step.Search("rain in Shanghai"))),
            LocalPlanner.parse("search for \"rain in Shanghai\""),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("YouTube"), Step.Search("Kotlin tutorials"))),
            LocalPlanner.parse("search for Kotlin tutorials in YouTube"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("Maps"), Step.Search("coffee"))),
            LocalPlanner.parse("search for coffee in the Maps app"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("YouTube"), Step.Search("小猫"))),
            LocalPlanner.parse("在YouTube上搜索小猫"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Open("YouTube"), Step.Search("猫和狗"))),
            LocalPlanner.parse("打开YouTube，然后搜索猫和狗"),
        )
    }

    @Test
    fun `parses navigation point and wait for visible labels`() {
        assertEquals(
            Plan.Commands(listOf(Step.Scroll(Direction.DOWN), Step.Back, Step.Home, Step.Submit)),
            LocalPlanner.parse("scroll down, go back, then go home and press enter"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Scroll(Direction.UP), Step.Scroll(Direction.LEFT))),
            LocalPlanner.parse("向上滚动，然后向左滚动"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Point("Wi-Fi"))),
            LocalPlanner.parse("show me where is Wi-Fi?"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Point("Search"))),
            LocalPlanner.parse("show me where the Search button is"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.Point("设置"), Step.WaitFor("完成"))),
            LocalPlanner.parse("设置在哪里？等待完成出现"),
        )
        assertEquals(
            Plan.Commands(listOf(Step.WaitFor("Ready"))),
            LocalPlanner.parse("wait for Ready to appear"),
        )
    }

    @Test
    fun `rejects unsupported or incomplete chains as a whole`() {
        listOf(
            "Open Settings and delete all files",
            "Open Settings, delete all files",
            "Open Settings and tap",
            "Open Settings and",
            "Open Settings, then restart the phone",
            "tap 30, 50",
            "scroll to the bottom",
            "wait for 5 minutes",
            "search for life in the ocean",
            "type \"unclosed text",
            "type \"hello\" extra",
            "type \"hello\"\"extra\"",
            "",
        ).forEach { instruction ->
            val result = LocalPlanner.parse(instruction)
            assertTrue("Expected Unsupported for: $instruction, got $result", result is Plan.Unsupported)
            assertTrue((result as Plan.Unsupported).reason.isNotBlank())
        }
    }

    @Test
    fun `applies length and expanded step limits`() {
        assertTrue(LocalPlanner.parse("x".repeat(MAX_INSTRUCTION_LENGTH + 1)) is Plan.Unsupported)
        val sixteen = List(MAX_STEPS) { "back" }.joinToString(" and ")
        assertEquals(Plan.Commands(List(MAX_STEPS) { Step.Back }), LocalPlanner.parse(sixteen))
        assertTrue(LocalPlanner.parse("$sixteen and home") is Plan.Unsupported)
        val expanded = List(MAX_STEPS - 1) { "back" }.joinToString(" and ") + " and search for cats in YouTube"
        assertTrue(LocalPlanner.parse(expanded) is Plan.Unsupported)
        val implicitExpanded = List(MAX_STEPS - 1) { "返回" }.joinToString("，") + "，打开时钟点击秒表"
        assertTrue(LocalPlanner.parse(implicitExpanded) is Plan.Unsupported)
    }
}
