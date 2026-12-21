package ru.relay.design

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.interaction.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

@Immutable
data class Palette(
    val bg: Color, val surface: Color, val ink: Color, val muted: Color,
    val border: Color, val accent: Color, val action: Color, val panel: Color, val panelEnd: Color
)
private val night = Palette(
    Color(0xff0d0f13), Color(0xff171a20), Color(0xfff2f4f8), Color(0xff9aa4b6),
    Color(0xff272e39), Color(0xff98bbff), Color(0xff232936), Color(0xff191d25), Color(0xff192335)
)
private val day = Palette(
    Color(0xfff2f4f9), Color.White, Color(0xff141a25), Color(0xff536179),
    Color(0xffd8dfeb), Color(0xff245bc1), Color(0xffe9eef6), Color(0xffe6ecf8), Color(0xffcfdef6)
)
val Colors = staticCompositionLocalOf { night }

@Composable
fun RelayTheme(light: Boolean, content: @Composable () -> Unit) {
    val p = if (light) day else night
    val scheme = if (light) lightColorScheme() else darkColorScheme()
    MaterialTheme(colorScheme = scheme.copy(
        primary = p.accent, onPrimary = if (light) Color.White else Color(0xff0e1b34),
        surface = p.surface, onSurface = p.ink, background = p.bg,
        onBackground = p.ink, surfaceContainerHigh = p.surface, onSurfaceVariant = p.muted
    )) {
        CompositionLocalProvider(Colors provides p, LocalContentColor provides p.ink, content = content)
    }
}

@Composable
fun Glyph(id: Int, label: String? = null, size: Int = 20, tint: Color = Colors.current.muted) {
    Icon(painterResource(id),label,Modifier.size(size.dp),tint = tint)
}

@Composable
fun Action(label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
           primary: Boolean = false, symbol: Int? = null, compact: Boolean = false,
           enabled: Boolean = true, accent: Boolean = false) {
    val p = Colors.current
    val fg = when {
        primary -> MaterialTheme.colorScheme.onPrimary
        accent -> p.accent
        else -> p.ink
    }.copy(alpha = if (enabled) 1f else .55f)
    val shape = RoundedCornerShape(if(compact) 14.dp else 12.dp)
    val clicks = remember { MutableInteractionSource() }
    val pressed by clicks.collectIsPressedAsState()
    val scale = animateFloatAsState(if(pressed) .955f else 1f,tween(130),label="press")
    val fill by animateColorAsState(when {
        primary -> p.accent
        accent -> if(p==night) Color(0xff253a60) else Color(0xffdbe7fd)
        else -> if(p==night) Color(0xff2a303c) else Color(0xffe4e9f2)
    },tween(160),label="button color")
    Row(modifier.graphicsLayer { scaleX=scale.value;scaleY=scale.value }
        .heightIn(min = if (compact) 40.dp else 44.dp)
        .clip(shape).background(fill)
        .clickable(interactionSource=clicks,indication=LocalIndication.current,enabled = enabled,
            role = androidx.compose.ui.semantics.Role.Button,onClick = onClick)
        .padding(horizontal = if(compact) 10.dp else 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (symbol != null) Glyph(symbol,if(compact) label else null,18,fg)
        if (!compact || symbol == null) {
            if (symbol != null) Spacer(Modifier.width(6.dp))
            Text(label, color = fg,fontWeight = FontWeight.SemiBold,fontSize = 14.sp,
                 maxLines = 1,overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun Toggle(label: String, checked: Boolean, subtitle: String = "", change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { change(!checked) }
        .padding(vertical = 5.dp),verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label,fontWeight = FontWeight.SemiBold,fontSize = 15.sp)
            if (subtitle.isNotBlank()) Text(subtitle,color = Colors.current.muted,fontSize = 13.sp,lineHeight = 17.sp)
        }
        Switch(checked,change)
    }
}