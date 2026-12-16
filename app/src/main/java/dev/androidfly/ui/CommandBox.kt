package dev.androidfly.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.androidfly.Preferences
import dev.androidfly.engine.MAX_INSTRUCTION_LENGTH
import dev.androidfly.engine.realtime.Provider
import kotlin.math.abs
import kotlin.math.sin

@Composable
internal fun Hero() {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 22.dp)) {
        val narrow = maxWidth < 320.dp
        Box(Modifier.align(Alignment.CenterEnd).width(if (narrow) 82.dp else 128.dp).height(102.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                drawCircle(
                    Brush.radialGradient(listOf(colors.primary.copy(alpha = .13f), Color.Transparent),
                        center = Offset(.63f * w, .48f * h), radius = .61f * w),
                    radius = .64f * w, center = Offset(.63f * w, .48f * h),
                )
                val trail = Path().apply {
                    moveTo(.05f * w, .82f * h)
                    cubicTo(.41f * w, 1.05f * h, .61f * w, .56f * h, .36f * w, .56f * h)
                    cubicTo(.18f * w, .56f * h, .27f * w, 1.03f * h, .70f * w, .4f * h)
                }
                drawPath(trail, colors.primary.copy(.6f), style = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 5.dp.toPx()))))
                drawCircle(Color(0xFF77C9BD), 3.dp.toPx(), Offset(.29f * w, .21f * h))
                drawCircle(Color(0xFF92A7FF), 2.dp.toPx(), Offset(.9f * w, .8f * h))
            }
            Plane(Modifier.align(Alignment.TopEnd).padding(top = 7.dp, end = 6.dp).size(if (narrow) 46.dp else 65.dp).rotate(5f))
        }
        Text("What can I do\nfor you?", fontSize = if (narrow) 28.sp else 34.sp, fontWeight = FontWeight.Bold, lineHeight = 39.sp,
            letterSpacing = (-1.3).sp, color = colors.onBackground, modifier = Modifier.align(Alignment.CenterStart))
    }
}

