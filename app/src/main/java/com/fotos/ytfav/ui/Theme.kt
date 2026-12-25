package com.fotos.ytfav.ui

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.selection.selectable
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fotos.ytfav.R

/** Cores de uma aparência do HUD kit. */
class HudPalette(
    val primary: Color, val primaryDark: Color, val primaryLight: Color, val secondary: Color,
    val accent: Color, val accentShade: Color, val success: Color, val successFill: Color, val successText: Color,
    val danger: Color, val dangerText: Color, val dangerTint: Color, val background: Color, val surface: Color,
    val text: Color, val textMuted: Color, val border: Color, val line: Color, val frame: Color, val frameInner: Color,
    val onFrameMuted: Color, val slot: Color, val link: Color, val bar: Color,
)

/**
 * Paleta "cartucho" do HUD kit, em duas aparências.
 * Escuro ("cartucho à noite"): fundo grafite neutro, caixas um degrau acima e molduras mais claras,
 * sem tom azul. O azul fica nos botões e links, o dourado marca a seleção.
 */
object Hud {
    private val light = HudPalette(
        primary = Color(0xFF2F4A9E), primaryDark = Color(0xFF1E2F66), primaryLight = Color(0xFFDCE4FA), secondary = Color(0xFFC8323A),
        accent = Color(0xFFF2B632), accentShade = Color(0xFFB07E12), success = Color(0xFF1E7A46), successFill = Color(0xFF38B868),
        successText = Color(0xFF1E7A46), danger = Color(0xFFDC2626), dangerText = Color(0xFFB91C1C), dangerTint = Color(0xFFFDECEC),
        background = Color(0xFFE6ECF5), surface = Color.White, text = Color(0xFF1B1F2E), textMuted = Color(0xFF4A5268),
        border = Color(0xFFC9D3E6), line = Color(0xFF6B7DB0), frame = Color(0xFF2B3150), frameInner = Color(0xFF9FB0D6),
        onFrameMuted = Color(0xFFC3CBE6), slot = Color(0xFF3B4472), link = Color(0xFF2F4A9E), bar = Color(0xFF1E2F66),
    )
    private val night = HudPalette(
        primary = Color(0xFF4A63B8), primaryDark = Color(0xFFD5DAE8), primaryLight = Color(0xFF2B3042), secondary = Color(0xFFC23B42),
        accent = Color(0xFFE8B23E), accentShade = Color(0xFFA27D2B), success = Color(0xFF2A7A50), successFill = Color(0xFF4CAF78),
        successText = Color(0xFF7FD3A2), danger = Color(0xFFC23B3B), dangerText = Color(0xFFF29C9C), dangerTint = Color(0xFF3A2226),
        background = Color(0xFF121316), surface = Color(0xFF1F2127), text = Color(0xFFECEDF0), textMuted = Color(0xFFADB1BB),
        border = Color(0xFF34373F), line = Color(0xFF72767F), frame = Color(0xFF2C2F37), frameInner = Color(0xFF6E7280),
        onFrameMuted = Color(0xFFC9CCD3), slot = Color(0xFF34373F), link = Color(0xFFA3B6F0), bar = Color(0xFF2C2F37),
    )
    /** Aparência atual; as telas redesenham quando muda. */
    var dark by mutableStateOf(false)
    private val p get() = if (dark) night else light
    val primary get() = p.primary
    val primaryDark get() = p.primaryDark
    val primaryLight get() = p.primaryLight
    val secondary get() = p.secondary
    val accent get() = p.accent
    val accentShade get() = p.accentShade
    val success get() = p.success
    val successFill get() = p.successFill
    val successText get() = p.successText
    val danger get() = p.danger
    val dangerText get() = p.dangerText
    val dangerTint get() = p.dangerTint
    val background get() = p.background
    val surface get() = p.surface
    val text get() = p.text
    val textMuted get() = p.textMuted
    val border get() = p.border
    val line get() = p.line
    val frame get() = p.frame
    val frameInner get() = p.frameInner
    val onFrameMuted get() = p.onFrameMuted
    val slot get() = p.slot
    val link get() = p.link
    val bar get() = p.bar
}

/** Escolha guardada ("system", "light" ou "dark") virando claro ou escuro. */
@Composable
fun isDark(pref: String) = when (pref) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }

fun shade(c: Color, f: Float = 0.7f) = Color(c.red * f, c.green * f, c.blue * f, c.alpha)

@OptIn(ExperimentalTextApi::class)
private fun nf(w: Int, fw: FontWeight) = Font(R.font.nunito, fw, variationSettings = FontVariation.Settings(FontVariation.weight(w)))

