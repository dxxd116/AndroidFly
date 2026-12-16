package dev.androidfly.engine

/** A deliberately small language for commands that can be resolved against visible labels. */
object LocalPlanner {
    private const val CHINESE_TAP_VERB = """(?:点击|点按|轻点|按下|点[ \t]*一[ \t]*下)"""
    private val chineseTapBoundary = Regex("""(?:(?:再|并)[ \t]*(?:请[ \t]*)?)?$CHINESE_TAP_VERB""")
    private val separator = Regex(
        """(?i)(?<![\p{L}\p{N}_])(?:and\s+then|after\s+that|and|then)(?![\p{L}\p{N}_])|然后|接着|并且|之后|(?:再|并)(?=请?(?:打开|启动|点击|点按|轻点|输入|键入|搜索|滚动|向|等待|等到|返回|回到|提交|回车|指出|在|重启|删除|发送|购买|付款|卸载))|[,，、;；\n\r!?。！？]|\.(?![\p{L}\p{N}_])""",
    )
    private val terminalPunctuation = ".!?。！？"
    private val friendlyFailure =
        "I couldn't understand every step. Try ‘open Settings’ or ‘tap Display’. " +
            "Put text or labels containing separators in quotes."

    fun parse(input: String): Plan {
        if (input.length > MAX_INSTRUCTION_LENGTH) {
            return Plan.Unsupported("That instruction is too long. Please use a shorter command.")
        }
        val text = input.trim()
        if (text.isEmpty()) return Plan.Unsupported("Enter a command to get started.")

        val unquoted = unquotedCharacters(text)
            ?: return Plan.Unsupported("A quotation mark is missing. Please close the quoted text.")
        val clauses = splitCommands(text, unquoted)
            ?: return Plan.Unsupported(friendlyFailure)
        val steps = mutableListOf<Step>()
        for (clause in clauses) {
            when (val result = parseCommand(clause, hasPreviousStep = steps.isNotEmpty())) {
                is Plan.Unsupported -> return result
                is Plan.Commands -> {
                    steps.addAll(result.steps)
                    if (steps.size > MAX_STEPS) {
                        return Plan.Unsupported("Please use at most $MAX_STEPS actions at a time.")
                    }
                }
            }
        }
        return Plan.Commands(steps)
    }

    // Marks text outside matching quotes, including typographic and Chinese quotation marks.
    private fun unquotedCharacters(text: String): BooleanArray? {
        val outside = BooleanArray(text.length)
        var closing: Char? = null
        var index = 0
        while (index < text.length) {
            val char = text[index]
            val apostropheInWord = (char == '\'' || char == '’') &&
                index > 0 && index + 1 < text.length &&
                text[index - 1].isLetterOrDigit() && text[index + 1].isLetterOrDigit()
            if (closing != null) {
                if (char == '\\' && index + 1 < text.length &&
                    (text[index + 1] == closing || text[index + 1] == '\\')
                ) {
                    index += 2
                    continue
                }
                if (char == closing && !apostropheInWord) closing = null
            } else {
                closing = when {
                    apostropheInWord -> null
                    char == '"' -> '"'
                    char == '\'' -> '\''
                    char == '“' -> '”'
                    char == '‘' -> '’'
                    char == '「' -> '」'
                    char == '『' -> '』'
                    else -> null
                }
                outside[index] = closing == null
            }
            index++
        }
        return if (closing == null) outside else null
    }

    private fun splitCommands(text: String, unquoted: BooleanArray): List<String>? {
        var terminalStart = text.length
        while (terminalStart > 0 && text[terminalStart - 1] in terminalPunctuation &&
            unquoted[terminalStart - 1]
        ) {
            terminalStart--
        }
        val clauses = mutableListOf<String>()
        var start = 0
        for (match in separator.findAll(text)) {
            if (match.range.first >= terminalStart || match.range.any { !unquoted[it] }) continue
            val clause = text.substring(start, match.range.first).trim()
            if (clause.isNotEmpty()) {
                clauses.add(clause)
            } else if (clauses.isEmpty()) {
                return null
            }
            start = match.range.last + 1
        }
        val last = text.substring(start).trim()
        if (last.isEmpty()) return null
        clauses.add(last)
        return clauses
    }

