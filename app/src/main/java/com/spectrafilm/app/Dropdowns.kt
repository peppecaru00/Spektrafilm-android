/*
 * Spektrafilm for Android — option pickers. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Every one-of-N choice is a label over one scrollable row of chips (they replaced the
 * exposed dropdown menus: the options are visible without a tap, and a row is shorter than
 * a text field). Names kept as Dropdown / GroupedDropdown so callers did not change.
 */
package com.spectrafilm.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** One row of single-select chips, scrolled so the selected one is in view. */
@Composable
fun <T> ChipSelector(
    selected: T,
    options: List<T>,
    display: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedIndex = options.indexOf(selected).coerceAtLeast(0)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex)
    LaunchedEffect(selectedIndex) {
        val visible = listState.layoutInfo.visibleItemsInfo.map { it.index }
        if (selectedIndex !in visible) listState.animateScrollToItem(selectedIndex)
    }
    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(options) { _, opt ->
            FilterChip(
                selected = opt == selected,
                onClick = { onSelect(opt) },
                label = { Text(display(opt)) },
                modifier = Modifier.semantics { role = Role.RadioButton },
            )
        }
    }
}

/** A labelled one-of-N picker. */
@Composable
fun <T> Dropdown(
    label: String,
    selected: T,
    options: List<T>,
    display: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ChipSelector(selected, options, display, onSelect)
    }
}

/** One selectable option in a grouped dropdown: a stable id plus its display label. */
data class DropdownOption(
    val id: String,
    val label: String,
    /** Optional spec line rendered under [label] (e.g. "ISO 400 · Tungsten"). */
    val spec: String = "",
    /** Optional one-sentence character note rendered under [spec]. */
    val summary: String = "",
)

/** A titled group of [DropdownOption]s (e.g. a stock category) for a grouped dropdown. */
data class DropdownGroup(val title: String, val options: List<DropdownOption>)

/** Convert StockCatalog [ProfileOption]s into ordered [DropdownGroup]s, preserving order. */
fun List<ProfileOption>.toGroups(): List<DropdownGroup> {
    val byGroup = LinkedHashMap<String, MutableList<DropdownOption>>()
    for (o in this) {
        byGroup.getOrPut(o.groupTitle) { mutableListOf() }
            .add(DropdownOption(o.id, o.label, o.spec, o.summary))
    }
    return byGroup.map { (title, opts) -> DropdownGroup(title, opts) }
}

/**
 * A labelled picker over grouped options (presets, film/print profiles). The groups are
 * flattened in order into one chip row; an id that is not among the options selects nothing.
 */
@Composable
fun GroupedDropdown(
    label: String,
    selectedId: String,
    groups: List<DropdownGroup>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = groups.flatMap { it.options }
    Dropdown(
        label = label,
        selected = options.firstOrNull { it.id == selectedId },
        options = options,
        display = { it?.label ?: "" },
        onSelect = { it?.let { o -> onSelect(o.id) } },
        modifier = modifier,
    )
}
