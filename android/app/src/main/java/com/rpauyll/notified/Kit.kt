package com.rpauyll.notified

import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

// The family kit (Hub design language): neutrals are shared by every app, the accent (indigo) is Notified's own.

data class Pal(
    val app: Color, val surface: Color, val fg: Color, val muted: Color, val line: Color,
    val accent: Color, val accentSoft: Color, val accentFg: Color,
    val success: Color, val warning: Color, val danger: Color,
)

val LightPal = Pal(
    Color(0xFFF5F6F8), Color(0xFFFFFFFF), Color(0xFF16181D), Color(0xFF6B7079), Color(0xFFE5E7EB),
    Color(0xFF4338CA), Color(0xFFE6E5FB), Color(0xFFFFFFFF), Color(0xFF15803D), Color(0xFFB45309), Color(0xFFC93C3C),
)
val DarkPal = Pal(
    Color(0xFF0F1013), Color(0xFF1A1C21), Color(0xFFF2F3F5), Color(0xFF8D929B), Color(0xFF262931),
    Color(0xFFA5A0FF), Color(0xFF232048), Color(0xFF100C33), Color(0xFF5FD38A), Color(0xFFF2B54A), Color(0xFFF07272),
)
val INK = Color(0xFF16181D)
val SWATCHES = listOf(0xFFF2B705, 0xFFF28C6B, 0xFFE86A92, 0xFF9B8CF2, 0xFF4AA8F0, 0xFF3CC4A0, 0xFF8DB580, 0xFFB8A07A).map { Color(it) }

val LocalPal = staticCompositionLocalOf { LightPal }
val LocalCalm = staticCompositionLocalOf { false }
val LocalT = staticCompositionLocalOf { T("en", null) }

@OptIn(ExperimentalTextApi::class)
private fun rubik(w: Int) = Font(R.font.rubik, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
val Rubik = FontFamily(rubik(400), rubik(500), rubik(600), rubik(700))

@Suppress("DEPRECATION")
private val NoPad = PlatformTextStyle(includeFontPadding = false)

@Composable
fun Tx(
    text: String, size: Int = 16, weight: Int = 400, color: Color = LocalPal.current.fg, modifier: Modifier = Modifier,
    align: TextAlign? = null, maxLines: Int = Int.MAX_VALUE, tnum: Boolean = false, lh: Float = 1.35f,
    /** For words that come from the server: they run in their own direction, whatever the app's language. */
    own: Boolean = false,
) = Text(
    text, modifier, color = color, textAlign = align, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
    style = TextStyle(
        fontFamily = Rubik, fontSize = size.sp, fontWeight = FontWeight(weight), lineHeight = (size * lh).sp,
        fontFeatureSettings = if (tnum) "tnum" else null, platformStyle = NoPad, textDirection = if (own) TextDirection.Content else TextDirection.Unspecified,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    ),
)

@Composable
fun rememberBuzz(): () -> Unit {
    val v = LocalView.current
    return remember(v) { { v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK); Unit } }
}

/** Tap feedback: a soft shrink instead of a ripple. */
fun Modifier.press(enabled: Boolean = true, onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val calm = LocalCalm.current
    val sc by animateFloatAsState(if (down && !calm) 0.96f else 1f, spring(0.6f, 800f), label = "press")
    graphicsLayer { scaleX = sc; scaleY = sc }.clickable(src, null, enabled = enabled, role = Role.Button, onClick = onClick)
}

@Composable
fun Card(modifier: Modifier = Modifier, radius: Dp = 24.dp, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(radius)).background(LocalPal.current.surface), content = content)

@Composable
fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(LocalPal.current.line))

@Composable
fun FadeIn(delayMs: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val calm = LocalCalm.current
    val p = remember { Animatable(if (calm) 1f else 0f) }
    LaunchedEffect(Unit) { if (!calm) { delay(delayMs.toLong()); p.animateTo(1f, tween(550, easing = FastOutSlowInEasing)) } }
    Box(modifier.graphicsLayer { alpha = p.value; translationY = (1 - p.value) * 14.dp.toPx() }) { content() }
}

@Composable
private fun ButtonShape(label: String, bg: Color, fg: Color, icon: ImageVector?, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) = Row(
    modifier.press(enabled, onClick).graphicsLayer { alpha = if (enabled) 1f else .4f }
        .heightIn(min = 58.dp).clip(RoundedCornerShape(18.dp)).background(bg).padding(horizontal = 16.dp, vertical = 8.dp),
    Arrangement.Center, Alignment.CenterVertically,
) {
    if (icon != null) { Icon(icon, null, Modifier.size(22.dp), tint = fg); Spacer(Modifier.width(10.dp)) }
    Tx(label, 18, 600, fg, align = TextAlign.Center, maxLines = 2)
}

