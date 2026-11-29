package org.medianexus.music.ui.parts

import android.view.View
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalView
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.onAutofillText
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onImeAction
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.requestFocus
import androidx.compose.ui.semantics.setText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.medianexus.music.R
import org.medianexus.music.core.Core
import org.medianexus.music.ui.theme.Theme

/**
 * A text box. The text lives in `state`, which the screen holds; a long entry scrolls inside
 * the box and never pushes the layout wider.
 */
@Composable
fun Field(
    state: TextFieldState,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    /** Hides what's typed, as a password. */
    secret: Boolean = false,
    /** Shown as typed, but never copied or cut out of the field (a one-time code): the secure
     *  field's clipboard rules, with what is typed left visible. Paste still works. */
    uncopyable: Boolean = false,
    apiKey: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    /** What the keyboard's action key does; by default it moves on, or closes the keyboard. */
    onKeyboardAction: KeyboardActionHandler? = null,
    /** What it holds, for autofill. */
    contentType: ContentType? = null,
    enabled: Boolean = true,
) {
    val colors = Theme.colors
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val edge by animateColorAsState(if (focused) colors.accentBright else colors.line, tween(120), label = "field")
    val shape = RoundedCornerShape(8.dp)
    val style = Theme.type.body.copy(color = colors.text, fontSize = 15.sp)
    val frame = Modifier.fillMaxWidth().heightIn(min = Theme.dimens.touch)
        .background(colors.raised, shape).border(1.dp, edge, shape)
    val input = TextFieldDecorator { inner ->
        Box(contentAlignment = Alignment.CenterStart) {
            if (state.text.isEmpty() && placeholder.isNotEmpty()) {
                BasicText(placeholder, style = style.copy(color = colors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            inner()
        }
    }
    val described = modifier.semantics {
        contentDescription = label
        if (contentType != null) this.contentType = contentType
    }
    if (secret || uncopyable) {
        // Compose's secure field hides the characters on screen but gives accessibility
        // services the password itself (anything reading the screen saw it in full). A
        // password field of the system's gives them only dots. So the field's own semantics
        // are replaced by a password's: dots, its name, and the actions TalkBack and autofill
        // use to focus it, type into it and fill it in.
        val focus = remember { FocusRequester() }
        val dots = remember(state.text.length) { AnnotatedString("•".repeat(state.text.length)) }
        // (A code shown as typed: its semantics are the field's own text, still with no copy.)
        var revealed by remember(state) { mutableStateOf(false) }
        val view = LocalView.current
        val activity = LocalActivity.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val activityWindow = activity?.window
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window
        val secure = remember(view, activityWindow, dialogWindow) {
            SecureFieldWindow(view, listOfNotNull(activityWindow, dialogWindow).distinct())
        }
        val blank = state.text.isEmpty()
        fun hide() {
            revealed = false
            secure.hide()
        }
        LaunchedEffect(focused, enabled, blank) {
            if (!focused || !enabled || blank) hide()
        }
        DisposableEffect(secure, view, activity, lifecycleOwner) {
            val lifecycles = listOfNotNull(lifecycleOwner.lifecycle, (activity as? LifecycleOwner)?.lifecycle).distinct()
            val stop = observeFieldBackground(view, lifecycles, ::hide)
            onDispose {
                stop()
                hide()
            }
        }
        Row(modifier.then(frame), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.weight(1f).padding(start = 14.dp, end = if (secret) 0.dp else 14.dp, top = 12.dp, bottom = 12.dp)
                    .clearAndSetSemantics {
                        contentDescription = label
                        if (secret) password()
                        editableText = if (secret) dots else AnnotatedString(state.text.toString())
                        this.focused = focused
                        if (contentType != null) this.contentType = contentType
                        if (enabled) {
                            onClick { focus.requestFocus(); true }
                            requestFocus { focus.requestFocus(); true }
                            setText { text -> state.setTextAndPlaceCursorAtEnd(text.text); true }
                            if (contentType != null) onAutofillText { text -> state.setTextAndPlaceCursorAtEnd(text.text); true }
                            onImeAction(keyboardOptions.imeAction) { onKeyboardAction?.onKeyboardAction {}; true }
                        } else {
                            disabled()
                        }
                    },
            ) {
                BasicSecureTextField(
                    state = state,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    textObfuscationMode = if (uncopyable || revealed && focused && enabled) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                    enabled = enabled,
                    textStyle = style,
                    keyboardOptions = if (secret) keyboardOptions.copy(keyboardType = KeyboardType.Password, autoCorrectEnabled = false) else keyboardOptions,
                    onKeyboardAction = onKeyboardAction,
                    interactionSource = source,
                    cursorBrush = SolidColor(colors.accentBright),
                    decorator = input,
                )
            }
            if (secret) {
                val action = remember(revealed, apiKey) {
                    Core.nexusForm(buildJsonObject {
                        put("kind", "visibility")
                        put("visible", revealed)
                        put("api_key", apiKey)
                    }).getValue("words").let { (it as JsonPrimitive).content }
                }
                IconButton(
                    if (revealed) R.drawable.ic_eye_off else R.drawable.ic_eye,
                    action,
                    onClick = {
                        if (revealed || !focused || !view.hasWindowFocus()) hide() else revealed = secure.show()
                    },
                    enabled = enabled && !blank,
                )
            }
        }
    } else {
        BasicTextField(
            state = state,
            modifier = described,
            enabled = enabled,
            textStyle = style,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = onKeyboardAction,
            lineLimits = TextFieldLineLimits.SingleLine,
            interactionSource = source,
            cursorBrush = SolidColor(colors.accentBright),
            decorator = TextFieldDecorator { inner ->
                Box(frame.padding(horizontal = 14.dp, vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                    with(input) { Decoration(inner) }
                }
            },
        )
    }
}

/** The verdict and submit decision come from the same comparison. */
internal data class Confirmation(val words: String, val canSubmit: Boolean)

@Composable
internal fun passwordConfirmation(password: TextFieldState, again: TextFieldState): Confirmation {
    return remember(password.text, again.text) {
        val verdict = Core.nexusForm(buildJsonObject {
            put("kind", "confirmation")
            put("password", password.text.toString())
            put("again", again.text.toString())
        })
        Confirmation(
            (verdict.getValue("words") as JsonPrimitive).content,
            (verdict["can_submit"] as? JsonPrimitive)?.booleanOrNull == true,
        )
    }
}

@Composable
internal fun PasswordMatch(confirmation: Confirmation) {
    if (confirmation.words.isNotEmpty()) {
        BasicText(
            confirmation.words,
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = Theme.type.rowDetail.copy(color = if (confirmation.canSubmit) Theme.colors.muted else Theme.colors.danger),
        )
    }
}

/** Recents can take window focus before the activity or navigation lifecycle moves. */
internal fun observeFieldBackground(view: View, lifecycles: List<Lifecycle>, hide: () -> Unit): () -> Unit {
    val lifecycleEvents = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) hide()
    }
    lifecycles.forEach { it.addObserver(lifecycleEvents) }
    val tree = view.viewTreeObserver
    val focusEvents = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused) hide()
    }
    tree.addOnWindowFocusChangeListener(focusEvents)
    return {
        if (tree.isAlive) tree.removeOnWindowFocusChangeListener(focusEvents)
        lifecycles.forEach { it.removeObserver(lifecycleEvents) }
    }
}