@OptIn(ExperimentalTextApi::class)
val Nunito = FontFamily(
    nf(400, FontWeight.Normal), nf(600, FontWeight.SemiBold), nf(700, FontWeight.Bold),
    nf(800, FontWeight.ExtraBold), nf(900, FontWeight.Black),
)

private fun typo() = Typography().let { t ->
    Typography(
        headlineMedium = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.Black, fontSize = 28.sp, color = Hud.text),
        headlineSmall = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.Black, fontSize = 24.sp),
        titleLarge = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp),
        titleMedium = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp),
        titleSmall = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.Bold, fontSize = 14.sp),
        bodyLarge = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.SemiBold, fontSize = 16.sp),
        bodyMedium = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.SemiBold, fontSize = 14.sp),
        bodySmall = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.SemiBold, fontSize = 13.sp),
        labelLarge = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp),
        labelMedium = TextStyle(fontFamily = Nunito, fontWeight = FontWeight.ExtraBold, fontSize = 12.sp),
        labelSmall = t.labelSmall.copy(fontFamily = Nunito),
    )
}

@Composable
fun HudTheme(dark: Boolean = Hud.dark, content: @Composable () -> Unit) {
    if (Hud.dark != dark) Hud.dark = dark
    val typography = remember(dark) { typo() }
    val scheme = remember(dark) { if (dark) darkColorScheme(
            primary = Hud.primary, onPrimary = Color.White, primaryContainer = Hud.primaryLight, onPrimaryContainer = Hud.primaryDark,
            secondary = Hud.secondary, onSecondary = Color.White, tertiary = Hud.accent, onTertiary = Color(0xFF1B1F2E),
            background = Hud.background, onBackground = Hud.text, surface = Hud.surface, onSurface = Hud.text,
            surfaceVariant = Hud.primaryLight, onSurfaceVariant = Hud.textMuted, outline = Hud.line, error = Hud.danger,
            surfaceContainer = Hud.surface, surfaceContainerHigh = Hud.surface, surfaceContainerHighest = Hud.primaryLight,
            surfaceContainerLow = Hud.surface, surfaceContainerLowest = Hud.background,
        ) else lightColorScheme(
            primary = Hud.primary, onPrimary = Color.White, primaryContainer = Hud.primaryLight, onPrimaryContainer = Hud.primaryDark,
            secondary = Hud.secondary, onSecondary = Color.White, tertiary = Hud.accent, onTertiary = Hud.text,
            background = Hud.background, onBackground = Hud.text, surface = Hud.surface, onSurface = Hud.text,
            surfaceVariant = Hud.primaryLight, onSurfaceVariant = Hud.textMuted, outline = Hud.line, error = Hud.danger,
            surfaceContainer = Hud.surface, surfaceContainerHigh = Hud.surface, surfaceContainerHighest = Hud.primaryLight,
        ) }
    MaterialTheme(
        colorScheme = scheme,
        typography = typography,
        shapes = Shapes(extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(6.dp), medium = RoundedCornerShape(8.dp), large = RoundedCornerShape(10.dp), extraLarge = RoundedCornerShape(10.dp)),
        content = content,
    )
}

/** Caixa com moldura dupla (escura + filete claro) ou simples. */
@Composable
fun GameBox(modifier: Modifier = Modifier, double: Boolean = true, bg: Color = Hud.surface, pad: Dp = 14.dp, content: @Composable ColumnScope.() -> Unit) {
    if (double) {
        Column(modifier.clip(RoundedCornerShape(10.dp)).background(bg).border(3.dp, Hud.frame, RoundedCornerShape(10.dp)).padding(5.dp)
            .border(2.dp, Hud.frameInner, RoundedCornerShape(6.dp)).padding(pad - 4.dp), content = content)
    } else {
        Column(modifier.clip(RoundedCornerShape(8.dp)).background(bg).border(2.dp, Hud.line, RoundedCornerShape(8.dp)).padding(pad), content = content)
    }
}

enum class Btn { Primary, Secondary, Success, Danger, Ghost, Gold }

