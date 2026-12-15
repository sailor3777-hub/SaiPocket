package io.saipocket.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** The carbon look: woven body, plates on Torx screws, aluminium LED buttons, sunken green displays. Light comes from above. */
object Carbon {
    val shadow = Color(0xFF0A0B0C)
    val fiber = Color(0xFF202327)
    val shine = Color(0xFF2A2E32)
    val led = Color(0xFF19F0D8)
    val ledOff = Color(0xFF809C99)
    val red = Color(0xFFFF2A2A)
    val amber = Color(0xFFFFB020)
    val screen = Color(0xFF06120D)
    val text = Color(0xFF8DFFC4)
    val dim = Color(0xFF4E9C78)
    val engraving = Color(0xFF8A9096)

    private val condensed = FontFamily(
        Font(DeviceFontFamilyName("sans-serif-condensed"), FontWeight.Normal),
        Font(DeviceFontFamilyName("sans-serif-condensed"), FontWeight.Bold),
    )
    val label = TextStyle(color = engraving, fontSize = 13.sp, fontFamily = condensed, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
    val button = label.copy(fontSize = 15.sp)
    val body = TextStyle(color = text, fontSize = 16.sp, lineHeight = 23.sp)
    val mono = TextStyle(color = dim, fontSize = 13.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace)

    /** Twill 2x2, drawn once per density. */
    private val tiles = HashMap<Int, ShaderBrush>()

    fun weave(cell: Int): ShaderBrush = tiles.getOrPut(cell) {
        val size = cell * 4
        val pixels = IntArray(size * size) { at ->
            val x = at % size
            val y = at / size
            val across = (x / cell + y / cell) % 4 < 2 // a horizontal fiber
            val t = ((if (across) y % cell else x % cell) + 0.5f) / cell
            val light = (1f - abs(2 * t - 1)) * if (across) 1f else 0.62f // horizontal fibers catch the light from above
            (if (light < 0.5f) lerp(shadow, fiber, light * 2) else lerp(fiber, shine, light * 2 - 1)).toArgb()
        }
        val bitmap = android.graphics.Bitmap.createBitmap(pixels, size, size, android.graphics.Bitmap.Config.ARGB_8888)
        ShaderBrush(ImageShader(bitmap.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
    }
}

/** The body of the device: carbon with a soft diagonal lacquer shine. */
fun Modifier.carbonBody() = drawWithCache {
    val weave = Carbon.weave(5.dp.roundToPx())
    val lacquer = Brush.linearGradient(
        0f to Color.White.copy(alpha = 0.07f), 0.35f to Color.Transparent, 0.6f to Color.White.copy(alpha = 0.04f), 1f to Color.Black.copy(alpha = 0.25f),
    )
    onDrawBehind {
        drawRect(weave)
        drawRect(lacquer)
    }
}

/** A carbon plate with a bevel, fixed with four Torx screws. Leave 20 dp of padding at the corners. */
fun Modifier.plate(seed: Int = 0) = drawWithCache {
    val weave = Carbon.weave(5.dp.roundToPx())
    val corner = CornerRadius(6.dp.toPx())
    val line = 1.dp.toPx()
    val bevel = Brush.verticalGradient(0f to Color(0x99AEB5BC), 0.15f to Color(0x33AEB5BC), 0.85f to Color(0x66000000), 1f to Color(0xFF000000))
    val face = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.09f), Color.Black.copy(alpha = 0.18f)))
    val star = torx(2.9.dp.toPx())
    onDrawBehind {
        drawRoundRect(Color.Black.copy(alpha = 0.55f), Offset(0f, 2 * line), size, corner)
        drawRoundRect(weave, cornerRadius = corner)
        drawRoundRect(face, cornerRadius = corner)
        drawRoundRect(bevel, Offset(line / 2, line / 2), Size(size.width - line, size.height - line), corner, style = Stroke(line))
        val inset = 10.dp.toPx()
        val spots = listOf(Offset(inset, inset), Offset(size.width - inset, inset), Offset(inset, size.height - inset), Offset(size.width - inset, size.height - inset))
        spots.forEachIndexed { i, at -> screw(at, 5.5.dp.toPx(), star, (seed * 31 + i * 23 + 7) % 60f) }
    }
}

