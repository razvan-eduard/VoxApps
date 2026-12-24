package com.voxapps.calendarapp.ui

import androidx.compose.ui.graphics.Color
import com.voxapps.design.color.VoxColorPalette

/**
 * A calendar's colors: the preset palette, and the encoding they are stored in.
 *
 * Both live in [VoxColorPalette] — this names them for the calendar. A plain `Int.toLong()` would
 * not do as the encoding: see [VoxColorPalette.toStored].
 */
object LayerColors {
    val palette: List<Color> get() = VoxColorPalette.paletteColors

    fun toStored(color: Color): Long = VoxColorPalette.toStored(color)

    fun fromStored(argb: Long): Color = VoxColorPalette.fromStored(argb)

    val default: Color get() = palette[0]
}
