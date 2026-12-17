package dev.androidfly.engine

import java.text.Normalizer
import java.util.Locale

internal sealed interface Resolution {
    data class Ready(val action: Action) : Resolution
    data class Missing(val reason: String) : Resolution
    data class Ambiguous(val reason: String) : Resolution
    data class Found(val title: String, val target: Element? = null) : Resolution
}

private val whitespace = Regex("\\s+")
internal fun String.key(): String = Normalizer.normalize(this, Normalizer.Form.NFKC)
    .trim().trimEnd('.', '…').lowercase(Locale.ROOT).replace(whitespace, " ")

private val appAliases = listOf(
    setOf("settings", "system settings", "设置", "系统设置", "com.android.settings"),
    setOf("clock", "时钟", "闹钟", "com.google.android.deskclock", "com.android.deskclock"),
    setOf("calculator", "计算器", "com.google.android.calculator", "com.android.calculator2", "com.miui.calculator"),
    setOf("contacts", "通讯录", "联系人", "com.google.android.contacts", "com.android.contacts"),
    setOf("camera", "相机", "com.android.camera", "com.android.camera2"),
    setOf("calendar", "日历", "com.google.android.calendar", "com.android.calendar"),
    setOf("youtube", "油管", "com.google.android.youtube"),
    setOf("chrome", "谷歌浏览器", "com.android.chrome"),
    setOf("maps", "google maps", "谷歌地图", "com.google.android.apps.maps"),
    setOf("photos", "google photos", "谷歌相册", "com.google.android.apps.photos"),
    setOf("wechat", "we chat", "微信", "com.tencent.mm"),
    setOf("douyin", "抖音", "com.ss.android.ugc.aweme"),
    setOf("kuaishou", "快手", "com.smile.gifmaker"),
)

/** Launcher aliases for one installed app, with package identity taking precedence. */
internal fun appAliasesFor(app: AppInfo): Set<String> {
    val packageName = app.packageName.key()
    return appAliases.firstOrNull { packageName in it }
        ?: appAliases.firstOrNull { app.name.key() in it }.orEmpty()
}

private val labelAliases = listOf(
    setOf("display", "display & touch", "display and touch", "显示", "显示与触控", "显示和触控", "显示与亮度"),
    setOf("battery", "电池", "省电与电池"),
    setOf("accessibility", "无障碍", "无障碍功能"),
    setOf("apps", "应用", "应用管理"),
    setOf("network & internet", "network and internet", "网络和互联网"),
    setOf("search", "搜索", "搜寻"),
    setOf("stopwatch", "stop watch", "秒表"), setOf("timer", "timers", "计时器"), setOf("alarm", "alarms", "闹钟"),
    setOf("world clock", "世界时钟"), setOf("bedtime", "就寝"), setOf("reset", "重置"),
    setOf("start", "开始"), setOf("pause", "暂停"), setOf("stop", "停止"),
    setOf("settings", "设置"), setOf("about phone", "关于手机", "我的设备"),
)

internal fun findApp(requested: String, apps: List<AppInfo>): Resolution {
    val key = requested.key()
    val aliases = appAliases.firstOrNull { key in it }.orEmpty()
    val matches = apps.filter { it.packageName == key || it.name.key() == key }.ifEmpty {
        apps.filter { it.name.key() in aliases || it.packageName in aliases }
    }.distinctBy { it.packageName }
    return when (matches.size) {
        0 -> Resolution.Missing("No app named “$requested”. Use its name from the launcher.")
        1 -> Resolution.Ready(Action.Open(matches.single()))
        else -> Resolution.Ambiguous("Several apps match “$requested”. Use the package name.")
    }
}

internal fun List<Element>.matching(requested: String, exactOnly: Boolean = false): List<Element> {
    val key = requested.key()
    if (key.isBlank()) return emptyList()
    val aliases = labelAliases.firstOrNull { key in it }.orEmpty()
    val candidates = map { element ->
        val rank = element.labels.minOfOrNull { raw ->
            val label = raw.key()
            when {
                label == key -> 0
                label in aliases -> 1
                !exactOnly && key.length >= 2 && (label.startsWith("$key ") || label.startsWith("$key,") ||
                    label.startsWith("$key，") || label.startsWith("$key:")) -> 2
                else -> 3
            }
        } ?: 3
        element to rank
    }
    val best = candidates.minOfOrNull { it.second } ?: return emptyList()
    if (best == 3) return emptyList()
    return candidates.filter { it.second == best }.map { it.first }
}

internal fun Element.isSearch(): Boolean = labels.any {
    val key = it.key()
    key == "find" || key.startsWith("search") || key.startsWith("搜索") || key.startsWith("搜一搜")
}

internal fun resolve(step: Step, screen: Screen, apps: List<AppInfo>): Resolution {
    val elements = screen.elements.filter { it.enabled && !it.password }
    fun select(candidates: List<Element>, name: String, action: (Element) -> Action) = when (candidates.size) {
        0 -> Resolution.Missing("I can’t find $name on this screen.")
        1 -> Resolution.Ready(action(candidates.single()))
        else -> Resolution.Ambiguous("Several controls match $name. Use a more specific label.")
    }
    return when (step) {
        is Step.Open -> findApp(step.app, apps)
        is Step.Point -> select(elements.matching(step.label), "“${step.label}”", Action::Point)
        is Step.Tap -> {
            // Some tab bars remove ACTION_CLICK from the current tab. An exact, unique
            // selected label satisfies the step without tapping a different, partial match.
            val exact = elements.filter {
                it.clickable || it.editable || (it.selected && it.checked == null && !it.scrollable)
            }.matching(step.label, exactOnly = true)
            val tab = exact.singleOrNull()
            when {
                tab != null && !tab.clickable && !tab.editable ->
                    Resolution.Found("Already selected “${step.label}”", tab)
                exact.size > 1 -> Resolution.Ambiguous("Several controls match “${step.label}”. Use a more specific label.")
                else -> select(exact.ifEmpty { elements.filter { it.clickable || it.editable }.matching(step.label) },
                    "a button named “${step.label}”", Action::Tap)
            }
        }
        is Step.Type -> {
            val fields = elements.filter { it.editable }
            val matches = if (step.field != null) fields.matching(step.field) else fields.filter { it.focused }.ifEmpty { fields }
            select(matches, step.field?.let { "the “$it” field" } ?: "an editable field") { Action.Type(it, step.value) }
        }
        is Step.Search -> {
            val fields = elements.filter { it.editable && it.isSearch() }
            if (fields.isNotEmpty()) select(fields, "the search field") { Action.Type(it, step.query) }
            else select(elements.filter { it.clickable && it.isSearch() }, "Search", Action::Tap)
        }
        is Step.WaitFor -> if (elements.matching(step.label).isEmpty())
            Resolution.Missing("“${step.label}” didn’t appear.") else Resolution.Found("Found the requested label")
        is Step.Scroll -> {
            val scroll = elements.filter { it.scrollable }.maxByOrNull {
                with(it.bounds) { (right - left).toLong() * (bottom - top) }
            }
            Resolution.Ready(Action.Scroll(step.direction, scroll))
        }
        Step.Submit -> select(elements.filter { it.editable && it.focused }, "a focused field", Action::Submit)
        Step.Back -> Resolution.Ready(Action.Back)
        Step.Home -> Resolution.Ready(Action.Home)
    }
}