@Composable
fun BigButton(label: String, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit) =
    ButtonShape(label, LocalPal.current.accent, LocalPal.current.accentFg, icon, enabled, modifier, onClick)

@Composable
fun SoftButton(label: String, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit) =
    ButtonShape(label, LocalPal.current.accentSoft, LocalPal.current.accent, icon, enabled, modifier, onClick)

@Composable
fun IconBtn(icon: ImageVector, label: String, tint: Color = LocalPal.current.fg, enabled: Boolean = true, onClick: () -> Unit) = Box(
    Modifier.size(48.dp).press(enabled, onClick).graphicsLayer { alpha = if (enabled) 1f else .35f }.semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
) { Icon(icon, null, Modifier.size(26.dp), tint = tint) }

@Composable
fun Chip(label: String, on: Boolean, onClick: () -> Unit) {
    val pal = LocalPal.current
    val bg by animateColorAsState(if (on) pal.fg else pal.surface, label = "chip")
    Box(Modifier.heightIn(min = 48.dp).press(onClick = onClick).semantics { selected = on }, contentAlignment = Alignment.Center) {
        Box(Modifier.heightIn(min = 40.dp).clip(CircleShape).background(bg).padding(horizontal = 18.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
            Tx(label, 14, 500, if (on) pal.app else pal.fg, maxLines = 1)
        }
    }
}

@Composable
fun Segmented(options: List<Pair<String, String>>, value: String, onPick: (String) -> Unit) {
    val pal = LocalPal.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(pal.app).padding(3.dp).height(IntrinsicSize.Min)) {
        options.forEach { (k, label) ->
            Box(
                Modifier.weight(1f).fillMaxHeight().heightIn(min = 46.dp).press { onPick(k) }.semantics { role = Role.RadioButton; selected = k == value }
                    .clip(RoundedCornerShape(10.dp)).background(if (k == value) pal.surface else Color.Transparent).padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) { Tx(label, 14, if (k == value) 600 else 400, align = TextAlign.Center, maxLines = 2) }
        }
    }
}

@Composable
fun SwitchRow(title: String, sub: String?, on: Boolean, onFlip: (Boolean) -> Unit) {
    val pal = LocalPal.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).press { onFlip(!on) }.semantics(mergeDescendants = true) { role = Role.Switch; selected = on }
            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) { Tx(title, 16, 500); if (sub != null) Tx(sub, 14, color = pal.muted) }
        Knob(on, pal.accent, pal.line)
    }
}

/** The switch picture itself; the row around it takes the tap. */
@Composable
fun Knob(on: Boolean, onColor: Color, offColor: Color) {
    val x by animateFloatAsState(if (on) 1f else 0f, if (LocalCalm.current) tween(0) else tween(200), label = "sw")
    val bg by animateColorAsState(if (on) onColor else offColor, label = "swc")
    Box(Modifier.size(50.dp, 30.dp).clip(CircleShape).background(bg).padding(3.dp)) {
        Box(Modifier.offset(x = 20.dp * x).size(24.dp).clip(CircleShape).background(Color.White))
    }
}

@Composable
fun Field(label: String, value: String, hint: String, secret: Boolean = false, url: Boolean = false, onChange: (String) -> Unit) {
    val pal = LocalPal.current
    // addresses and tokens always read left to right, also in Hebrew
    val style = TextStyle(fontFamily = Rubik, fontSize = 16.sp, color = pal.fg, textDirection = if (secret || url) TextDirection.Ltr else TextDirection.Content)
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Tx(label, 13, 500, pal.muted, Modifier.padding(bottom = 6.dp))
        BasicTextField(
            value, onChange, Modifier.fillMaxWidth().semantics { contentDescription = label }, textStyle = style, singleLine = true, cursorBrush = SolidColor(pal.accent),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else if (url) KeyboardType.Uri else KeyboardType.Text, autoCorrect = !(secret || url)),
        ) { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(RoundedCornerShape(12.dp)).background(pal.app).padding(14.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Tx(hint, 16, color = pal.muted, maxLines = 1)
                inner()
            }
        }
    }
}

@Composable
fun PushedHeader(title: String, onBack: () -> Unit, end: @Composable RowScope.() -> Unit = {}) =
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconBtn(Icons.AutoMirrored.Rounded.ArrowBack, LocalT.current["back"], onClick = onBack)
        Tx(title, 22, 600, modifier = Modifier.weight(1f).padding(horizontal = 4.dp), maxLines = 1)
        end()
    }
