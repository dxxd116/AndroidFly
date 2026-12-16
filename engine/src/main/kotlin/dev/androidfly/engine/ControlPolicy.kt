package dev.androidfly.engine

/** User review happens in our overlay, never in content supplied by the target app or model. */
internal sealed interface Gate {
    data object Proceed : Gate
    data class Review(val detail: String) : Gate
    data class Manual(val reason: String) : Gate
}

internal val Action.element: Element?
    get() = when (this) {
        is Action.Tap -> target
        is Action.Type -> target
        is Action.Submit -> target
        is Action.Point -> target
        is Action.Scroll -> target
        else -> null
    }

internal fun Action.title(): String = when (this) {
    is Action.Open -> "Open ${app.name}"
    is Action.Tap -> "Tap ${target.shortLabel()}"
    is Action.Type -> "Type in ${target.shortLabel()}"
    is Action.Submit -> "Submit ${target.shortLabel()}"
    is Action.Scroll -> "Scroll ${direction.name.lowercase()}"
    is Action.Point -> "Here’s ${target.shortLabel()}"
    Action.Back -> "Go back"
    Action.Home -> "Go home"
}

private fun Element.shortLabel() = labels.firstOrNull { it.isNotBlank() }?.take(64)?.replace('\n', ' ')
    ?: if (editable) "the text field" else "this control"

internal val Action.kind: String
    get() = when (this) {
        is Action.Open -> "open"
        is Action.Tap -> "tap"
        is Action.Type -> "type"
        is Action.Submit -> "submit"
        is Action.Scroll -> "scroll"
        is Action.Point -> "point"
        Action.Back -> "back"
        Action.Home -> "home"
    }

private val protectedPackages = setOf(
    "com.android.systemui", "com.android.permissioncontroller", "com.google.android.permissioncontroller",
    "com.android.packageinstaller", "com.google.android.packageinstaller", "com.miui.packageinstaller",
    "com.miui.securitycenter", "com.lbe.security.miui",
)
private val secrets = Regex(
    """\b(password|passcode|passkey|pin|one[ -]time (code|password)|verification code|security code|cvv|cvc)\b|密码|验证码|安全码|支付口令"""
)
private val sensitive = Regex(
    """\b(send|post|publish|upload|share|forward|reply|call|dial|invite|submit|delete|remove|erase|clear|reset|uninstall|install|pay|buy|purchase|order|checkout|subscribe|transfer|confirm|approve|agree|accept|allow|grant|save|apply|connect|disconnect|sign (in|out|up)|log (in|out)|ok|continue|enable|disable|turn (on|off))\b|发送|发布|上传|分享|转发|回复|拨打|呼叫|邀请|提交|删除|移除|清除|清空|重置|卸载|安装|付款|支付|购买|下单|订阅|转账|确认|确定|同意|允许|授权|保存|应用更改|登录|退出|继续|开启|关闭"""
)

fun Screen.restricted(): Boolean = packageName in protectedPackages ||
    elements.any { it.password || it.editable && it.labels.any { label -> secrets.containsMatchIn(label.key()) } }

/** Remove values and copies of them in merged labels before the planner can inspect a screen. */
internal fun Screen.forModel(): Screen {
    val values = elements.mapNotNull { it.value?.key()?.take(200)?.ifBlank { null } }.distinct()
    return copy(elements = elements.filterNot { it.password }.map { element ->
        val labels = element.labels.filterNot { label ->
            val normalized = label.key()
            values.any { value -> normalized.contains(value) }
        }
        element.copy(labels = labels, value = null)
    })
}

internal fun guard(screen: Screen, action: Action, model: Boolean): Gate {
    if (action is Action.Open || action == Action.Home || action == Action.Back) return Gate.Proceed
    if (screen.restricted()) return Gate.Manual("This screen needs your input. Please take over.")
    val target = action.element
    if (target != null && (target.password || !target.enabled || target !in screen.elements)) {
        return Gate.Manual("That control is unavailable. Please take over.")
    }
    if (action is Action.Point || action is Action.Scroll) return Gate.Proceed
    val label = target?.labels.orEmpty().joinToString(" ") { it.key() }
    if (secrets.containsMatchIn(label)) return Gate.Manual("Enter private details yourself.")
    return when {
        model && action is Action.Type -> {
            val verb = if (action.target.value.isNullOrEmpty()) "Type" else "Replace the existing text with"
            Gate.Review("$verb “${action.value}” in this field?")
        }
        action is Action.Type && !action.target.value.isNullOrEmpty() && action.value != action.target.value ->
            Gate.Review("Replace the text already in this field?")
        action is Action.Submit && !action.target.isSearch() ->
            Gate.Review("Submit this field? This could send a message.")
        action is Action.Tap && (action.target.checked != null || sensitive.containsMatchIn(label)) ->
            Gate.Review("Allow “${action.title()}” in this app?")
        model && (action is Action.Tap || action is Action.Submit) ->
            Gate.Review("The model suggests “${action.title()}”. Allow once?")
        else -> Gate.Proceed
    }
}