@Composable
internal fun CommandBox(
    editor: Composer,
    prefs: Preferences,
    compact: Boolean,
    replying: Boolean,
    onMode: (Provider?) -> Unit,
    onProvider: () -> Unit,
    onMic: () -> Unit,
    onRun: () -> Unit,
    close: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(26.dp)
    val active = editor.mic != Mic.IDLE
    var focused by remember { mutableStateOf(false) }
    var modes by remember { mutableStateOf(false) }
    val border = if (focused || active) colors.primary else colors.outlineVariant
    val placeholder = when {
        replying -> "Type your reply…"
        editor.realtime -> "Describe what you’d like to do…"
        else -> "Type a command or tap the mic…"
    }
    Column(
        Modifier.fillMaxWidth().shadow(15.dp, shape, ambientColor = primary.copy(.16f), spotColor = primary.copy(.14f))
            .background(colors.surface, shape).border(if (focused || active) 1.5.dp else 1.dp, border, shape)
            .padding(horizontal = 17.dp, vertical = 15.dp),
    ) {
        if (compact) Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderBrand(Modifier.weight(1f), compact = true)
            IconButton(onClick = close) { Icon(Icons.Rounded.Close, "Close") }
        }
        if (active) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 88.dp).padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(15.dp),
            ) {
                if (editor.mic == Mic.LISTENING) Wave(editor.level)
                else CircularProgressIndicator(Modifier.size(25.dp), strokeWidth = 3.dp)
                Text(
                    when (editor.mic) {
                        Mic.LISTENING -> editor.partial.ifBlank { "Listening…" }
                        Mic.FINISHING -> "Getting your transcript…"
                        else -> if (editor.realtime) "Connecting to ${prefs.active.label}…" else "Starting microphone…"
                    }, fontSize = 18.sp, lineHeight = 23.sp, maxLines = 4, overflow = TextOverflow.Ellipsis,
                    color = colors.onSurface,
                )
            }
        } else {
            Row(Modifier.padding(top = 4.dp, start = 3.dp).heightIn(min = 84.dp)) {
                BasicTextField(
                    value = editor.text,
                    onValueChange = {
                        if (it.length <= MAX_INSTRUCTION_LENGTH) {
                            editor.text = it
                            editor.error = null
                        } else editor.error = "Use at most $MAX_INSTRUCTION_LENGTH characters."
                    },
                    textStyle = TextStyle(fontSize = 18.sp, lineHeight = 25.sp, color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary), minLines = 3, maxLines = 7,
                    keyboardActions = KeyboardActions(onSend = { onRun() }),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    modifier = Modifier.weight(1f).onFocusChanged { focused = it.isFocused }.testTag("instruction"),
                    decorationBox = { field ->
                        if (editor.text.isEmpty()) Text(placeholder, color = colors.onSurfaceVariant, fontSize = 17.sp, lineHeight = 24.sp)
                        field()
                    },
                )
                if (editor.text.isNotEmpty()) IconButton(
                    modifier = Modifier.size(31.dp), onClick = { editor.text = ""; editor.error = null },
                ) { Icon(Icons.Rounded.Cancel, "Clear instruction", Modifier.size(18.dp), tint = colors.outline) }
            }
        }
        editor.error?.let {
            Text(it, Modifier.padding(bottom = 12.dp, start = 2.dp), color = colors.error, fontSize = 13.sp, lineHeight = 18.sp)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (active) {
                TextButton(onClick = editor::cancelVoice) { Text("Cancel") }
                Spacer(Modifier.weight(1f))
                if (editor.mic == Mic.LISTENING) Button(onClick = onMic) {
                    Icon(Icons.Rounded.Stop, null, Modifier.size(19.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Finish")
                }
            } else {
                Box(Modifier.weight(1f)) {
                    Row(
                        Modifier.clip(CircleShape).background(colors.surfaceVariant).clickable(enabled = !replying) { modes = true }
                            .height(42.dp).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (editor.realtime) Icons.Rounded.GraphicEq else Icons.Rounded.PhoneAndroid, null,
                            Modifier.size(17.dp), tint = if (editor.realtime) colors.primary else colors.onSurfaceVariant)
                        Spacer(Modifier.width(6.dp))
                        Text(when {
                            !editor.realtime -> "Local"
                            prefs.selected == Provider.OPENAI -> "OpenAI"
                            else -> "Custom"
                        }, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                            color = colors.onSurface, maxLines = 1, modifier = Modifier.weight(1f, false))
                        if (!replying) Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                    }
                    DropdownMenu(expanded = modes, onDismissRequest = { modes = false }) {
                        DropdownMenuItem(
                            text = { Text("Local commands") },
                            leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, null) },
                            trailingIcon = { if (!editor.realtime) Icon(Icons.Rounded.Check, null) },
                            onClick = { modes = false; onMode(null) },
                        )
                        listOf(prefs.openAi, prefs.custom).forEach { profile ->
                            DropdownMenuItem(
                                text = { Text(profile.label) },
                                leadingIcon = { Icon(Icons.Rounded.GraphicEq, null) },
                                trailingIcon = {
                                    if (editor.realtime && profile.provider == prefs.selected) Icon(Icons.Rounded.Check, null)
                                },
                                onClick = { modes = false; onMode(profile.provider) },
                            )
                        }
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text("Provider settings") },
                            leadingIcon = { Icon(Icons.Rounded.Tune, null) },
                            onClick = { modes = false; onProvider() })
                    }
                }
                Spacer(Modifier.width(5.dp))
                FilledTonalIconButton(
                    onClick = onMic,
                    modifier = Modifier.size(48.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = colors.primaryContainer, contentColor = colors.primary,
                    ),
                ) { Icon(Icons.Rounded.Mic, "Speak", Modifier.size(24.dp)) }
                Spacer(Modifier.width(9.dp))
                Button(
                    onClick = onRun, enabled = editor.text.isNotBlank(),
                    contentPadding = PaddingValues(horizontal = 17.dp),
                    modifier = Modifier.height(48.dp),
                    colors = ButtonDefaults.buttonColors(
                        disabledContainerColor = colors.primary.copy(alpha = .42f),
                        disabledContentColor = colors.onPrimary,
                    ),
                ) {
                    Text(if (replying) "Reply" else "Run", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.width(6.dp))
                    Icon(Icons.Rounded.ArrowUpward, null, Modifier.size(19.dp))
                }
            }
        }
    }
}

@Composable
private fun Wave(level: Float) {
    val transition = rememberInfiniteTransition(label = "Listening")
    val tick by transition.animateFloat(0f, 6.283f, infiniteRepeatable(tween(850, easing = LinearEasing)), "Wave")
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(49.dp, 42.dp)) {
        for (index in 0..6) {
            val x = (index + .5f) * size.width / 7
            val h = size.height * (.13f + .26f * abs(sin(tick + index * .88f)) + .55f * level)
            drawLine(color, Offset(x, (size.height - h) / 2), Offset(x, (size.height + h) / 2), 3.5.dp.toPx(), StrokeCap.Round)
        }
    }
}
