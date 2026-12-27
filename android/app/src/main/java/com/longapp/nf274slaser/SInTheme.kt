package com.longapp.nf274slaser

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class SInThemeMode(val key: String, val shortTag: String, val label: String) {
    LIGHT("light", "TRẮNG", "Trắng"),
    DARK("dark", "DARK", "Darkmode"),
    BLUEPRINT("blueprint", "XANH KT", "Bảng xanh kỹ thuật");

    companion object {
        fun fromKey(k: String?): SInThemeMode = values().find { it.key == k } ?: LIGHT
    }
}

data class SInPalette(
    val mode: SInThemeMode,
    val bg: Color,
    val surface: Color,
    val inputBg: Color,
    val border: Color,
    val borderStrong: Color,
    val ink: Color,
    val inkMuted: Color,
    val activeFill: Color,
    val activeInk: Color,
    val laserAccent: Color,
    val okAccent: Color,
    val warnAccent: Color,
    // Blueprint 2D Canvas colors
    val canvasBg: Color,
    val gridMinor: Color,
    val gridMajor: Color,
    val wallColor: Color,
    val wallSelected: Color,
    val floorFill: Color,
    val windowColor: Color,
    val doorColor: Color,
    val beamFill: Color,
    val beamStroke: Color,
    val canvasInkInt: Int,
    val canvasSelInt: Int,
    val canvasWinInt: Int,
    val canvasDoorInt: Int,
    val canvasBeamInt: Int
)

fun paletteFor(mode: SInThemeMode): SInPalette = when (mode) {
    // 1) TRẮNG — Warm Architectural Paper (Swiss Micrographics reference)
    SInThemeMode.LIGHT -> SInPalette(
        mode = mode,
        bg = Color(0xFFF3F3EE),
        surface = Color(0xFFEBEBE4),
        inputBg = Color(0xFFFAF9F5),
        border = Color(0xFFC8C8BE),
        borderStrong = Color(0xFF141413),
        ink = Color(0xFF111110),
        inkMuted = Color(0xFF6B6B63),
        activeFill = Color(0xFF111110),
        activeInk = Color(0xFFF3F3EE),
        laserAccent = Color(0xFFD92D20),
        okAccent = Color(0xFF116D43),
        warnAccent = Color(0xFFB45309),
        canvasBg = Color(0xFFFAF9F5),
        gridMinor = Color(0xFFE6E6DE),
        gridMajor = Color(0xFFD2D2C8),
        wallColor = Color(0xFF141413),
        wallSelected = Color(0xFFD92D20),
        floorFill = Color(0x10141413),
        windowColor = Color(0xFF0B5CAD),
        doorColor = Color(0xFF116D43),
        beamFill = Color(0x2EB45309),
        beamStroke = Color(0xFFB45309),
        canvasInkInt = android.graphics.Color.rgb(17, 17, 16),
        canvasSelInt = android.graphics.Color.rgb(217, 45, 32),
        canvasWinInt = android.graphics.Color.rgb(11, 92, 173),
        canvasDoorInt = android.graphics.Color.rgb(17, 109, 67),
        canvasBeamInt = android.graphics.Color.rgb(180, 83, 9)
    )

    // 2) DARKMODE — Technical Obsidian CAD
    SInThemeMode.DARK -> SInPalette(
        mode = mode,
        bg = Color(0xFF0E0F10),
        surface = Color(0xFF16181A),
        inputBg = Color(0xFF111315),
        border = Color(0xFF2D3035),
        borderStrong = Color(0xFFEAEAE3),
        ink = Color(0xFFF0F0E9),
        inkMuted = Color(0xFF8C8F94),
        activeFill = Color(0xFFF0F0E9),
        activeInk = Color(0xFF0E0F10),
        laserAccent = Color(0xFFFF453A),
        okAccent = Color(0xFF34D399),
        warnAccent = Color(0xFFF59E0B),
        canvasBg = Color(0xFF0A0B0C),
        gridMinor = Color(0xFF17191C),
        gridMajor = Color(0xFF262A2F),
        wallColor = Color(0xFFEAEAE3),
        wallSelected = Color(0xFFFF453A),
        floorFill = Color(0x14EAEAE3),
        windowColor = Color(0xFF38BDF8),
        doorColor = Color(0xFF34D399),
        beamFill = Color(0x33F59E0B),
        beamStroke = Color(0xFFF59E0B),
        canvasInkInt = android.graphics.Color.rgb(240, 240, 233),
        canvasSelInt = android.graphics.Color.rgb(255, 69, 58),
        canvasWinInt = android.graphics.Color.rgb(56, 189, 248),
        canvasDoorInt = android.graphics.Color.rgb(52, 211, 153),
        canvasBeamInt = android.graphics.Color.rgb(245, 158, 11)
    )

    // 3) BẢNG XANH KỸ THUẬT — Engineering Cyanotype Blueprint
    SInThemeMode.BLUEPRINT -> SInPalette(
        mode = mode,
        bg = Color(0xFF0A2A5B),
        surface = Color(0xFF0F356E),
        inputBg = Color(0xFF07214A),
        border = Color(0xFF3E6CB0),
        borderStrong = Color(0xFFFFFFFF),
        ink = Color(0xFFFFFFFF),
        inkMuted = Color(0xFFA6C4EC),
        activeFill = Color(0xFFFFFFFF),
        activeInk = Color(0xFF0A2A5B),
        laserAccent = Color(0xFFFF5A4E),
        okAccent = Color(0xFF86EFAC),
        warnAccent = Color(0xFFFDE047),
        canvasBg = Color(0xFF072047),
        gridMinor = Color(0xFF133A73),
        gridMajor = Color(0xFF265599),
        wallColor = Color(0xFFFFFFFF),
        wallSelected = Color(0xFFFDE047),
        floorFill = Color(0x18FFFFFF),
        windowColor = Color(0xFF7DD3FC),
        doorColor = Color(0xFF86EFAC),
        beamFill = Color(0x38FDE047),
        beamStroke = Color(0xFFFDE047),
        canvasInkInt = android.graphics.Color.rgb(255, 255, 255),
        canvasSelInt = android.graphics.Color.rgb(253, 224, 71),
        canvasWinInt = android.graphics.Color.rgb(125, 211, 252),
        canvasDoorInt = android.graphics.Color.rgb(134, 239, 172),
        canvasBeamInt = android.graphics.Color.rgb(253, 224, 71)
    )
}

