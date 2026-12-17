package dev.androidfly.engine.live

import dev.androidfly.engine.Box
import dev.androidfly.engine.Element
import dev.androidfly.engine.Screen
import org.junit.Assert.*
import org.junit.Test

class ChatEvidenceTest {
    private val window = Box(0, 0, 1000, 2000)
    private val title = Element(1, listOf("River"), Box(300, 80, 700, 170))
    private val field = Element(2, listOf("Message"), Box(80, 1700, 780, 1840),
        editable = true, focused = true, value = "")
    private val send = Element(3, listOf("Send"), Box(790, 1700, 960, 1840), clickable = true)
    private val messages = Element(4, emptyList(), Box(0, 180, 1000, 1690), scrollable = true)
    private val base = Screen("example.chat", listOf(title, messages, field, send), windowId = 7)

    @Test fun firstMessageNearTheTopIsNotASecondTitleOrAReplacementForAMissingHeader() {
        val body = Element(8, listOf("First line"), Box(45, 184, 955, 245))
        val screen = base.copy(elements = base.elements + body)
        assertEquals("River", chatRecipient(screen, window, "River"))
        assertNull(chatRecipient(screen, window, "First line"))
        assertNull(chatRecipient(screen.copy(elements = screen.elements - title), window, "First line"))
        val generic = title.copy(labels = listOf("WeChat"))
        assertNull(chatRecipient(screen.copy(elements = listOf(generic, body, field, send)), window, "First line"))
    }

    @Test fun acceptsBlankAndFilledComposersAndBothCommonSendLabels() {
        assertEquals(field, chatComposer(base, window))
        assertEquals("River", chatRecipient(base, window, "River"))
        assertEquals(send, chatSendButton(base, window))

        val chineseTitle = title.copy(labels = listOf("文件传输助手"))
        val filled = field.copy(labels = emptyList(), value = "下午好！")
        val chineseSend = send.copy(labels = listOf("发送"))
        val chat = base.copy(elements = listOf(chineseTitle, messages, filled, chineseSend))
        assertEquals(filled, chatComposer(chat, window))
        assertEquals("文件传输助手", chatRecipient(chat, window, "文件传输助手"))
        assertEquals(chineseSend, chatSendButton(chat, window))
    }

    @Test fun blankComposerCanUseMessageHintOrAdjacentChatControlsWithoutSend() {
        val noSend = base.copy(elements = listOf(title, messages, field))
        assertEquals(field, chatComposer(noSend, window))
        assertNull(chatSendButton(noSend, window))

        val blank = field.copy(labels = emptyList())
        val voice = Element(5, listOf("切换到按住说话"), Box(0, 1700, 75, 1840), clickable = true)
        val emoji = Element(6, listOf("表情"), Box(790, 1700, 855, 1840), clickable = true)
        val chat = base.copy(elements = listOf(title, messages, blank, voice, emoji))
        assertEquals(blank, chatComposer(chat, window))
        assertEquals("River", chatRecipient(chat, window, "River"))
        assertNull(chatSendButton(chat, window))
    }

    @Test fun iconOnlyComposerRequiresAListAndControlsOnBothSides() {
        val blank = field.copy(labels = emptyList())
        val left = Element(5, emptyList(), Box(0, 1700, 75, 1840), clickable = true)
        val right = Element(6, emptyList(), Box(790, 1700, 855, 1840), clickable = true)
        val chat = base.copy(elements = listOf(title, messages, blank, left, right))
        assertEquals(blank, chatComposer(chat, window))
        assertNull(chatComposer(chat.copy(elements = listOf(title, messages, blank, right)), window))
        assertNull(chatComposer(chat.copy(elements = listOf(title, blank, left, right)), window))
        assertNull(chatComposer(chat.copy(elements = listOf(title, blank)), window))
    }

    @Test fun keyboardMovesTheComposerWithoutChangingChatEvidence() {
        val moved = field.copy(bounds = Box(80, 760, 780, 900), value = "Hello")
        val movedSend = send.copy(bounds = Box(790, 760, 960, 900))
        val page = base.copy(elements = listOf(title, moved, movedSend), keyboardVisible = true)
        assertEquals(moved, chatComposer(page, window))
        assertEquals(movedSend, chatSendButton(page, window))
        assertNull(chatComposer(page.copy(keyboardVisible = false), window))
    }

    @Test fun recognizesOffsetWindowUsingCoordinatesRelativeToItsOwnBounds() {
        val shifted = Box(100, 200, 1100, 2200)
        fun move(box: Box) = Box(box.left + 100, box.top + 200, box.right + 100, box.bottom + 200)
        val shiftedTitle = title.copy(bounds = move(title.bounds))
        val shiftedField = field.copy(bounds = move(field.bounds))
        val shiftedSend = send.copy(bounds = move(send.bounds))
        val chat = base.copy(elements = listOf(shiftedTitle, shiftedField, shiftedSend))
        assertEquals(shiftedField, chatComposer(chat, shifted))
        assertEquals("River", chatRecipient(chat, shifted, "River"))
        assertEquals(shiftedSend, chatSendButton(chat, shifted))
    }