    private fun parseCommand(raw: String, hasPreviousStep: Boolean): Plan {
        var command = raw.trim()
        command = command.replaceFirst(Regex("(?i)^(?:please|could you|can you)\\s+"), "")
        command = command.replaceFirst(Regex("^(?:请帮我|请|帮我)\\s*"), "").trim()
        if (hasPreviousStep) {
            command = command.replaceFirst(
                Regex("""^(?:再|并)[ \t]*(?:请[ \t]*)?(?=$CHINESE_TAP_VERB)"""), "",
            )
        }
        val spoken = command.trimEnd(*terminalPunctuation.toCharArray()).trimEnd()

        when (spoken.lowercase()) {
            "back", "go back", "press back", "返回", "后退", "按返回" -> return commands(Step.Back)
            "home", "go home", "go to home", "go to the home screen", "home screen",
            "press home", "返回主屏幕", "回到主屏幕", "返回桌面", "回到桌面" -> return commands(Step.Home)
            "submit", "press enter", "hit enter", "press return", "enter", "提交", "回车", "按回车" ->
                return commands(Step.Submit)
        }

        val scroll = Regex("(?i)^scroll\\s+(up|down|left|right)$").matchEntire(spoken)
        if (scroll != null) {
            return commands(Step.Scroll(Direction.valueOf(scroll.groupValues[1].uppercase())))
        }
        val chineseScroll = Regex("^(?:向|往)?([上下左右])(?:方)?滚动$|^滚动(?:向)?([上下左右])$")
            .matchEntire(spoken)
        if (chineseScroll != null) {
            val direction = chineseScroll.groupValues[1].ifEmpty { chineseScroll.groupValues[2] }
            return commands(Step.Scroll(when (direction) {
                "上" -> Direction.UP
                "下" -> Direction.DOWN
                "左" -> Direction.LEFT
                else -> Direction.RIGHT
            }))
        }

        // A scoped Chinese phrase names the app or field before its action.
        if (command.startsWith("在")) {
            val outside = unquotedCharacters(command)!!
            val action = Regex("搜索|输入|键入").findAll(command, 1).firstOrNull {
                it.range.all { position -> outside[position] } &&
                    command.substring(1, it.range.first).isNotBlank() &&
                    command.getOrNull(it.range.last + 1) != '框'
            }
            if (action != null) {
                val target = command.substring(1, action.range.first).trim().removeSuffix("上")
                    .removeSuffix("里").removeSuffix("中").trim()
                val value = command.substring(action.range.last + 1).trim()
                if (action.value == "搜索") {
                    val app = target(target, "app") ?: return Plan.Unsupported(friendlyFailure)
                    val query = searchQuery(value) ?: return Plan.Unsupported(friendlyFailure)
                    return commands(Step.Open(app), Step.Search(query))
                }
                val field = target(target, "field") ?: return Plan.Unsupported(friendlyFailure)
                val typed = argument(value) ?: return Plan.Unsupported(friendlyFailure)
                return commands(Step.Type(typed, field))
            }
        }

        val open = Regex("(?i)^(?:open|launch)\\s+(.+)$|^(?:打开|启动)(.+)$").matchEntire(command)
        if (open != null) {
            val chineseTarget = open.groupValues[2]
            if (chineseTarget.isNotEmpty()) {
                // An unquoted tap verb can separate one app and one label without a pause.
                // Quote a name containing that verb; multiple possible boundaries are ambiguous.
                val outside = unquotedCharacters(chineseTarget)!!
                val boundaries = chineseTapBoundary.findAll(chineseTarget).filter {
                    it.range.all { position -> outside[position] } &&
                        chineseTarget.substring(0, it.range.first).isNotBlank()
                }.toList()
                if (boundaries.size > 1) return Plan.Unsupported(friendlyFailure)
                val boundary = boundaries.singleOrNull()
                if (boundary != null) {
                    val app = target(chineseTarget.substring(0, boundary.range.first), "app")
                        ?: return Plan.Unsupported(friendlyFailure)
                    val label = target(chineseTarget.substring(boundary.range.last + 1), "label")
                        ?: return Plan.Unsupported(friendlyFailure)
                    return commands(Step.Open(app), Step.Tap(label))
                }
            }
            val app = target(open.groupValues[1].ifEmpty { open.groupValues[2] }, "app")
                ?: return Plan.Unsupported(friendlyFailure)
            return commands(Step.Open(app))
        }
        val tap = Regex("(?i)^(?:tap|click|press)(?:\\s+on)?\\s+(.+)$|^$CHINESE_TAP_VERB(.+)$")
            .matchEntire(command)
        if (tap != null) {
            val label = target(tap.groupValues[1].ifEmpty { tap.groupValues[2] }, "label")
                ?: return Plan.Unsupported(friendlyFailure)
            return commands(Step.Tap(label))
        }

        val type = Regex("(?i)^(?:type|enter|write|input)\\s+(.+)$|^(?:输入|键入)(.+)$")
            .matchEntire(command)
        if (type != null) {
            val payload = type.groupValues[1].ifEmpty { type.groupValues[2] }.trim()
            val outside = unquotedCharacters(payload)!!
            val fieldSeparator = Regex("(?i)\\s+(into|in)\\s+").findAll(payload)
                .filter { it.range.all { position -> outside[position] } }.toList()
            if (fieldSeparator.size > 1) return Plan.Unsupported(friendlyFailure)
            if (fieldSeparator.isNotEmpty()) {
                val match = fieldSeparator.single()
                val destination = payload.substring(match.range.last + 1)
                if (match.groupValues[1].equals("in", ignoreCase = true) &&
                    !destination.trim().matches(Regex("(?i).+\\b(?:field|box)\\s*[.!?。！？]*$"))
                ) {
                    return Plan.Unsupported("For a named field, say ‘type … into …’. Put literal text containing ‘in’ in quotes.")
                }
                val value = argument(payload.substring(0, match.range.first))
                    ?: return Plan.Unsupported(friendlyFailure)
                val field = target(destination, "field") ?: return Plan.Unsupported(friendlyFailure)
                return commands(Step.Type(value, field))
            }
            val chineseDestination = Regex("到(?=.+(?:输入框|文本框|字段|栏)[.!?。！？]*$)")
                .findAll(payload).lastOrNull { outside[it.range.first] }
            if (chineseDestination != null) {
                val value = argument(payload.substring(0, chineseDestination.range.first))
                    ?: return Plan.Unsupported(friendlyFailure)
                val field = target(payload.substring(chineseDestination.range.last + 1), "field")
                    ?: return Plan.Unsupported(friendlyFailure)
                return commands(Step.Type(value, field))
            }
            val value = argument(payload) ?: return Plan.Unsupported(friendlyFailure)
            return commands(Step.Type(value))
        }

        val search = Regex("(?i)^search(?:\\s+for)?\\s+(.+)$|^搜索(.+)$").matchEntire(command)
        if (search != null) {
            val payload = search.groupValues[1].ifEmpty { search.groupValues[2] }.trim()
            val outside = unquotedCharacters(payload)!!
            val appSeparator = Regex("(?i)\\s+(?:in|on)\\s+").findAll(payload)
                .filter { it.range.all { position -> outside[position] } }.toList()
            if (appSeparator.size > 1) return Plan.Unsupported(friendlyFailure)
            if (appSeparator.isNotEmpty()) {
                val match = appSeparator.single()
                val destination = payload.substring(match.range.last + 1).trim()
                val plainDestination = destination.trimEnd(*terminalPunctuation.toCharArray()).trimEnd()
                val explicitApp = plainDestination.equals("YouTube", ignoreCase = true) ||
                    plainDestination.matches(Regex("(?i)(?:the\\s+)?.+\\s+app")) ||
                    plainDestination.firstOrNull() in listOf('"', '\'', '“', '‘', '「', '『')
                if (!explicitApp) {
                    return Plan.Unsupported(
                        "To search inside an app, say ‘in the Maps app’, or quote the app name. " +
                            "Quote a search phrase containing ‘in’ or ‘on’.",
                    )
                }
                val query = argument(payload.substring(0, match.range.first))
                    ?: return Plan.Unsupported(friendlyFailure)
                val app = target(destination, "app") ?: return Plan.Unsupported(friendlyFailure)
                return commands(Step.Open(app), Step.Search(query))
            }
            val query = searchQuery(payload) ?: return Plan.Unsupported(friendlyFailure)
            return commands(Step.Search(query))
        }

        val point = Regex("(?i)^(?:point(?:\\s+(?:to|at|out))?|show me where(?:\\s+is)?|where is)\\s+(.+)$")
            .matchEntire(spoken)
        if (point != null) {
            val label = target(point.groupValues[1].replace(Regex("(?i)\\s+is$"), ""), "label")
                ?: return Plan.Unsupported(friendlyFailure)
            return commands(Step.Point(label))
        }
        val chinesePoint = Regex("^(?:告诉我|显示|指出)?(.+?)(?:在哪里|在哪儿|在哪|是哪里)$|^(?:指出|指给我看)(.+)$")
            .matchEntire(spoken)
        if (chinesePoint != null) {
            val label = target(chinesePoint.groupValues[1].ifEmpty { chinesePoint.groupValues[2] }, "label")
                ?: return Plan.Unsupported(friendlyFailure)
            return commands(Step.Point(label))
        }

        val wait = Regex("(?i)^wait\\s+(?:for|until)\\s+(.+)$|^(?:等待|等到)(.+)$").matchEntire(spoken)
        if (wait != null) {
            val rawLabel = wait.groupValues[1].ifEmpty { wait.groupValues[2] }
                .replace(Regex("(?i)\\s+(?:to appear|appears)$"), "").removeSuffix("出现").trim()
            if (rawLabel.matches(Regex("(?i)(?:\\d+|one|two|three|four|five)\\s*(?:seconds?|minutes?|秒|分钟)"))) {
                return Plan.Unsupported("Waiting is supported for a visible label, not a duration.")
            }
            val label = target(rawLabel, "label") ?: return Plan.Unsupported(friendlyFailure)
            return commands(Step.WaitFor(label))
        }
        return Plan.Unsupported(friendlyFailure)
    }

