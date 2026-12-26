package com.mydomain.android.ui.tv

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.imePadding

/** How wide the screens that are not laid out for a TV (lists, forms)
 *  get, centred: a phone column stretched over 1900 px reads badly. */
private val NARROW_MAX = 1040.dp

/**
 * The TV's frame around the app's screens: the navigation rail (only on
 * the top-level tabs; a pushed screen has the whole width and Back to
 * leave), the connection banner, and the screen inside overscan-safe
 * margins. Screens that are laid out for a TV ([wide]) fill the width; the
 * rest are centred in [NARROW_MAX].
 *
 * Focus: when the screen changes (a tab, a pushed screen, Back), the first
 * control of the new one takes focus, unless the rail holds it (you are
 * browsing the tabs; Right enters the screen). [screenKey] changes with
 * the screen.
 */
@Composable
fun TvScaffold(
    railTop: List<RailItem>,
    railBottom: List<RailItem>,
    showRail: Boolean,
    screenKey: String,
    wide: Boolean,
    snack: SnackbarHostState,
    banner: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val entry = remember { FocusRequester() }
    var railFocused by remember { mutableStateOf(false) }
    // Gone with the rail: its "I have focus" must not outlive it.
    if (!showRail) railFocused = false
    LaunchedEffect(screenKey) {
        // After the new screen has composed and laid out.
        delay(300)
        if (!railFocused) runCatching { entry.requestFocus() }
    }
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
            if (showRail) {
                TvRail(railTop, railBottom, onFocusChange = { railFocused = it }, Modifier.zIndex(1f))
            }
            Column(Modifier.weight(1f).fillMaxSize().padding(end = TvSafeHorizontal, top = TvSafeVertical, bottom = TvSafeVertical)) {
                banner()
                Box(
                    // Above the on-screen keyboard, so a field being typed in stays visible.
                    Modifier.weight(1f).fillMaxSize().padding(start = if (showRail) 8.dp else TvSafeHorizontal).imePadding(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(
                        (if (wide) Modifier.fillMaxSize() else Modifier.widthIn(max = NARROW_MAX).fillMaxSize())
                            .focusRequester(entry).focusGroup(),
                    ) { content() }
                }
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = TvSafeVertical))
    }
}