/** MG-01 style hairline rule with monospace code left + bold label right */
@Composable
fun MicroSectionRule(code: String, title: String, p: SInPalette, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderStrong))
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(code, color = p.inkMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            Text(title, color = p.ink, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** MG-01 Index Tag: crisp 1dp border box, inverted fill when active */
@Composable
fun MicroIndexTag(
    text: String,
    active: Boolean,
    p: SInPalette,
    modifier: Modifier = Modifier,
    accentActive: Boolean = false,
    onClick: () -> Unit
) {
    val bg = when {
        active && accentActive -> p.laserAccent
        active -> p.activeFill
        else -> p.inputBg
    }
    val fg = when {
        active && accentActive -> Color.White
        active -> p.activeInk
        else -> p.ink
    }
    val bdr = if (active) (if (accentActive) p.laserAccent else p.activeFill) else p.borderStrong
    Box(
        modifier = modifier
            .background(bg)
            .border(1.dp, bdr)
            .clickable { onClick() }
            .padding(horizontal = 9.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** MG-02 Status Bracket: [x] LABEL or [ ] LABEL */
@Composable
fun MicroStatusBracket(
    label: String,
    checked: Boolean,
    p: SInPalette,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .clickable { onClick() }
            .padding(vertical = 3.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (checked) "[x]" else "[ ]",
            color = if (checked) p.ink else p.inkMuted,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            color = if (checked) p.ink else p.inkMuted,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** MG-09 Density Signal Bar (graduated dots) */
@Composable
fun MicroDensityBar(activeCount: Int, total: Int = 8, p: SInPalette, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        for (i in 1..total) {
            val d = (2.5f + i * 0.75f).dp
            Box(
                modifier = Modifier
                    .size(d)
                    .clip(CircleShape)
                    .background(if (i <= activeCount) p.ink else p.border)
            )
        }
    }
}
