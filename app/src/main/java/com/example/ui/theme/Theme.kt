package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val ApexDarkColorScheme = darkColorScheme(
  primary = GlacierCyan,
  onPrimary = ObsidianBg,
  primaryContainer = GlacierCyanDim,
  onPrimaryContainer = IceWhite,
  secondary = AlpineMint,
  onSecondary = ObsidianBg,
  secondaryContainer = AlpineMintDim,
  onSecondaryContainer = IceWhite,
  tertiary = SignalAmber,
  onTertiary = ObsidianBg,
  tertiaryContainer = SignalAmberDim,
  onTertiaryContainer = IceWhite,
  error = BlockerCoral,
  onError = ObsidianBg,
  errorContainer = BlockerCoralDim,
  onErrorContainer = IceWhite,
  background = ObsidianBg,
  onBackground = IceWhite,
  surface = ObsidianSurface,
  onSurface = IceWhite,
  surfaceVariant = SlateCard,
  onSurfaceVariant = MistGray,
  surfaceContainerLow = ObsidianSurface,
  surfaceContainer = SlateCard,
  surfaceContainerHigh = SlateCardElevated,
  outline = SlateBorder,
  outlineVariant = SlateBorder
)

val ApexShapes = Shapes(
  extraSmall = RoundedCornerShape(6.dp),
  small = RoundedCornerShape(10.dp),
  medium = RoundedCornerShape(14.dp),
  large = RoundedCornerShape(18.dp),
  extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun MyApplicationTheme(
  content: @Composable () -> Unit
) {
  MaterialTheme(
    colorScheme = ApexDarkColorScheme,
    typography = ApexTypography,
    shapes = ApexShapes,
    content = content
  )
}