    private fun searchQuery(raw: String): String? =
        argument(raw.trimEnd().trimEnd(*terminalPunctuation.toCharArray()).trimEnd())

    /** Removes grammatical wrappers, while quoted labels remain literal. */
    private fun target(raw: String, kind: String): String? {
        var value = raw.trim().trimEnd(*terminalPunctuation.toCharArray()).trimEnd()
        value = value.replaceFirst(Regex("(?i)^the\\s+"), "")
        value = when (kind) {
            "app" -> value.replace(Regex("(?i)\\s+app$"), "")
            "field" -> value.replace(Regex("(?i)\\s+(?:text\\s+)?(?:field|box)$|(?:输入框|文本框|字段|栏)$"), "")
            else -> value.replace(Regex("(?i)\\s+(?:button|link|tab)$"), "")
        }.trim()
        return argument(value)?.takeIf { it.isNotBlank() }
    }

    /** A whole quoted argument is decoded; other text keeps its original case and spelling. */
    private fun argument(raw: String): String? {
        var value = raw.trim()
        if (value.isEmpty()) return null
        val closing = when (value.first()) {
            '"' -> '"'
            '\'' -> '\''
            '“' -> '”'
            '‘' -> '’'
            '「' -> '」'
            '『' -> '』'
            else -> null
        }
        if (closing != null) {
            value = value.trimEnd(*terminalPunctuation.toCharArray()).trimEnd()
            val outside = unquotedCharacters(value) ?: return null
            if (value.length < 2 || value.last() != closing || outside.any { it }) return null
            val decoded = StringBuilder()
            var index = 1
            while (index < value.lastIndex) {
                if (value[index] == '\\' && index + 1 < value.lastIndex &&
                    (value[index + 1] == closing || value[index + 1] == '\\')
                ) {
                    index++
                } else if (value[index] == closing && !(closing in listOf('\'', '’') &&
                        value[index - 1].isLetterOrDigit() && value[index + 1].isLetterOrDigit())
                ) {
                    return null
                }
                decoded.append(value[index++])
            }
            return decoded.toString().takeIf { it.isNotEmpty() }
        }
        return value
    }

    private fun commands(vararg steps: Step): Plan = Plan.Commands(steps.toList())
}
