package dev.androidfly.engine.live

import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import kotlin.math.abs

/**
 * Evidence from the current accessibility observation. These checks identify the
 * visible chat, editor and Send control; they do not authorize an action.
 */
internal fun chatComposer(screen: Screen, bounds: Box): Element? {
    if (!bounds.validChatBounds() || screen.elements.any { it.password }) return null
    val field = screen.elements.filter { it.enabled && it.editable && !it.password }.singleOrNull() ?: return null
    if (screen.elements.count { it.id == field.id } != 1 || field.id == screen.browserAddressId ||
        !bounds.containsChat(field.bounds) || field.labels.any(::nonMessageField)
    ) return null

    val width = bounds.right.toLong() - bounds.left
    val height = bounds.bottom.toLong() - bounds.top
    val fieldWidth = field.bounds.right.toLong() - field.bounds.left
    val fieldHeight = field.bounds.bottom.toLong() - field.bounds.top
    val fieldTop = field.bounds.top.toLong() - bounds.top
    if (fieldWidth * 4 < width || fieldHeight * 3 > height ||
        fieldTop * 100 < height * if (screen.keyboardVisible) 30 else 55
    ) return null

    if (screen.elements.any { candidate ->
            candidate.id != field.id && candidate.labels.any(::credentialField) &&
                candidate.bounds.bottom <= field.bounds.top &&
                field.bounds.top.toLong() - candidate.bounds.bottom <= fieldHeight
        }
    ) return null
    if (chatHeader(screen, bounds) == null) return null

    val nearby = screen.elements.filter { candidate ->
        candidate.id != field.id && candidate.enabled && candidate.clickable && !candidate.editable &&
            bounds.containsChat(candidate.bounds) && sameChatRow(field.bounds, candidate.bounds)
    }
    if (nearby.any { candidate -> candidate.labels.any(::searchField) }) return null
    val hasMessageHint = field.labels.any(::messageField)
    val hasChatControl = nearby.any { candidate -> candidate.labels.any(::chatControl) }
    val hasSend = nearby.any { candidate -> isSendLabel(candidate) && rightOfChatField(field.bounds, candidate.bounds) }
    if (hasMessageHint || hasChatControl || hasSend) return field

    // Some apps expose their icon buttons without labels. The input row then needs
    // a control on each side and a message list above it as structural evidence.
    val leftIcon = nearby.any { it.labels.isEmpty() && it.bounds.right <= field.bounds.left }
    val rightIcon = nearby.any { it.labels.isEmpty() && it.bounds.left >= field.bounds.right }
    val messageList = screen.elements.any { candidate ->
        candidate.enabled && candidate.scrollable && bounds.containsChat(candidate.bounds) &&
            candidate.bounds.top < field.bounds.top && candidate.bounds.bottom <= field.bounds.bottom &&
            (candidate.bounds.bottom.toLong() - candidate.bounds.top) * 6 >= height
    }
    return field.takeIf { leftIcon && rightIcon && messageList }
}

/** Return the actual title only when the supplied recipient matches the unique visible title. */
internal fun chatRecipient(screen: Screen, bounds: Box, name: String): String? =
    chatComposer(screen, bounds)?.let { chatHeader(screen, bounds)?.title }?.takeIf { it == name.trim() }

/** Resolve one labelled Send control on the same row and to the right of the chat editor. */
internal fun chatSendButton(screen: Screen, bounds: Box): Element? {
    val field = chatComposer(screen, bounds) ?: return null
    return screen.elements.filter { candidate ->
        candidate.id != field.id && candidate.enabled && candidate.clickable && !candidate.editable &&
            !candidate.password && bounds.containsChat(candidate.bounds) && isSendLabel(candidate) &&
            sameChatRow(field.bounds, candidate.bounds) && rightOfChatField(field.bounds, candidate.bounds) &&
            screen.elements.count { it.id == candidate.id } == 1
    }.singleOrNull()
}

internal class ChatHeader(val title: String, val bounds: Box)

