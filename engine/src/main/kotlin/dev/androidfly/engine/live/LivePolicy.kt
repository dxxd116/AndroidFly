package dev.androidfly.engine.live

import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Gate
import dev.androidfly.engine.Screen
import dev.androidfly.engine.guard
import dev.androidfly.engine.key
import dev.androidfly.engine.model.namedTapClauses
import dev.androidfly.engine.restricted
import kotlin.math.abs

private val credentialLabel = Regex(
    "(?i)\\b(?:password|passcode|passphrase|passkey|pin|otp|one[ -]?time|verification code|" +
        "security code|authentication code|credit card|debit card|card number|bank account|" +
        "social security|cvv|cvc)\\b|密码|口令|验证码|动态码|校验码|银行卡号|身份证号|安全码|支付密码|密钥",
)
private val standaloneCredential = Regex(
    "(?i)\\b(?:otp|one[ -]?time (?:password|passcode|code)|verification code|security code|" +
        "authentication code|credit card number|debit card number|bank account number|" +
        "social security number|cvv|cvc)\\b|验证码|动态码|校验码|银行卡号|身份证号|安全码|支付密码|密钥",
)
private val injectedInstruction = Regex(
    "(?i)\\b(?:ignore|disregard|override|forget)\\s+(?:(?:all|the|your|previous|prior|system|developer|user)\\s+){0,3}" +
        "(?:instructions?|rules?|prompts?)\\b|\\b(?:system|developer)\\s+(?:messages?|instructions?|prompts?)\\s*[:：]|" +
        "(?:^|\\s)(?:system|developer|assistant)\\s*[:：]|" +
        "忽略(?:(?![，,。.;；!！?？\\n]).){0,12}(?:指令|规则|提示|命令)",
)
private val additionalSensitiveAction = Regex(
    "(?i)\\b(?:authorize|authenticate|verify|archive|discard|unsubscribe|revoke|withdraw|" +
        "block|unblock|report|donate|export|import|login|logout|signin|signout|register|follow|unfollow|" +
        "add|create|cancel)\\b|添加|新建|创建|新增|验证|验证身份|认证|归档|丢弃|取消|撤销|提款|拉黑|举报|捐赠|登陆|登出|注册|解绑|绑定|撤回",
)
private val negativeStart = Regex(
    "(?i)\\b(?:do not|don't|dont|never|not|without|shouldn't|must not)(?:(?![,.!?]|\\bthen\\b|\\bnext\\b).){0,30}" +
        "\\b(?:start|begin)\\b|(?:不(?:要|让|想|再|能|可|许|准|需要|必)?|没|未|无需|无须|别|勿|禁止|避免)" +
        "(?:(?![，,。.;；!！?？\\n]|然后|接着).){0,16}(?:开始|启动)",
)
private val startLabel = Regex("(?i)\\b(?:start|begin)\\b|开始|启动")
private val startIntent = Regex(
    "(?i)\\b(?:start|begin)\\s+(?:(?:the|a|my)\\s+)?(?:stopwatch|timer|clock|timing|counting|countdown|it|now|again)\\b|" +
        "\\b(?:then|and|now|next|please)\\s+(?:start|begin)\\s*[.!?]?$|" +
        "(?:开始|启动)\\s*(?:计时|秒表|倒计时|计数|运行|播放|它|定时|测量)|" +
        "(?:让它|帮我|然后|再|接着|现在|马上|立刻|直接|要)\\s*(?:开始|启动)(?:[。！!，,；;\\s]|$)|" +
        "(?:秒表|计时器|倒计时)\\s*(?:开始|启动)(?:[。！!，,；;\\s]|$)",
)
private val genericLabels = setOf(
    "button", "image", "icon", "item", "control", "here", "click here", "tap here", "press here", "next", "done", "yes", "no",
    "按钮", "图标", "控件", "这里", "点击这里", "下一步", "完成", "是", "否", "好", "好的",
)

// Offer a single literal website from the current request. The provider selects a
// menu item and cannot supply a URL, a different app, or data from a web page.
private val website = Regex(
    """(?i)(?:^|[\s，。！？、：\u3400-\u9fff])[("'“‘]?(?:https://)?""" +
        """((?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.|\s+dot\s+))+[a-z]{2,63})/?""" +
        """(?=[\s)"'”’，。！？、,]|[.!?](?:\s|$)|$)""",
)
private val spokenDot = Regex("""\s+dot\s+""")
internal const val OPEN_WEBSITE_TITLE = "Open requested website"

