package com.example.ui.theme

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

val VaultShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(14.dp), // Buttons and text fields
    large = RoundedCornerShape(20.dp),  // Cards and sheets
    extraLarge = RoundedCornerShape(28.dp)
)

val FullRoundedShape = CircleShape