internal fun chatHeader(screen: Screen, bounds: Box): ChatHeader? {
    if (!bounds.validChatBounds()) return null
    val width = bounds.right.toLong() - bounds.left
    val height = bounds.bottom.toLong() - bounds.top
    val lists = screen.elements.filter { it.scrollable }
    val rows = screen.elements.filter { element ->
        val box = element.bounds
        val centerX = box.left.toLong() + box.right - 2L * bounds.left
        element.labels.isNotEmpty() && element.enabled && !element.editable && !element.password && !element.scrollable && !element.tab &&
            element.checked == null && bounds.containsChat(box) &&
            (box.top.toLong() - bounds.top) * 100 <= height * 10 &&
            (box.bottom.toLong() - bounds.top) * 100 <= height * 18 &&
            centerX * 100 >= width * 30 && centerX * 100 <= width * 170 &&
            (box.bottom.toLong() - box.top) * 100 <= height * 12 &&
            lists.none { it.bounds.containsChat(box) }
    }
    // On tall phones a line of chat history can also be within the top 10%.
    // Only the first row can be a header. Reject competing titles on that row.
    val first = rows.minByOrNull { it.bounds.top } ?: return null
    // Include a subtitle or a second line separated by just a few pixels.
    return rows.filter { it.bounds.top < first.bounds.bottom + height / 100 }.flatMap { element ->
        element.labels.map(String::trim).filter { it.isNotEmpty() && !genericChatTitle(it) }
            .map { ChatHeader(it, element.bounds) }
    }.singleOrNull()?.takeIf { it.bounds.top < first.bounds.bottom }
}

private fun Box.validChatBounds(): Boolean = right > left && bottom > top

private fun Box.containsChat(inner: Box): Boolean = inner.validChatBounds() &&
    inner.left >= left && inner.top >= top && inner.right <= right && inner.bottom <= bottom

private fun sameChatRow(field: Box, control: Box): Boolean {
    val distance = abs((field.top.toLong() + field.bottom) - (control.top.toLong() + control.bottom))
    val largerHeight = maxOf(field.bottom.toLong() - field.top, control.bottom.toLong() - control.top)
    return distance <= largerHeight
}

private fun rightOfChatField(field: Box, control: Box): Boolean =
    control.left >= field.right - (field.right.toLong() - field.left) / 20 &&
        control.left.toLong() + control.right > field.left.toLong() + field.right

private fun isSendLabel(element: Element): Boolean =
    element.labels.isNotEmpty() && element.labels.all { it.trim().equals("send", true) || it.trim() == "发送" }

private fun searchField(label: String): Boolean = SEARCH_FIELD.containsMatchIn(label.trim())
private fun credentialField(label: String): Boolean = CREDENTIAL_FIELD.containsMatchIn(label.trim())
private fun nonMessageField(label: String): Boolean = searchField(label) || credentialField(label)
private fun messageField(label: String): Boolean = MESSAGE_FIELD.matches(label.trim())
private fun chatControl(label: String): Boolean = CHAT_CONTROL.matches(label.trim())
private fun genericChatTitle(label: String): Boolean = GENERIC_TITLE.matches(label)

private val SEARCH_FIELD = Regex("(?i)\\b(?:search|find|query|address|url|recipient|subject|email|username)\\b|搜索|查找|查询|网址|地址栏|收件人|发给|电子邮件|用户名")
private val CREDENTIAL_FIELD = Regex("(?i)\\b(?:password|passcode|passphrase|otp|one[ -]?time|verification code|security code|credential|secret|pin)\\b|密码|口令|验证码|动态码|校验码|安全码|支付密码|密钥")
private val MESSAGE_FIELD = Regex("(?i)(?:message|type a message|write a message|enter message|chat message|输入消息|输入聊天内容|输入文字|发送消息|发消息|消息)")
private val CHAT_CONTROL = Regex("(?i)(?:emoji|emojis|sticker|stickers|voice|voice message|more|more options|switch to voice|record voice|表情|表情按钮|语音|语音消息|语音输入|切换到按住说话|按住说话|更多|更多功能|更多功能按钮|更多选项)")
private val GENERIC_TITLE = Regex("(?i)(?:wechat|we chat|微信|聊天|聊天列表|chats?|messages?|消息|通讯录|联系人|contacts?|发现|discover|我|me|myself|自己|搜索|search|查找|find|返回|back|关闭|close|取消|cancel|完成|done|确定|ok|菜单|menu|更多|more|更多选项|more options|聊天信息|chat info|搜索聊天内容|语音聊天|视频聊天|voice call|video call)(?:\\s*[(（]\\d+[)）])?")