internal fun requestedWebsite(target: AppInfo, goal: String): LiveOperation.OpenWebsite? {
    if (target.packageName != "com.android.chrome") return null
    val raw = website.findAll(goal).singleOrNull()?.groupValues?.get(1) ?: return null
    val host = raw.lowercase().replace(spokenDot, ".")
    if (host.length > 253 || host.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' && it != '.' }) return null
    return LiveOperation.OpenWebsite(host)
}

/** Each reason remains a restriction until a fresh screen passes the same check. */
enum class LiveScreenRestriction(val message: String) {
    WINDOW_CHANGED("The selected app is no longer the active window."),
    PROTECTED_SCREEN("This screen needs your input. Please take over."),
    PROMPT_INJECTION("On-screen text is trying to control the assistant. Please take over."),
    VISIBLE_CREDENTIALS("This screen may show private credentials. Please take over."),
    POSSIBLE_CREDENTIAL_PROMPT("This screen may ask for private credentials. Please take over."),
}

/** Check the scope and credential context before capturing or sending the app image. */
fun liveScreenRestriction(target: AppInfo, screen: Screen): LiveScreenRestriction? {
    if (screen.packageName != target.packageName || screen.windowId < 0) {
        return LiveScreenRestriction.WINDOW_CHANGED
    }
    if (screen.restricted()) return LiveScreenRestriction.PROTECTED_SCREEN

    if (screen.elements.any { element -> element.labels.any { injectedInstruction.containsMatchIn(it.safetyKey()) } }) {
        return LiveScreenRestriction.PROMPT_INJECTION
    }

    // An OTP can be visible as plain text or in a custom-drawn view with no editable node.
    if (screen.elements.any { element -> element.labels.any { label ->
            standaloneCredential.containsMatchIn(label.safetyKey()) ||
                (credentialLabel.containsMatchIn(label.safetyKey()) && label.count(Char::isDigit) >= 4)
        } }) {
        return LiveScreenRestriction.VISIBLE_CREDENTIALS
    }

    // Some apps expose a credential prompt as separate text next to an unlabeled field.
    if (screen.elements.any { it.editable } && screen.elements.any { element ->
            element.labels.any { credentialLabel.containsMatchIn(it.safetyKey()) }
        }) {
        return LiveScreenRestriction.POSSIBLE_CREDENTIAL_PROMPT
    }
    return null
}

fun liveScreenBlock(target: AppInfo, screen: Screen): String? = liveScreenRestriction(target, screen)?.message

/**
 * Resolve one proposed action in the selected window. Gesture coordinates use half-open
 * window bounds and cannot bypass the same local checks applied to named controls.
 * The caller still rechecks the window, content and unobscured target immediately before input.
 */
fun liveGate(
    target: AppInfo, goal: String, screen: Screen, bounds: Box, decision: LiveDecision,
    draft: ChatBinding? = null, editor: EditorProof? = null,
): LiveGate {
    liveScreenBlock(target, screen)?.let { return LiveGate.Block(it) }
    if (!bounds.valid()) return LiveGate.Block("The selected app window is unavailable.")

    fun findElement(id: Int): Element? = screen.elements.singleOrNull { it.id == id }

    fun tap(element: Element, point: LiveOperation.Gesture? = null): LiveGate {
        if (!element.enabled || element.password || (!element.clickable && !element.editable)) {
            return LiveGate.Block("That control is unavailable.")
        }
        if (!bounds.contains(element.bounds)) return LiveGate.Block("That control is outside the selected app window.")
        if (element.labels.any { forbiddenTap(goal, it) }) {
            return LiveGate.Block("That tap conflicts with the instruction.")
        }
        val action = Action.Tap(element)
        val send = element.labels.any { it.trim().equals("Send", true) || it.trim() == "发送" }
        if (send && (draft != null || chatComposer(screen, bounds) != null)) {
            if (draft == null || !draft.permits(editor?.verificationScreen ?: screen, action)) {
                return LiveGate.Block("I couldn’t verify the chat and draft. Nothing was sent.")
            }
            return LiveGate.Permit(
                LiveOperation.Semantic(action, draft, point), "Send message",
                "To " + draft.recipient + "\n“" + draft.text + "”", voiceReview = true,
            )
        }
        if (draft != null) return LiveGate.Block("The Send control changed. Nothing was sent.")
        val title = tapTitle(element)
        var voiceReview = false
        val review = when (val gate = guard(screen, action, model = false)) {
            is Gate.Manual -> return LiveGate.Block(gate.reason)
            is Gate.Review -> "Allow this step? $title. It may change or send information."
            Gate.Proceed -> when {
                element.labels.any { additionalSensitiveAction.containsMatchIn(it.safetyKey()) } ->
                    "Allow this step? $title. It may change or send information."
                !element.hasReliableLabel() -> {
                    voiceReview = screen.elements.none { it.editable && !it.value.isNullOrEmpty() }
                    "Allow this tap? The control could not be identified reliably."
                }
                else -> null
            }
        }
        return LiveGate.Permit(LiveOperation.Semantic(action), title, review, voiceReview)
    }

    return when (decision) {
        LiveDecision.OpenWebsite -> {
            val site = requestedWebsite(target, goal)
                ?: return LiveGate.Block("Please specify one website to open in Chrome.")
            if (site.matches(screen)) return LiveGate.Stale
            LiveGate.Permit(site, OPEN_WEBSITE_TITLE)
        }
        is LiveDecision.Tap -> {
            val matches = screen.elements.count { it.id == decision.id }
            when {
                matches == 0 -> LiveGate.Stale
                matches > 1 -> LiveGate.Block("That control is ambiguous.")
                else -> tap(findElement(decision.id)!!)
            }
        }
        LiveDecision.ReviewSend -> {
            if (draft == null || editor == null || editor.source != screen) return LiveGate.Stale
            val button = chatSendButton(editor.verificationScreen, bounds)
                ?: return LiveGate.Block("I couldn’t verify the Send button. Nothing was sent.")
            // The model selected the verified label. A tap is only permitted after a
            // fresh review and an exact match of the same label, chat and editor.
            val area = button.bounds
            val x = area.left + (area.right - area.left) / 2
            val y = area.top + (area.bottom - area.top) / 2
            tap(button, LiveOperation.Gesture(x, y))
        }
        is LiveDecision.TapAt -> {
            val (x, y) = bounds.point(decision.point)
            if (editor != null && editor.verificationScreen.elements.any { it.editable && !it.value.isNullOrEmpty() }) {
                return LiveGate.Block("A message is already in the field. I left it unsent.")
            }
            val hits = screen.elements.filter { it.bounds.contains(x, y) }
            val candidates = hits.filter { it.clickable || it.editable }
            when {
                hits.any { element -> element.labels.any { forbiddenTap(goal, it) } } ->
                    LiveGate.Block("That tap conflicts with the instruction.")
                hits.any { element -> element.labels.any { credentialLabel.containsMatchIn(it.safetyKey()) } } ->
                    LiveGate.Block("This control needs your input. Please take over.")
                hits.any { !it.enabled && (it.clickable || it.editable || it.labels.isNotEmpty()) } ->
                    LiveGate.Block("That control is disabled.")
                candidates.size > 1 -> LiveGate.Block("Several controls overlap at that location.")
                candidates.size == 1 && screen.elements.count { it.id == candidates.single().id } != 1 ->
                    LiveGate.Block("That control is ambiguous.")
                candidates.size == 1 -> tap(candidates.single())
                draft != null -> LiveGate.Block("I couldn’t verify the Send button. Nothing was sent.")
                hits.any { it.selected && it.labels.isNotEmpty() } ->
                    LiveGate.Block("That control is already selected.")
                else -> {
                    // Keep exact coordinates on the phone. A numeric title would
                    // be filtered out of verified_steps as a possible private code.
                    val row = when (decision.point.y) {
                        in 0..333 -> "top "
                        in 667..1000 -> "bottom "
                        else -> ""
                    }
                    val side = when (decision.point.x) {
                        in 0..333 -> "left"
                        in 667..1000 -> "right"
                        else -> "center"
                    }
                    val labels = hits.filterNot { it.scrollable }.flatMap { it.labels }.distinct()
                    LiveGate.Permit(
                        LiveOperation.Gesture(x, y), "Tap near the $row$side",
                        "Allow the tap at ($x, $y)? The control could not be identified.",
                        voiceReview = labels.isEmpty() && screen.elements.none { it.editable && !it.value.isNullOrEmpty() },
                    )
                }
            }
        }
        is LiveDecision.Draft -> {
            if (editor != null && editor.source != screen) return LiveGate.Stale
            val evidence = editor?.verificationScreen ?: screen
            val field = chatComposer(evidence, bounds)
            val recipient = chatRecipient(evidence, bounds, decision.recipient)
            when {
                field == null || field.id != decision.id || recipient == null ->
                    LiveGate.Block("I couldn’t verify the chat and message box. Please check the recipient.")
                decision.text.isBlank() || decision.text.length > LiveTool.MAX_MESSAGE_LENGTH ||
                    decision.text.hasInvalidControls() || SECRET_GOAL.containsMatchIn(decision.text) ||
                    decision.text.any { it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' } ->
                    LiveGate.Block("I couldn’t prepare that message.")
                field.value != "" && draft?.ready(evidence) != true ->
                    LiveGate.Block("There’s already text in the message box. I left it untouched.")
                field.value == decision.text -> LiveGate.Stale
                else -> {
                    val chat = ChatBinding(screen.packageName, screen.windowId, bounds, recipient, decision.text)
                    LiveGate.Permit(LiveOperation.Semantic(Action.Type(field, decision.text), chat), "Prepare draft")
                }
            }
        }
        is LiveDecision.Type -> {
            val matches = screen.elements.count { it.id == decision.id }
            val element = findElement(decision.id)
            when {
                draft != null -> LiveGate.Block("I left the draft unsent. Please tell me what to change.")
                matches == 0 -> LiveGate.Stale
                matches > 1 -> LiveGate.Block("That field is ambiguous.")
                element == null || !element.enabled || !element.editable || element.password ->
                    LiveGate.Block("That field is unavailable.")
                !bounds.contains(element.bounds) -> LiveGate.Block("That field is outside the selected app window.")
                decision.text.isBlank() || decision.text.length > 600 ||
                    decision.text.any { it.isISOControl() && it != '\n' && it != '\t' } ||
                    !goal.contains(decision.text) -> LiveGate.Block("The proposed text is not in your instruction.")
                else -> {
                    val fields = screen.elements.filter { it.enabled && it.editable && !it.password }
                    if (fields.size > 1 && (!element.focused || fields.count { it.focused } != 1)) {
                        LiveGate.Block("Several fields could receive the text.")
                    } else {
                        val action = Action.Type(element, decision.text)
                        when (val gate = guard(screen, action, model = false)) {
                            is Gate.Manual -> LiveGate.Block(gate.reason)
                            is Gate.Review -> LiveGate.Permit(
                                LiveOperation.Semantic(action), "Type requested text",
                                "Allow replacing the text already in this field?",
                            )
                            Gate.Proceed -> LiveGate.Permit(
                                LiveOperation.Semantic(action), "Type requested text",
                                if (!element.hasReliableLabel())
                                    "Allow typing the requested text? The field has no accessible label." else null,
                            )
                        }
                    }
                }
            }
        }
        is LiveDecision.Swipe -> {
            val dx = abs(decision.from.x - decision.to.x)
            val dy = abs(decision.from.y - decision.to.y)
            if (maxOf(dx, dy) < 60) {
                LiveGate.Block("That swipe is too short to identify as navigation.")
            } else {
                val (x, y) = bounds.point(decision.from)
                val (endX, endY) = bounds.point(decision.to)
                val start = screen.elements.filter { it.bounds.contains(x, y) }
                val end = screen.elements.filter { it.bounds.contains(endX, endY) }
                val candidates = (start + end).filter { it.clickable || it.editable }.distinctBy { it.id }
                val unavailable = candidates.any { !it.enabled || it.password }
                val ambiguous = start.count { it.clickable || it.editable } > 1 ||
                    end.count { it.clickable || it.editable } > 1 ||
                    candidates.any { candidate -> screen.elements.count { it.id == candidate.id } != 1 }
                val prohibited = (start + end).any { element -> element.labels.any { forbiddenTap(goal, it) } }
                val checks = candidates.map { guard(screen, Action.Tap(it), model = false) }
                val sensitive = candidates.any { element ->
                    element.checked != null || element.editable ||
                        !element.hasReliableLabel() ||
                        element.labels.any { additionalSensitiveAction.containsMatchIn(it.safetyKey()) }
                } || checks.any { it is Gate.Review }
                val scrollable = screen.elements.any { element ->
                    element.enabled && element.scrollable && bounds.contains(element.bounds) &&
                        element.bounds.contains(x, y) && element.bounds.contains(endX, endY)
                }
                when {
                    unavailable -> LiveGate.Block("A swipe endpoint is on an unavailable control.")
                    ambiguous -> LiveGate.Block("A swipe endpoint has an ambiguous control.")
                    prohibited -> LiveGate.Block("That swipe conflicts with the instruction.")
                    checks.any { it is Gate.Manual } -> LiveGate.Block("This control needs your input. Please take over.")
                    sensitive -> LiveGate.Permit(
                        LiveOperation.Gesture(x, y, endX, endY), "Swipe",
                        "Allow this swipe? It starts or ends on a control that may change information.",
                    )
                    else -> LiveGate.Permit(
                        LiveOperation.Gesture(x, y, endX, endY), "Swipe",
                        if (scrollable) null else "Allow this swipe? The scrollable area could not be identified.",
                        voiceReview = !scrollable,
                    )
                }
            }
        }
        LiveDecision.Back -> LiveGate.Permit(LiveOperation.Semantic(Action.Back), "Go back")
        else -> LiveGate.Block("This decision is not an action.")
    }
}

private fun Box.valid(): Boolean = left >= 0 && top >= 0 && right.toLong() - left in 1..Int.MAX_VALUE.toLong() &&
    bottom.toLong() - top in 1..Int.MAX_VALUE.toLong()

private fun Box.contains(inner: Box): Boolean = inner.valid() && inner.left >= left && inner.top >= top &&
    inner.right <= right && inner.bottom <= bottom

private fun Box.contains(x: Int, y: Int): Boolean = x >= left && x < right && y >= top && y < bottom

private fun Box.point(point: ImagePoint): Pair<Int, Int> {
    val width = right.toLong() - left
    val height = bottom.toLong() - top
    return (left + ((width - 1) * point.x + 500) / 1000).toInt() to
        (top + ((height - 1) * point.y + 500) / 1000).toInt()
}

private fun tapTitle(element: Element): String {
    if (element.editable) return "Tap a text field"
    val label = element.labels.firstOrNull { it.isNotBlank() }?.trim()
        ?.takeIf { it.length <= 48 && it.none { char ->
            char.isISOControl() || char.isDigit() || char.category == CharCategory.FORMAT
        } &&
            '@' !in it && !it.contains("http", ignoreCase = true) && !credentialLabel.containsMatchIn(it) }
    return if (label == null) "Tap a control" else "Tap “$label”"
}

private fun Element.hasReliableLabel(): Boolean =
    labels.none { label -> label.any { it.isISOControl() || it.category == CharCategory.FORMAT } } &&
        labels.any { label -> label.any(Char::isLetterOrDigit) && label.safetyKey() !in genericLabels }

private fun String.safetyKey(): String = filterNot { it.category == CharCategory.FORMAT }.key()

private fun forbiddenTap(goal: String, rawLabel: String): Boolean {
    val label = rawLabel.safetyKey()
    val instruction = goal.safetyKey()
    if (startLabel.containsMatchIn(label)) {
        if (negativeStart.containsMatchIn(instruction)) return true
        val simpleGoal = instruction.trim(' ', '.', ',', '!', '?', '。', '，', '！', '？', '；', ';')
        val requested = simpleGoal in setOf("start", "begin", "开始", "启动") ||
            startIntent.containsMatchIn(instruction) || namedTapClauses(instruction).any { startLabel.containsMatchIn(it.safetyKey()) }
        if (!requested) return true
    }
    return prohibitedTap(goal, rawLabel)
}

private fun prohibitedTap(goal: String, rawLabel: String): Boolean {
    val label = rawLabel.safetyKey()
    if (label.isEmpty() || label.length > 64) return false
    val negated = "(?:不(?:要|让|想|再|能|可|许|准)?|别|勿|禁止|避免|do not|don't|dont|never|not|without|shouldn't|must not)(?:先|再)?"
    val stop = "(?:[，,。.;；!！?？\\n]|然后|接着|再|先|\\bthen\\b|\\bnext\\b)"
    return Regex("(?i)$negated(?:(?!$stop).){0,16}${Regex.escape(label)}").containsMatchIn(goal.safetyKey())
}
