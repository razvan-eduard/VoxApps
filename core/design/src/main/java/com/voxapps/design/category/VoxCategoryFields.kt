package com.voxapps.design.category

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxapps.design.color.VoxColorSwatchPicker
import com.voxapps.design.icon.VoxIconPickerDialog

/** What [VoxCategoryFields] needs said, in the caller's language. */
data class VoxCategoryFieldStrings(
    val nameLabel: String,
    val iconTitle: String,
    val iconNone: String,
    val iconCustom: String,
    val save: String,
    val cancel: String,
    val customColorTitle: String,
    val customColorUse: String,
    val customColorHue: String,
    val customColorSaturation: String,
    val customColorBrightness: String
)

/**
 * The three things that make a category: what it is called, what it looks like, what marks it.
 *
 * A category is created in more than one place — a settings screen where they are managed, and
 * wherever a record is being filed and the right one does not exist yet. Copies of these fields would
 * drift: a slot added to one is missing from the other, and which one you happened to use decides
 * what your category can carry.
 *
 * The container is the caller's. This is the body, so a settings card and a dialog can each hold it
 * without either dictating the other's shape. The icon dialog is owned here rather than by the
 * caller, since a caller that has to remember to host it is a caller that can forget.
 */
@Composable
fun VoxCategoryFields(
    name: String,
    onNameChange: (String) -> Unit,
    color: Long,
    onColorChange: (Long) -> Unit,
    strings: VoxCategoryFieldStrings,
    modifier: Modifier = Modifier,
    icon: String? = null,
    /** Null draws no icon slot at all — for an app whose categories have nothing to mark them
     *  with. An empty slot would promise a field that has nowhere to be stored. */
    onIconChange: ((String?) -> Unit)? = null,
    /** The swatches' outline — see [VoxColorSwatchPicker]'s own shape param. A caller editing the
     *  entity everything else falls back to can pass the star its list row already wears, so the
     *  editor keeps saying what the row said. */
    swatchShape: Shape = CircleShape
) {
    var pickingIcon by remember { mutableStateOf(false) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onIconChange != null) {
                // Offered whether or not one is set: a slot that only appears once something is in
                // it is a slot nothing can be put into.
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { pickingIcon = true },
                    contentAlignment = Alignment.Center
                ) {
                    Text(icon ?: "＋", fontSize = if (icon != null) 22.sp else 15.sp)
                }
                Spacer(modifier = Modifier.width(8.dp))
            }
            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                label = { Text(strings.nameLabel) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
        }
        VoxColorSwatchPicker(
            selectedColor = color,
            onColorSelected = onColorChange,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp),
            shape = swatchShape,
            customColorDialogTitle = strings.customColorTitle,
            customColorUseLabel = strings.customColorUse,
            customColorCancelLabel = strings.cancel,
            customColorHueLabel = strings.customColorHue,
            customColorSaturationLabel = strings.customColorSaturation,
            customColorBrightnessLabel = strings.customColorBrightness
        )
    }

    if (pickingIcon && onIconChange != null) {
        VoxIconPickerDialog(
            title = strings.iconTitle,
            selected = icon,
            onPick = { picked -> onIconChange(picked); pickingIcon = false },
            onDismiss = { pickingIcon = false },
            noneLabel = strings.iconNone,
            customLabel = strings.iconCustom,
            confirmLabel = strings.save,
            cancelLabel = strings.cancel
        )
    }
}

/**
 * The fields plus the two answers that end an edit — the whole of creating or changing a category.
 *
 * Every settings page that authors a category ends the edit the same way, so the buttons belong with
 * the fields rather than being rebuilt around them; a screen that grows a slot should not also have
 * to be told where Save went. A dialog has places of its own for the two answers, so it can hold
 * [VoxCategoryFields] without them.
 */
@Composable
fun VoxCategoryEditCard(
    name: String,
    onNameChange: (String) -> Unit,
    color: Long,
    onColorChange: (Long) -> Unit,
    strings: VoxCategoryFieldStrings,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    icon: String? = null,
    onIconChange: ((String?) -> Unit)? = null,
    swatchShape: Shape = CircleShape
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        VoxCategoryFields(
            name = name,
            onNameChange = onNameChange,
            color = color,
            onColorChange = onColorChange,
            strings = strings,
            icon = icon,
            onIconChange = onIconChange,
            swatchShape = swatchShape
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // A category with no name is not a category, so the way out of an empty one is Cancel.
            Button(onClick = onSave, enabled = name.isNotBlank()) { Text(strings.save) }
            OutlinedButton(onClick = onCancel) { Text(strings.cancel) }
        }
    }
}