/** A reveal holds each enclosing window secure until the masked field has drawn again. */
internal class SecureFieldWindow(private val view: View, private val windows: List<Window>) {
    private var showing = false

    fun show(): Boolean {
        if (windows.isEmpty()) return false
        if (!showing) {
            showing = true
            for (window in windows) {
                val hold = held.getOrPut(window) {
                    Hold(window.attributes.flags and FLAG_SECURE == 0).also { window.addFlags(FLAG_SECURE) }
                }
                hold.count++
            }
        }
        return true
    }

    fun hide() {
        if (!showing) return
        showing = false
        // Post on the activity decor, which remains attached when a dialog is dismissed.
        val decor = windows.firstOrNull()?.decorView ?: view
        decor.postOnAnimation {
            decor.postOnAnimation {
                for (window in windows) {
                    val hold = held.getValue(window)
                    if (--hold.count == 0) {
                        if (hold.clear) window.clearFlags(FLAG_SECURE)
                        held.remove(window)
                    }
                }
            }
        }
    }

    private class Hold(val clear: Boolean, var count: Int = 0)

    private companion object {
        // All field events and window changes are on the main thread.
        val held = java.util.WeakHashMap<Window, Hold>()
    }
}

internal fun signInWords(working: Boolean, waitSeconds: Long) = Core.nexusForm(buildJsonObject {
    put("kind", "sign_in")
    put("working", working)
    put("wait_s", waitSeconds)
})

internal fun retryButtonWords(waitSeconds: Long): String =
    (signInWords(false, waitSeconds).getValue("words") as JsonPrimitive).content

internal fun retryRemaining(until: Long): Long =
    ((until - android.os.SystemClock.elapsedRealtime() + 999) / 1_000).coerceAtLeast(0L)

@Composable
internal fun retryCountdown(until: Long): Long {
    var seconds by remember(until) { mutableLongStateOf(retryRemaining(until)) }
    LaunchedEffect(until) {
        while (seconds > 0L) {
            kotlinx.coroutines.delay(250L)
            seconds = retryRemaining(until)
        }
    }
    return seconds
}
