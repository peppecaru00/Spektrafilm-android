/*
 * Spektrafilm for Android — the editor's film & print simulation panel. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope

/**
 * The Film & print (simulation) panel with its stock-change callbacks: the snackbar that
 * offers Slide mode for a reversal film or the new stock's defaults, and the hand-off to the
 * profile-curve browser. Moved verbatim out of EditorScreen (#273).
 */
@Composable
internal fun EditorSimulationPanel(
    filmPreviewVm: StockPreviewViewModel,
    printPreviewVm: StockPreviewViewModel,
    ctx: Context,
    scope: CoroutineScope,
    state: ParamsState,
    snackbarHost: SnackbarHostState,
    photoDateStamp: String?,
    filmGroups: List<DropdownGroup>,
    printGroups: List<DropdownGroup>,
    stockPreviewHost: (vm: StockPreviewViewModel, forFilm: Boolean) -> StockPreviewHost,
    checkpointEditorSession: () -> Boolean,
    sourceKey: Any?,
    previewBusy: Boolean,
    onOpenFilmCurves: (id: String, name: String) -> Unit,
    onOpenPrintCurves: (id: String, name: String) -> Unit,
    part: SimPart = SimPart.FILM_STOCK,
) {
    val printIds = remember(printGroups) { printGroups.flatMap { g -> g.options.map { it.id } } }
    // A black-and-white film only prints on silver paper (on a colour paper it renders orange),
    // so its print list is the silver papers alone.
    val filmIsSilver = SilverPrint.isSilverFilm(state.filmProfile)
    val shownPrintGroups = remember(printGroups, filmIsSilver) {
        if (!filmIsSilver) printGroups else printGroups.mapNotNull { g ->
            g.copy(options = g.options.filter { SilverPrint.isSilverPaper(it.id) })
                .takeIf { it.options.isNotEmpty() }
        }
    }
    SimulationSection(
        s = state,
        part = part,
        photoDateStamp = photoDateStamp,
        filmPreviewHost = stockPreviewHost(filmPreviewVm, true),
        // In slide mode the print stage is skipped, so every paper would
        // render the same tile: show the text-only cards instead.
        printPreviewHost = if (state.scanFilm) {
            null
        } else {
            stockPreviewHost(printPreviewVm, false)
        },
        filmGroups = remember(filmGroups) {
            listOf(DropdownGroup(ctx.getString(R.string.editor_no_look_group), listOf(DropdownOption(
                id = BuiltInPresets.NO_LOOK_ID,
                label = ctx.getString(R.string.editor_no_look),
                summary = ctx.getString(R.string.editor_no_look_summary),
            )))) + filmGroups
        },
        printGroups = shownPrintGroups,
        filmStripSourceKey = sourceKey,
        filmStripPaused = previewBusy,
        onOpenFilmCurves = {
            checkpointEditorSession()
            onOpenFilmCurves(
                state.filmProfile,
                StockCatalog.displayName(ctx, state.filmProfile),
            )
        },
        onOpenPrintCurves = {
            checkpointEditorSession()
            onOpenPrintCurves(
                state.printProfile,
                StockCatalog.displayName(ctx, state.printProfile),
            )
        },
        onFilmProfileChange = change@{ id ->
            // "No look": the film stays chosen underneath, the render skips it ([DigitalDevelop]).
            if (id == BuiltInPresets.NO_LOOK_ID) { state.noFilm = true; return@change }
            val oldFilm = state.filmProfile
            val changed = id != oldFilm
            state.filmProfile = id
            state.noFilm = false
            if (changed) {
                val oldPrint = state.printProfile
                val newPrint = SilverPrint.printAfterFilmChange(
                    oldFilm = oldFilm, newFilm = id, print = oldPrint,
                    lastColourPrint = state.lastColourPrint, available = printIds,
                )
                state.lastColourPrint = SilverPrint.colourPrintToRemember(
                    newFilm = id, oldPrint = oldPrint, newPrint = newPrint,
                    remembered = state.lastColourPrint,
                )
                if (newPrint != oldPrint) state.printProfile = newPrint
                // The stock's own character comes with it, no questions: its recipe (paper, grain,
                // halation, couplers, contrast, filters, slide mode), else the defaults; Undo takes it back.
                // A reversal (slide) film is viewed as a positive, a negative printed; a recipe may say otherwise.
                state.scanFilm = StockCatalog.isReversalFilm(ctx, id)
                val recipe = BuiltInPresets.recipeFor(ctx, id)
                if (recipe != null) BuiltInPresets.applyRecipe(recipe, state) else state.resetStockCharacter()
            }
        },
        onPrintProfileChange = { id ->
            val changed = id != state.printProfile
            state.printProfile = id
            if (changed) {
                // A paper the user picks is theirs: nothing to restore on the way back.
                state.lastColourPrint = null
                // As for a film, no questions: the stock's character is set again (its film's recipe,
                // else the defaults) on the chosen paper, in the same slide mode; Undo takes it back.
                val scan = state.scanFilm
                BuiltInPresets.recipeFor(ctx, state.filmProfile)
                    ?.let { BuiltInPresets.applyRecipe(it, state) } ?: state.resetStockCharacter()
                state.printProfile = id
                state.scanFilm = scan
            }
        },
    )
}
