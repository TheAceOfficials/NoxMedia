package com.tgserver.streamer.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Desktop design language, matched to the Android app
 * (app/src/main/java/com/tgserver/streamer/theme/Color.kt):
 * Nothing OS x Apple minimalist monochrome on deep obsidian.
 */
object NoxColors {
    val Background = Color(0xFF070709)
    val Sidebar = Color(0xFF0B0B0E)
    val Card = Color(0xFF121215)
    val CardElevated = Color(0xFF18181D)
    val CardActive = Color(0xFF202027)
    val Border = Color(0xFF26262E)
    val BorderSilver = Color(0xFF3F3F46)
    val TextPrimary = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xFFA1A1AA)
    val TextTertiary = Color(0xFF63636E)
    val Accent = Color(0xFFFFFFFF)
    val Silver = Color(0xFFE4E4E7)
    val Yellow = Color(0xFFFFD600)
    val Blue = Color(0xFF0A84FF)
    val Purple = Color(0xFFA855F7)
    val Green = Color(0xFF34C759)
    val Amber = Color(0xFFFF9F0A)
    val Red = Color(0xFFFF453A)
}

private val NoxDarkScheme = darkColorScheme(
    primary = NoxColors.Accent,
    onPrimary = NoxColors.Background,
    secondary = NoxColors.Blue,
    onSecondary = NoxColors.Background,
    tertiary = NoxColors.Green,
    background = NoxColors.Background,
    onBackground = NoxColors.TextPrimary,
    surface = NoxColors.Card,
    onSurface = NoxColors.TextPrimary,
    surfaceVariant = NoxColors.CardElevated,
    onSurfaceVariant = NoxColors.TextSecondary,
    outline = NoxColors.Border,
    outlineVariant = NoxColors.Border,
    error = NoxColors.Red,
    onError = NoxColors.Background,
)

private val NoxTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = (-0.5).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.4).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 19.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.2.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.2.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.2.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.6.sp,
    ),
)

@Composable
fun NoxDesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NoxDarkScheme,
        typography = NoxTypography,
        content = content,
    )
}

/** Brand mark: silver rounded square with a bold N and the Nothing-style yellow dot. */
@Composable
fun NoxLogo(size: Int = 40) {
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(RoundedCornerShape((size / 4).dp))
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFFF4F4F5), Color(0xFFA1A1AA)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "N",
            color = NoxColors.Background,
            fontWeight = FontWeight.Black,
            fontSize = (size * 0.52f).sp,
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding((size / 9).dp)
                .size((size / 6).dp)
                .clip(CircleShape)
                .background(NoxColors.Yellow),
        )
    }
}

@Composable
fun NoxCard(
    modifier: Modifier = Modifier,
    elevated: Boolean = false,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier.border(
            width = 1.dp,
            color = NoxColors.Border,
            shape = RoundedCornerShape(20.dp),
        ),
        shape = RoundedCornerShape(20.dp),
        color = if (elevated) NoxColors.CardElevated else NoxColors.Card,
        contentColor = NoxColors.TextPrimary,
    ) {
        Column(modifier = Modifier.padding(20.dp)) { content() }
    }
}

@Composable
fun SectionTitle(title: String, subtitle: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        if (subtitle != null) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = NoxColors.TextSecondary,
            )
        }
    }
}

@Composable
fun StatusDot(color: Color, pulsing: Boolean = false) {
    Box(
        modifier = Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color),
    )
    if (pulsing) {
        // Kept intentionally subtle: a soft halo behind live states is
        // drawn by callers via the pill background.
        Spacer(Modifier.width(0.dp))
    }
}

@Composable
fun StatusPill(text: String, color: Color) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(999.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusDot(color)
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = color,
        )
    }
}

@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    Button(
        onClick = onClick,
        enabled = enabled && !busy,
        modifier = modifier.height(46.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = NoxColors.Accent,
            contentColor = NoxColors.Background,
            disabledContainerColor = NoxColors.CardActive,
            disabledContentColor = NoxColors.TextTertiary,
        ),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = NoxColors.Background,
                strokeWidth = 2.dp,
            )
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(46.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = NoxColors.TextPrimary,
            disabledContentColor = NoxColors.TextTertiary,
        ),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (enabled) NoxColors.BorderSilver else NoxColors.Border,
        ),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun NoxTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    supportingText: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    enabled: Boolean = true,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = modifier) {
        Text(
            label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = NoxColors.TextSecondary,
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = enabled,
            placeholder = placeholder?.let {
                { Text(it, color = NoxColors.TextTertiary) }
            },
            supportingText = supportingText?.let {
                { Text(it, color = NoxColors.TextTertiary) }
            },
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            visualTransformation = visualTransformation,
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = NoxColors.CardElevated,
                unfocusedContainerColor = NoxColors.CardElevated,
                disabledContainerColor = NoxColors.Card,
                focusedBorderColor = NoxColors.Silver,
                unfocusedBorderColor = NoxColors.Border,
                disabledBorderColor = NoxColors.Border,
                focusedTextColor = NoxColors.TextPrimary,
                unfocusedTextColor = NoxColors.TextPrimary,
                cursorColor = NoxColors.Accent,
            ),
        )
    }
}

@Composable
fun NavItem(
    label: String,
    glyph: String,
    selected: Boolean,
    badge: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) NoxColors.CardActive else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(
                    if (selected) NoxColors.Accent else NoxColors.CardElevated,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                glyph,
                color = if (selected) NoxColors.Background else NoxColors.Silver,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
            )
        }
        Text(
            label,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) NoxColors.TextPrimary else NoxColors.TextSecondary,
            modifier = Modifier.weight(1f),
        )
        if (badge != null) {
            Text(
                badge,
                style = MaterialTheme.typography.labelMedium,
                color = NoxColors.TextTertiary,
            )
        }
    }
}

@Composable
fun StatTile(label: String, value: String, hint: String, modifier: Modifier = Modifier) {
    NoxCard(modifier = modifier) {
        Text(
            label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = NoxColors.TextTertiary,
        )
        Spacer(Modifier.height(8.dp))
        Text(value, style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = NoxColors.TextSecondary,
        )
    }
}

@Composable
fun EmptyState(title: String, message: String, glyph: String = "N") {
    NoxCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(NoxColors.CardElevated)
                    .border(1.dp, NoxColors.Border, RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    glyph,
                    color = NoxColors.Silver,
                    fontWeight = FontWeight.Black,
                    fontSize = 22.sp,
                )
            }
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = NoxColors.TextSecondary,
            )
        }
    }
}

@Composable
fun MessageBanner(message: String, isError: Boolean) {
    val color = if (isError) NoxColors.Red else NoxColors.Green
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(color.copy(alpha = 0.10f))
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatusDot(color)
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = NoxColors.TextPrimary,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) NoxColors.Accent else NoxColors.CardElevated)
            .border(
                1.dp,
                if (selected) NoxColors.Accent else NoxColors.Border,
                RoundedCornerShape(999.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) NoxColors.Background else NoxColors.TextSecondary,
        )
    }
}