    @Test fun searchAddressCredentialsAndAmbiguousFieldsAreNotChatComposers() {
        for (label in listOf("Search", "搜索", "Type to find", "URL", "收件人", "Password", "验证码")) {
            val other = field.copy(labels = listOf(label))
            assertNull(label, chatComposer(base.copy(elements = listOf(title, other, send)), window))
        }
        assertNull(chatComposer(base.copy(browserAddressId = field.id), window))
        assertNull(chatComposer(base.copy(elements = base.elements + field.copy(id = 10)), window))
        assertNull(chatComposer(base.copy(elements = base.elements + field.copy(id = 10, password = true)), window))
        assertNull(chatComposer(base.copy(elements = base.elements + field.copy(id = 2, editable = false)), window))
        val nearSearch = Element(11, listOf("Search"), Box(790, 1700, 960, 1840), clickable = true)
        assertNull(chatComposer(base.copy(elements = listOf(title, field.copy(labels = emptyList()), nearSearch)), window))
        val otpPrompt = Element(12, listOf("验证码"), Box(100, 1610, 300, 1690))
        assertNull(chatComposer(base.copy(elements = listOf(title, otpPrompt, field, send)), window))
        assertNull(chatComposer(base, Box(0, 0, 0, 2000)))
    }

    @Test fun editorMustBeVisibleAndLocatedWhereTheChatInputBelongs() {
        val outside = field.copy(bounds = Box(-1, 1700, 780, 1840))
        assertNull(chatComposer(base.copy(elements = listOf(title, outside, send)), window))
        val tooHigh = field.copy(bounds = Box(80, 250, 780, 390))
        assertNull(chatComposer(base.copy(elements = listOf(title, tooHigh, send)), window))
        val tooNarrow = field.copy(bounds = Box(80, 1700, 180, 1840))
        assertNull(chatComposer(base.copy(elements = listOf(title, tooNarrow, send)), window))
        val huge = field.copy(bounds = Box(80, 1100, 780, 1900))
        assertNull(chatComposer(base.copy(elements = listOf(title, huge, send)), window))
    }

    @Test fun recipientMustBeTheUniqueExactVisibleChatTitle() {
        assertNull(chatRecipient(base, window, "river"))
        assertNull(chatRecipient(base, window, "Riv"))
        assertEquals("River", chatRecipient(base, window, "  River  "))
        val changed = base.copy(elements = listOf(title.copy(labels = listOf("Other")), messages, field, send))
        assertNull(chatRecipient(changed, window, "River"))
        assertEquals("Other", chatRecipient(changed, window, "Other"))
        val duplicate = title.copy(id = 9, bounds = Box(310, 85, 690, 160))
        assertNull(chatRecipient(base.copy(elements = base.elements + duplicate), window, "River"))
        val second = title.copy(id = 9, labels = listOf("Other"))
        assertNull(chatRecipient(base.copy(elements = base.elements + second), window, "River"))
        val onlyBody = title.copy(bounds = Box(300, 400, 700, 490))
        assertNull(chatRecipient(base.copy(elements = listOf(onlyBody, messages, field, send)), window, "River"))
        for (generic in listOf("WeChat", "微信", "Chats", "聊天", "我", "Search", "返回")) {
            val page = base.copy(elements = listOf(title.copy(labels = listOf(generic)), messages, field, send))
            assertNull(generic, chatRecipient(page, window, generic))
        }
        val back = Element(10, listOf("返回"), Box(10, 80, 110, 170), clickable = true)
        val more = Element(11, listOf("聊天信息"), Box(890, 80, 990, 170), clickable = true)
        assertEquals("River", chatRecipient(base.copy(elements = base.elements + back + more), window, "River"))
    }

    @Test fun sendMustBeAUniqueEnabledControlBesideTheComposer() {
        assertNull(chatSendButton(base.copy(elements = listOf(title, field, send.copy(enabled = false))), window))
        assertNull(chatSendButton(base.copy(elements = listOf(title, field, send.copy(clickable = false))), window))
        for (label in listOf("Send to River", "发送给朋友", "发送文件", "Send file", "Send message")) {
            assertNull(label, chatSendButton(base.copy(elements = listOf(title, field, send.copy(labels = listOf(label)))), window))
        }
        val mixed = send.copy(labels = listOf("Send", "Send to someone else"))
        assertNull(chatSendButton(base.copy(elements = listOf(title, field, mixed)), window))
        val modal = send.copy(bounds = Box(790, 1100, 960, 1240))
        assertNull(chatSendButton(base.copy(elements = listOf(title, field, modal)), window))
        val left = send.copy(bounds = Box(0, 1700, 75, 1840))
        assertNull(chatSendButton(base.copy(elements = listOf(title, field, left)), window))
        assertNull(chatSendButton(base.copy(elements = base.elements + send.copy(id = 8)), window))
        assertNull(chatSendButton(base.copy(elements = base.elements + send.copy(id = 3)), window))
        assertEquals(send.copy(labels = listOf("发送", "Send")), chatSendButton(
            base.copy(elements = listOf(title, field, send.copy(labels = listOf("发送", "Send")))), window))
    }
}