/** Botão em bloco: cantos quase retos e um degrau mais escuro embaixo. */
@Composable
fun BlockButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, variant: Btn = Btn.Primary, enabled: Boolean = true, small: Boolean = false) {
    val bg = when (variant) { Btn.Primary -> Hud.primary; Btn.Secondary -> Hud.secondary; Btn.Success -> Hud.success; Btn.Danger -> Hud.danger; Btn.Ghost -> Hud.surface; Btn.Gold -> Hud.accent }
    val edge = when (variant) { Btn.Ghost -> Hud.link; Btn.Gold -> Hud.accentShade; else -> shade(bg) }
    val fg = when (variant) { Btn.Ghost -> Hud.link; Btn.Gold -> OnGold; else -> Color.White }
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier
            .heightIn(min = if (small) 40.dp else 52.dp)
            .clip(shape)
            .background(edge)
            .then(if (variant == Btn.Ghost) Modifier.border(2.dp, Hud.link, shape) else Modifier)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(bottom = 4.dp)
            .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomStart = 6.dp, bottomEnd = 6.dp))
            .background(if (enabled) bg else bg.copy(alpha = 0.5f))
            .padding(horizontal = if (small) 12.dp else 18.dp, vertical = if (small) 6.dp else 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (enabled) fg else fg.copy(alpha = 0.7f), style = MaterialTheme.typography.labelLarge.copy(fontSize = if (small) 14.sp else 16.sp), textAlign = TextAlign.Center, maxLines = 2)
    }
}

/** Controle segmentado em bloco escuro, a opção ativa em dourado. */
@Composable
fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, names: List<String>? = null, enabled: List<Boolean>? = null) {
    Row(modifier.clip(RoundedCornerShape(8.dp)).background(Hud.frame).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        options.forEachIndexed { i, o ->
            val on = i == selected
            val can = enabled?.getOrNull(i) ?: true
            Box(
                Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(6.dp))
                    .alpha(if (can || on) 1f else 0.35f)
                    .background(if (on) Hud.accentShade else Color.Transparent)
                    .selectable(selected = on, enabled = can, role = androidx.compose.ui.semantics.Role.Tab) { onSelect(i) }
                    .semantics { contentDescription = names?.getOrNull(i) ?: o }
                    .padding(bottom = if (on) 3.dp else 0.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (on) Hud.accent else Color.Transparent),
                contentAlignment = Alignment.Center,
            ) { Text(o, style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp), color = if (on) OnGold else Hud.onFrameMuted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

/** Ícone em pixel art (desenhos próprios do app), sem suavização. */
@Composable
fun PixelIcon(@DrawableRes res: Int, size: Dp = 28.dp, modifier: Modifier = Modifier) {
    val r = LocalContext.current.resources
    Image(remember(res) { icons.getOrPut(res) { ImageBitmap.imageResource(r, res) } }, null, modifier.size(size), filterQuality = FilterQuality.None)
}
/** Cada desenho é aberto uma vez só, e não a cada tela ou linha de lista em que aparece. */
private val icons = HashMap<Int, ImageBitmap>()

@Composable
fun ScreenHeader(title: String, subtitle: String? = null, right: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted)
        }
        right()
    }
}

/** Texto escuro sobre o dourado (o mesmo nos dois modos). */
val OnGold = Color(0xFF1B1F2E)

/** Texto que dá para ler em cima da cor: escuro nas cores claras, branco nas escuras. */
fun onColor(bg: Color): Color = if (bg.luminance() > 0.45f) OnGold else Color.White

/**
 * Uma cor para cada estado, igual em todas as telas e nos dois modos.
 * Todas passam do contraste recomendado (4,5:1) com o texto que onColor escolhe.
 */
object StateColor {
    val seen = Color(0xFF1E7A46)      // Visto: verde
    val later = Color(0xFFF2B632)     // Assistir depois: dourado
    val members = Color(0xFF6B3FA8)   // Só membros: roxo
    val muted = Color(0xFF4A5268)     // Sem avisos: ardósia
    val vip = Color(0xFF8A5A00)       // VIP: âmbar escuro
    val short = Color(0xFFB3262E)     // Short
    val live = Color(0xFFC81E1E)      // Ao vivo
}

/** Selo pequeno (ex.: SHORT, LIVE). */
@Composable
fun Tag(text: String, color: Color) {
    Text(text, Modifier.clip(RoundedCornerShape(4.dp)).background(color).padding(horizontal = 6.dp, vertical = 1.dp),
        color = onColor(color), style = MaterialTheme.typography.labelMedium, maxLines = 1)
}

@Composable
fun EmptyState(@DrawableRes icon: Int, title: String, body: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        PixelIcon(icon, 64.dp)
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = Hud.textMuted, textAlign = TextAlign.Center)
    }
}

@Composable
fun SwitchRow(title: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = Hud.textMuted)
        }
        Switch(checked, onChange, colors = SwitchDefaults.colors(checkedTrackColor = Hud.primary, checkedThumbColor = Color.White, uncheckedBorderColor = Hud.line, uncheckedThumbColor = Hud.line, uncheckedTrackColor = Hud.primaryLight))
    }
}