private fun torx(radius: Float) = Path().apply {
    for (i in 0 until 72) {
        val a = i * PI / 36
        val r = radius * (0.80 + 0.20 * cos(6 * a))
        val x = (r * cos(a)).toFloat()
        val y = (r * sin(a)).toFloat()
        if (i == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

private fun DrawScope.screw(at: Offset, radius: Float, star: Path, turn: Float) {
    drawCircle(Color.Black, radius * 1.15f, at.copy(y = at.y + radius * 0.12f))
    drawCircle(Brush.verticalGradient(listOf(Color(0xFF34383C), Color(0xFF0C0D0E)), at.y - radius, at.y + radius), radius, at)
    drawArc(Color(0xAAAEB5BC), 200f, 140f, false, Offset(at.x - radius, at.y - radius), Size(radius * 2, radius * 2), style = Stroke(radius * 0.14f))
    drawContext.transform.translate(at.x, at.y)
    rotate(turn, Offset.Zero) { drawPath(star, Color.Black) }
    drawContext.transform.translate(-at.x, -at.y)
}

/** A sunken display. */
fun Modifier.display() = drawWithCache {
    val corner = CornerRadius(5.dp.toPx())
    val line = 1.dp.toPx()
    val step = 4.dp.toPx()
    val shade = Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent), 0f, 10.dp.toPx())
    val rim = Brush.verticalGradient(listOf(Color.Black, Color(0x77AEB5BC)))
    onDrawBehind {
        drawRoundRect(Carbon.screen, cornerRadius = corner)
        var y = step
        while (y < size.height) {
            drawLine(Color(0x33123124), Offset(0f, y), Offset(size.width, y), line)
            y += step
        }
        drawRoundRect(shade, cornerRadius = corner)
        drawRoundRect(rim, Offset(line / 2, line / 2), Size(size.width - line, size.height - line), corner, style = Stroke(line))
    }
}

/** An aluminium button with an LED frame: turquoise at rest, red while pressed and 180 ms after a click. */
@Composable
fun LedButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, description: String = text, minWidth: Dp = 64.dp, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val focused by touch.collectIsFocusedAsState()
    var clicks by remember { mutableIntStateOf(0) }
    var flash by remember { mutableStateOf(false) }
    LaunchedEffect(clicks) {
        if (clicks > 0) {
            flash = true
            delay(180)
            flash = false
        }
    }
    val hot = pressed || flash
    val color = if (hot) Carbon.red else if (enabled) Carbon.led else Carbon.ledOff
    val lit = enabled || hot
    Box(
        modifier.offset(y = if (pressed) 1.dp else 0.dp).defaultMinSize(minWidth = minWidth, minHeight = 48.dp)
            .drawWithCache {
                val metal = Brush.verticalGradient(0f to Color(0xFF5E646A), 0.5f to Color(0xFF3C4146), 1f to Color(0xFF2A2E32))
                val pad = 4.dp.toPx()
                val corner = CornerRadius(6.dp.toPx())
                val at = Offset(pad, pad)
                val area = Size(size.width - 2 * pad, size.height - 2 * pad)
                val line = 1.5.dp.toPx()
                val brushed = 3.dp.toPx()
                onDrawBehind {
                    if (lit) for (w in if (focused) 6 downTo 1 else 4 downTo 1) {
                        drawRoundRect(color.copy(alpha = 0.10f), at, area, corner, Stroke(line + w * 2.dp.toPx()))
                    }
                    drawRoundRect(metal, at, area, corner)
                    var y = pad + brushed
                    while (y < size.height - pad - 1) {
                        drawLine(Color.White.copy(alpha = 0.035f), Offset(pad * 2, y), Offset(size.width - pad * 2, y), 1f)
                        y += brushed
                    }
                    drawRoundRect(color.copy(alpha = if (lit) 1f else 0.6f), at, area, corner, Stroke(line))
                }
            }
            .clickable(touch, null, enabled, role = Role.Button) { clicks++; onClick() }
            .semantics { contentDescription = description }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        Alignment.Center,
    ) {
        BasicText(text.uppercase(), style = Carbon.button.copy(color = color, fontSize = if (text.length == 1) 22.sp else Carbon.button.fontSize, lineHeight = 24.sp, shadow = if (lit) Shadow(color, blurRadius = 14f) else null), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A small round LED: lit for the active item. */
@Composable
fun Led(on: Boolean, modifier: Modifier = Modifier, color: Color = Carbon.led, size: Dp = 18.dp) {
    Box(modifier.defaultMinSize(size, size).drawWithCache {
        onDrawBehind {
            val r = 4.dp.toPx()
            if (on) for (k in 3 downTo 1) drawCircle(color.copy(alpha = 0.14f), r + k * 2.dp.toPx())
            drawCircle(Color.Black, r + 1.dp.toPx())
            drawCircle(if (on) color else Color(0xFF26302F), r)
        }
    })
}

/** A text field that looks like a display. */
@Composable
fun DisplayField(
    value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, hint: String = "", singleLine: Boolean = true, maxLines: Int = 6,
    keyboard: KeyboardOptions = KeyboardOptions.Default, transform: VisualTransformation = VisualTransformation.None,
) {
    BasicTextField(
        value, onChange, modifier.semantics { if (hint.isNotEmpty()) contentDescription = hint }, textStyle = Carbon.body, singleLine = singleLine,
        maxLines = if (singleLine) 1 else maxLines, keyboardOptions = keyboard, visualTransformation = transform, cursorBrush = SolidColor(Carbon.led),
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().display().defaultMinSize(minHeight = 48.dp).padding(horizontal = 12.dp, vertical = 12.dp), Alignment.CenterStart) {
                if (value.isEmpty()) BasicText(hint, style = Carbon.body.copy(color = Carbon.dim), maxLines = 1, overflow = TextOverflow.Ellipsis)
                inner()
            }
        },
    )
}
