package com.mydomain.android.ui

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mydomain.android.R
import com.mydomain.android.core.Core
import com.mydomain.android.core.FolderListing
import com.mydomain.android.core.RemoteFile
import com.mydomain.android.core.RemoteFilesPlan
import com.mydomain.android.core.RemoteFilesPlan.Category
import com.mydomain.android.core.RemoteFilesPlan.Kind
import com.mydomain.android.core.RemoteFilesPlan.Reason
import com.mydomain.android.core.RemoteFilesPlan.SortKey
import com.mydomain.android.core.TransferState
import com.mydomain.android.core.friendlyError
import com.mydomain.android.ffi.MdEngine
import com.mydomain.android.ui.tv.LocalIsTv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState

/** Opens the remote file manager for a device; provided by the app shell
 *  (null where there's no navigation: the old inline browser is used). */
val LocalOpenRemoteFiles = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** One folder listing of another device, loaded a page at a time.
 *  Only the answer to the latest request is used: a slow answer for a
 *  folder you already left is dropped, so the list and the breadcrumb
 *  always agree (and Rename, Delete act on the folder shown). */
@Stable
private class Lister(val node: String, private val noAnswer: String) {
    var root by mutableStateOf("")
    var path by mutableStateOf("")
    val entries = mutableStateListOf<RemoteFile>()
    var next by mutableStateOf<Long?>(null)
    var error by mutableStateOf<String?>(null)
    var waiting by mutableStateOf(false)

    /** Bumped by every [load]; the answer's request id once sent. */
    var loaded by mutableStateOf(0)
        private set
    private var gen = 0
    /** The answer on its way replaces [entries] (a first page), not adds to it. */
    private var replace = false
    private var req by mutableStateOf<String?>(null)
    val answer: FolderListing? get() = req?.let { Core.listings[it] }

    fun load(scope: CoroutineScope, r: String, p: String, offset: Long = 0) {
        // "More" twice would append the same page twice.
        if (offset > 0 && waiting) return
        val mine = ++gen
        // Another folder: gone at once, so the list matches the breadcrumb. The
        // same one again keeps its rows (and scroll, focus) until the answer.
        if (offset == 0L && (r != root || p != path)) {
            entries.clear()
            next = null
        }
        replace = offset == 0L
        root = r
        path = p
        error = null
        waiting = true
        req = null
        scope.launch {
            try {
                val id = Core.listFolder(node, r, p, offset)
                if (mine != gen) return@launch
                req = id
                // A device that went away never answers: say so, don't spin.
                delay(LIST_WAIT_MS)
                if (mine == gen && waiting) {
                    waiting = false
                    error = noAnswer
                }
            } catch (e: Exception) {
                if (mine != gen) return@launch
                waiting = false
                error = friendlyError(e)
            }
        }
    }

    fun reload(scope: CoroutineScope) = load(scope, root, path)

    fun apply(a: FolderListing) {
        if (a.root != root || a.path != path) return
        waiting = false
        error = a.error
        if (replace && a.error == null) entries.clear()
        // A page whose offset shifted (a file changed there meanwhile) can
        // repeat names; the lists key on the name.
        val have = entries.mapTo(HashSet()) { it.name }
        entries.addAll(RemoteFilesPlan.sorted(a.entries).filter { have.add(it.name) })
        next = if (a.error == null) a.next else next
        loaded++
        // Used: don't keep it in Core.listings (it holds the last 50).
        req?.let { Core.listings.remove(it) }
        req = null
    }
}

private const val LIST_WAIT_MS = 30_000L

@Composable
private fun Lister.Observe() {
    val a = answer
    LaunchedEffect(a) { if (a != null) apply(a) }
}


private sealed interface Ask {
    data class Rename(val e: RemoteFile) : Ask
    data object NewFolder : Ask
    data class Delete(val items: List<RemoteFile>) : Ask
}

/** What Copy or Move picked up, to paste into the folder you go to. */
private data class Clip(val move: Boolean, val root: String, val items: List<Pair<String, Boolean>>)

/** A run over several items, for the progress bar. */
private data class Prog(val label: String, val done: Int, val total: Int)

private const val PREFS = "md"

/**
 * Another device's files as a file manager. Home: its storage and coloured
 * shortcuts (Downloads, Images, Videos, Audio, Documents, each shared
 * folder). A folder: a breadcrumb, a list or grid, search, sort, and long
 * press (or the Select button, for a TV remote) to pick several, then Copy,
 * Move, Rename, Delete or More from the bottom bar; Copy and Move wait for
 * you to go to the target folder and Paste. The + button makes a folder or
 * uploads here. Changing anything needs the device to allow this one (it
 * asks its owner the first time), and a device that doesn't say it can only
 * gets Download. A delete is confirmed first; a folder goes with what's in it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RemoteFilesScreen(node: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    // The preview of a file (a tap on a picture, video, song, PDF or text).
    FilePreviewDialog()
    val name = Core.peerName(node)
    val st = Core.deviceStatus[node]
    val canChange = st?.fsops == true
    val noAnswer = stringResource(R.string.rf_err_no_answer, name)
    val lister = remember(node) { Lister(node, noAnswer) }
    val probe = remember(node) { Lister(node, noAnswer) }
    var ask by remember { mutableStateOf<Ask?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var prog by remember { mutableStateOf<Prog?>(null) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var sortMenu by remember { mutableStateOf(false) }
    var fabMenu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    var sortKey by remember { mutableStateOf(SortKey.entries.firstOrNull { it.name == prefs.getString("rf_sort", null) } ?: SortKey.Name) }
    var asc by remember { mutableStateOf(prefs.getBoolean("rf_asc", true)) }
    var grid by remember { mutableStateOf(prefs.getBoolean("rf_grid", false)) }
    var selectMode by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var clip by remember { mutableStateOf<Clip?>(null) }
    lister.Observe()
    probe.Observe()
    // Each folder keeps its own scroll place (going up lands where you were).
    val places = remember(node) { HashMap<String, Pair<LazyListState, LazyGridState>>() }

    LaunchedEffect(node) {
        lister.load(this, "", "")
        // Whether it takes file operations: its status says (asked over a
        // live link only, so this doesn't wake it by push).
        if (Core.links.containsKey(node)) runCatching { Core.requestStatus(node) }
    }
    // If it shares its whole storage, what's at the top of it (for the shortcuts).
    val roots = lister.entries.takeIf { lister.root.isEmpty() }?.map { it.name }?.toSet().orEmpty()
    val whole = RemoteFilesPlan.wholeRoot(roots)
    LaunchedEffect(whole) { if (whole != null) probe.load(this, whole, "") }
    val storageTop = if (probe.loaded > 0 && whole != null && probe.root == whole) probe.entries.filter { it.dir }.map { it.name }.toSet() else null

    fun go(r: String, p: String) {
        selected = emptySet()
        selectMode = false
        query = ""
        searching = false
        menuFor = null
        lister.load(scope, r, p)
    }
    fun clearSelection() { selected = emptySet(); selectMode = false }
    val up = RemoteFilesPlan.up(lister.root, lister.path)
    BackHandler(enabled = selectMode) { clearSelection() }
    BackHandler(enabled = !selectMode && searching) { searching = false; query = "" }
    BackHandler(enabled = !selectMode && !searching && up != null) { up?.let { go(it.first, it.second) } }

    // An upload to this device ended: what's in the folder changed.
    val uploaded = Core.transfers.count { it.node == node && !it.incoming && it.state == TransferState.Done }
    var uploadedBefore by remember { mutableStateOf(uploaded) }
    LaunchedEffect(uploaded) {
        if (uploaded > uploadedBefore && lister.root.isNotEmpty()) lister.reload(scope)
        uploadedBefore = uploaded
    }

    fun reason(raw: String?): String = ctx.getString(
        when (RemoteFilesPlan.reasonOf(raw)) {
            Reason.NotAllowed -> R.string.rf_err_not_allowed
            Reason.Taken -> R.string.rf_err_taken
            Reason.NotEmpty -> R.string.rf_err_not_empty
            Reason.NotFound -> R.string.browse_err_missing
            Reason.NotShared -> R.string.browse_err_not_shared
            Reason.BadName -> R.string.rf_err_name
            Reason.Itself -> R.string.rf_err_itself
            Reason.Access -> R.string.rf_err_access
            Reason.NotOpenable -> R.string.rf_err_not_openable
            Reason.Busy -> R.string.rf_err_busy
            Reason.HasShare -> R.string.rf_err_has_share
            Reason.Other -> R.string.rf_err_other
        },
        name,
    )

    /** Ask the device [count] times (one per item), one after another, with
     *  progress; stop at the first failure and say why; then refresh. */
    fun runAll(label: String, count: Int, done: String, ask: (MdEngine, Int) -> String) {
        if (busy || count == 0) return
        busy = true
        scope.launch {
            var ok = true
            for (i in 0 until count) {
                prog = Prog(label, i, count)
                try {
                    val r = Core.remoteOp { ask(it, i) }
                    when {
                        r == null -> { toast(ctx.getString(R.string.rf_err_no_answer, name)); ok = false }
                        !r.ok -> { toast(reason(r.error)); ok = false }
                    }
                } catch (e: Exception) {
                    toast(friendlyError(e))
                    ok = false
                }
                if (!ok) break
            }
            prog = null
            if (ok) toast(done)
            lister.reload(scope)
            busy = false
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty() || lister.root.isEmpty()) return@rememberLauncherForActivityResult
        toast(ctx.getString(R.string.rf_uploading, name))
        Core.uploadFiles(node, uris, lister.root, lister.path, onError = { toast(friendlyError(it)) })
    }

    fun full(e: RemoteFile) = RemoteFilesPlan.child(lister.path, e.name)
    fun count(n: Int) = ctx.getString(R.string.rf_items, n)
    fun toClip(items: List<RemoteFile>, move: Boolean) {
        clip = Clip(move, lister.root, items.map { full(it) to it.dir })
        clearSelection()
    }
    fun download(items: List<RemoteFile>) {
        val (r, base) = lister.root to lister.path
        val files = items.filter { !it.dir }
        if (files.isEmpty()) { toast(ctx.getString(R.string.rf_folders_only)); return }
        val skipped = items.size - files.size
        scope.launch {
            try {
                // One that fails doesn't stop the rest.
                var failure: Exception? = null
                var started = 0
                for (e in files) {
                    try { Core.downloadFile(node, r, RemoteFilesPlan.child(base, e.name)); started++ } catch (ex: Exception) { failure = ex }
                }
                toast(
                    when {
                        failure != null && started == 0 -> friendlyError(failure)
                        skipped > 0 -> ctx.getString(R.string.rf_downloading_folders, started)
                        else -> ctx.getString(R.string.rf_downloading_n, started)
                    },
                )
            } catch (ex: Exception) { toast(friendlyError(ex)) }
        }
    }
    fun preview(e: RemoteFile) {
        if (!FilePreview.canPreview(e.name, e.size)) {
            android.widget.Toast.makeText(ctx, ctx.getString(R.string.preview_too_big, e.name), android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val r = lister.root
        val p = full(e)
        scope.launch { FilePreview.open(node, r, p, e.name, e.size) }
    }

    fun openThere(e: RemoteFile) {
        val (r, p) = lister.root to full(e)
        runAll(ctx.getString(R.string.rf_progress_other), 1, ctx.getString(R.string.rf_opening, name)) { eng, _ -> eng.remoteOpen(node, r, p) }
    }

    val shown by remember(lister.entries.size, lister.loaded, sortKey, asc, query) {
        derivedStateOf { RemoteFilesPlan.filter(RemoteFilesPlan.sort(lister.entries.toList(), sortKey, asc), query) }
    }
    val atHome = lister.root.isEmpty()
    val picked = shown.filter { it.name in selected }
    // Searching hides items: the hidden ones leave the selection, so the
    // count, Select all and the actions all mean what's on screen.
    LaunchedEffect(query) { if (selected.isNotEmpty()) selected = selected.filterTo(HashSet()) { n -> shown.any { it.name == n } } }
    val titleText = when {
        selectMode -> ctx.getString(R.string.rf_n_selected, picked.size)
        atHome -> ctx.getString(R.string.rf_title, name)
        else -> RemoteFilesPlan.crumbs(lister.root, lister.path).last().label ?: name
    }
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(searching) { if (searching) runCatching { searchFocus.requestFocus() } }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // --- top bar ---
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (selectMode) {
                    IconButton(onClick = { clearSelection() }) { LIcon(R.drawable.ic_lucide_x, T.text, 24.dp, stringResource(R.string.rf_close_select)) }
                } else {
                    IconButton(onClick = { if (up != null) go(up.first, up.second) else onBack() }) {
                        LIcon(R.drawable.ic_lucide_arrow_left, T.text, 24.dp, stringResource(R.string.back))
                    }
                }
                Text(
                    titleText, Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, color = T.text, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (selectMode) {
                    IconButton(onClick = { selected = if (picked.size == shown.size) emptySet() else shown.map { it.name }.toSet() }) {
                        LIcon(R.drawable.ic_lucide_square_check, T.text, 24.dp, stringResource(R.string.rf_select_all))
                    }
                } else if (!atHome) {
                    IconButton(onClick = { searching = !searching; if (!searching) query = "" }) {
                        LIcon(R.drawable.ic_lucide_search, if (searching) T.accentFg else T.text, 24.dp, stringResource(R.string.rf_search))
                    }
                    Box {
                        IconButton(onClick = { sortMenu = true }) { LIcon(R.drawable.ic_lucide_arrow_up_down, T.text, 24.dp, stringResource(R.string.rf_sort)) }
                        DropdownMenu(sortMenu, onDismissRequest = { sortMenu = false }, containerColor = T.bar) {
                            for ((k, label) in listOf(SortKey.Name to R.string.rf_sort_name, SortKey.Date to R.string.rf_sort_date, SortKey.Size to R.string.rf_sort_size)) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(label), color = T.text) },
                                    leadingIcon = { if (sortKey == k) LIcon(R.drawable.ic_lucide_check, T.accentFg, 20.dp) else Box(Modifier.padding(10.dp)) },
                                    onClick = { sortKey = k; prefs.edit().putString("rf_sort", k.name).apply(); sortMenu = false },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(if (asc) R.string.rf_sort_asc else R.string.rf_sort_desc), color = T.text) },
                                leadingIcon = { LIcon(if (asc) R.drawable.ic_lucide_arrow_up else R.drawable.ic_lucide_arrow_down, T.text2, 20.dp) },
                                onClick = { asc = !asc; prefs.edit().putBoolean("rf_asc", asc).apply(); sortMenu = false },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.rf_refresh), color = T.text) },
                                leadingIcon = { LIcon(R.drawable.ic_lucide_refresh_cw, T.text2, 20.dp) },
                                onClick = { sortMenu = false; lister.reload(scope) },
                            )
                        }
                    }
                    IconButton(onClick = { grid = !grid; prefs.edit().putBoolean("rf_grid", grid).apply() }) {
                        LIcon(
                            if (grid) R.drawable.ic_lucide_list else R.drawable.ic_lucide_layout_grid, T.text, 24.dp,
                            stringResource(if (grid) R.string.rf_view_list else R.string.rf_view_grid),
                        )
                    }
                    // An explicit Select: a TV remote has no long press.
                    IconButton(onClick = { selectMode = true }) { LIcon(R.drawable.ic_lucide_square_check, T.text, 24.dp, stringResource(R.string.rf_select)) }
                } else {
                    IconButton(onClick = { lister.reload(scope) }) { LIcon(R.drawable.ic_lucide_refresh_cw, T.text, 24.dp, stringResource(R.string.rf_refresh)) }
                }
            }
            if (searching && !atHome) {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Field(query, { query = it }, stringResource(R.string.rf_search), Modifier.focusRequester(searchFocus))
                }
            }
            if (!atHome) Breadcrumb(name, lister.root, lister.path) { r, p -> go(r, p) }
            prog?.let { p ->
                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Muted(if (p.total > 1) "${p.label} ${p.done + 1}/${p.total}" else p.label, Modifier.announce())
                    if (p.total > 1) {
                        LinearProgressIndicator(progress = { p.done.toFloat() / p.total }, Modifier.fillMaxWidth().progressInfo(p.label, p.done.toFloat() / p.total), color = T.accent, trackColor = T.surface2)
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = T.accent, trackColor = T.surface2)
                    }
                }
            }
            // Refreshing with the old rows still up: say it's on its way.
            if (lister.waiting && lister.entries.isNotEmpty() && prog == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = T.accent, trackColor = T.surface2)
            }
            if (st != null && !canChange) Muted(stringResource(R.string.rf_needs_update, name), Modifier.padding(horizontal = 16.dp, vertical = 4.dp))

            // --- the content ---
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (atHome) {
                    HomeView(
                        name = name, st = st, lister = lister, shortcuts = RemoteFilesPlan.shortcuts(roots, storageTop),
                        onOpen = { r, p -> go(r, p) },
                        onFullAccess = {
                            scope.launch {
                                try {
                                    Core.runAction(node, "storage_access")
                                    if (Core.deviceStatus[node]?.storageFull == true) lister.load(scope, "", "")
                                    else toast(ctx.getString(R.string.browse_full_asked, name))
                                } catch (e: Exception) { toast(friendlyError(e)) }
                            }
                        },
                    )
                } else if (shown.isEmpty()) {
                    EmptyState(lister, query.isNotBlank())
                } else {
                    val itemContent: @Composable (RemoteFile) -> Unit = { e ->
                        val isSel = e.name in selected
                        val tap = {
                            when {
                                selectMode -> selected = if (isSel) selected - e.name else selected + e.name
                                e.dir -> go(lister.root, full(e))
                                // A picture, video, song, PDF or text: a tap previews it.
                                FilePreview.canPreview(e.name, e.size) -> preview(e)
                                else -> menuFor = e.name
                            }
                        }
                        val long = { selectMode = true; selected = selected + e.name }
                        Box {
                            if (grid) GridCell(e, selectMode, isSel, tap, long) else ListRow(e, selectMode, isSel, tap, long, ctx) {
                                menuFor = e.name
                            }
                            DropdownMenu(menuFor == e.name && !selectMode, onDismissRequest = { menuFor = null }, containerColor = T.bar) {
                                @Composable
                                fun Item(icon: Int, label: Int, onClick: () -> Unit) = DropdownMenuItem(
                                    text = { Text(stringResource(label, name), color = T.text) },
                                    leadingIcon = { LIcon(icon, T.text2, 20.dp) },
                                    onClick = { menuFor = null; onClick() },
                                )
                                if (!e.dir) {
                                    if (FilePreview.kindOf(e.name) != FilePreview.Kind.None) Item(R.drawable.ic_lucide_eye, R.string.rf_preview) { preview(e) }
                                    if (canChange) Item(R.drawable.ic_lucide_external_link, R.string.rf_open_there) { openThere(e) }
                                    Item(R.drawable.ic_lucide_download, R.string.rf_download) { download(listOf(e)) }
                                }
                                if (canChange) {
                                    Item(R.drawable.ic_lucide_pencil, R.string.rf_rename) { ask = Ask.Rename(e) }
                                    Item(R.drawable.ic_lucide_folder_input, R.string.rf_move) { toClip(listOf(e), true) }
                                    Item(R.drawable.ic_lucide_copy, R.string.rf_copy) { toClip(listOf(e), false) }
                                    Item(R.drawable.ic_lucide_trash_2, R.string.rf_delete) { ask = Ask.Delete(listOf(e)) }
                                }
                            }
                        }
                    }
                    val (listState, gridState) = places.getOrPut(lister.root + "\n" + lister.path) { LazyListState() to LazyGridState() }
                    if (grid) {
                        LazyVerticalGrid(
                            GridCells.Adaptive(104.dp), Modifier.fillMaxSize(), state = gridState,
                            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 88.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            gridItems(shown, key = { it.name }) { itemContent(it) }
                            lister.next?.let { n ->
                                item(span = { GridItemSpan(maxLineSpan) }) { GhostButton(stringResource(R.string.browse_more), { lister.load(scope, lister.root, lister.path, n) }) }
                            }
                            lister.error?.let { err ->
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Muted(rawError(err), Modifier.announce())
                                        GhostButton(stringResource(R.string.rf_try_again), { lister.reload(scope) })
                                    }
                                }
                            }
                        }
                    } else {
                        LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            items(shown, key = { it.name }) { itemContent(it) }
                            lister.next?.let { n ->
                                item { GhostButton(stringResource(R.string.browse_more), { lister.load(scope, lister.root, lister.path, n) }) }
                            }
                            lister.error?.let { err ->
                                item {
                                    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Muted(rawError(err), Modifier.announce())
                                        GhostButton(stringResource(R.string.rf_try_again), { lister.reload(scope) })
                                    }
                                }
                            }
                        }
                    }
                }
                // + : New folder, Upload here.
                if (!atHome && canChange && !selectMode && clip == null) {
                    Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                        FloatingActionButton(onClick = { fabMenu = true }, containerColor = T.accent, contentColor = T.onPrimary) {
                            LIcon(R.drawable.ic_lucide_plus, T.onPrimary, 24.dp, stringResource(R.string.rf_add))
                        }
                        DropdownMenu(fabMenu, onDismissRequest = { fabMenu = false }, containerColor = T.bar) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.rf_new_folder), color = T.text) },
                                leadingIcon = { LIcon(R.drawable.ic_lucide_folder_plus, T.text2, 20.dp) },
                                onClick = { fabMenu = false; ask = Ask.NewFolder },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.rf_upload), color = T.text) },
                                leadingIcon = { LIcon(R.drawable.ic_lucide_upload, T.text2, 20.dp) },
                                onClick = { fabMenu = false; picker.launch(arrayOf("*/*")) },
                            )
                        }
                    }
                }
            }

            // --- bottom bars ---
            val c = clip
            if (selectMode && selected.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().background(T.bar).padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceAround) {
                    // Download first: it is why most people browse another device.
                    BarButton(R.drawable.ic_lucide_download, R.string.rf_download, Modifier.weight(1f)) { val l = picked; clearSelection(); download(l) }
                    if (canChange) {
                        BarButton(R.drawable.ic_lucide_copy, R.string.rf_copy, Modifier.weight(1f)) { toClip(picked, false) }
                        BarButton(R.drawable.ic_lucide_folder_input, R.string.rf_move, Modifier.weight(1f)) { toClip(picked, true) }
                        if (picked.size == 1) BarButton(R.drawable.ic_lucide_pencil, R.string.rf_rename, Modifier.weight(1f)) { ask = Ask.Rename(picked[0]) }
                        BarButton(R.drawable.ic_lucide_trash_2, R.string.rf_delete, Modifier.weight(1f)) { ask = Ask.Delete(picked) }
                    }
                    if (canChange && picked.size == 1 && !picked[0].dir) Box(Modifier.weight(1f)) {
                        BarButton(R.drawable.ic_lucide_ellipsis_vertical, R.string.rf_more, Modifier.fillMaxWidth()) { moreMenu = true }
                        DropdownMenu(moreMenu, onDismissRequest = { moreMenu = false }, containerColor = T.bar) {
                            if (canChange && picked.size == 1 && !picked[0].dir) DropdownMenuItem(
                                text = { Text(stringResource(R.string.rf_open_there, name), color = T.text) },
                                leadingIcon = { LIcon(R.drawable.ic_lucide_external_link, T.text2, 20.dp) },
                                onClick = { moreMenu = false; val e = picked[0]; clearSelection(); openThere(e) },
                            )
                        }
                    }
                }
            } else if (c != null) {
                val fits = !atHome && RemoteFilesPlan.canPaste(c.move, c.root, c.items, lister.root, lister.path)
                Column(Modifier.fillMaxWidth().background(T.bar).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val what = if (c.items.size == 1) RemoteFilesPlan.nameOf(c.items[0].first) else count(c.items.size)
                    Text(
                        stringResource(if (c.move) R.string.rf_clip_move else R.string.rf_clip_copy, what),
                        style = MaterialTheme.typography.bodyMedium, color = T.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GhostButton(stringResource(R.string.cancel), { clip = null }, Modifier.weight(1f))
                        PrimaryButton(stringResource(R.string.rf_paste), {
                            clip = null
                            val (r, p) = lister.root to lister.path
                            if (c.move) {
                                runAll(ctx.getString(R.string.rf_progress_move), c.items.size, ctx.getString(R.string.rf_moved)) { eng, i -> eng.remoteMove(node, c.root, c.items[i].first, r, p) }
                            } else {
                                runAll(ctx.getString(R.string.rf_progress_copy), c.items.size, ctx.getString(R.string.rf_copied)) { eng, i -> eng.remoteCopy(node, c.root, c.items[i].first, r, p) }
                            }
                        }, Modifier.weight(1f), enabled = fits && !busy)
                    }
                }
            }
        }
    }

    when (val a = ask) {
        is Ask.Rename -> NameDialog(
            title = stringResource(R.string.rf_rename), label = stringResource(R.string.rf_new_name), initial = a.e.name,
            confirm = stringResource(R.string.rf_save), onDismiss = { ask = null },
        ) { newName ->
            ask = null
            val (r, p) = lister.root to full(a.e)
            clearSelection()
            runAll(ctx.getString(R.string.rf_progress_other), 1, ctx.getString(R.string.rf_renamed)) { eng, _ -> eng.remoteRename(node, r, p, newName) }
        }
        Ask.NewFolder -> NameDialog(
            title = stringResource(R.string.rf_new_folder), label = stringResource(R.string.rf_folder_name), initial = "",
            confirm = stringResource(R.string.rf_create), onDismiss = { ask = null },
        ) { newName ->
            ask = null
            val (r, p) = lister.root to lister.path
            runAll(ctx.getString(R.string.rf_progress_other), 1, ctx.getString(R.string.rf_created)) { eng, _ -> eng.remoteMkdir(node, r, p, newName) }
        }
        is Ask.Delete -> {
            val one = a.items.singleOrNull()
            AlertDialog(
                onDismissRequest = { ask = null },
                containerColor = T.bar,
                title = { Text(if (one != null) stringResource(R.string.rf_delete_title, one.name) else stringResource(R.string.rf_delete_many_title, a.items.size), color = T.text) },
                text = {
                    Text(
                        when {
                            one == null -> stringResource(R.string.rf_delete_many_body, name)
                            one.dir -> stringResource(R.string.rf_delete_folder_body, name)
                            else -> stringResource(R.string.rf_delete_file_body, name)
                        },
                        color = T.text,
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        ask = null
                        val r = lister.root
                        val targets = a.items.map { full(it) to it.dir }
                        clearSelection()
                        // A folder goes with what's in it only because of this confirmation.
                        runAll(ctx.getString(R.string.rf_progress_delete), targets.size, ctx.getString(R.string.rf_deleted, one?.name ?: count(targets.size))) { eng, i ->
                            eng.remoteDelete(node, r, targets[i].first, targets[i].second)
                        }
                    }) { Text(stringResource(R.string.rf_delete), color = T.danger) }
                },
                dismissButton = { TextButton(onClick = { ask = null }) { Text(stringResource(R.string.cancel), color = T.text) } },
            )
        }
        null -> {}
    }
}

/** Storage card, then the coloured shortcuts and each shared folder. */
@Composable
private fun HomeView(
    name: String, st: com.mydomain.android.core.DeviceStatus?, lister: Lister,
    shortcuts: List<RemoteFilesPlan.Shortcut>, onOpen: (String, String) -> Unit, onFullAccess: () -> Unit,
) {
    val ctx = LocalContext.current
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            SoftCard(padding = PaddingValues(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    IconBubble(R.drawable.ic_lucide_hard_drive, Hue.Blue, 36.dp)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.rf_storage), style = MaterialTheme.typography.titleMedium, color = T.text)
                        val total = st?.storageTotal
                        val free = st?.storageFree
                        if (total != null && free != null && total > 0) {
                            Muted(
                                stringResource(
                                    R.string.rf_storage_used,
                                    Formatter.formatShortFileSize(ctx, total - free.coerceIn(0, total)),
                                    Formatter.formatShortFileSize(ctx, total),
                                ),
                            )
                        } else {
                            Muted(name)
                        }
                    }
                }
                val used = RemoteFilesPlan.usedPercent(st?.storageFree, st?.storageTotal)
                if (used != null) {
                    LinearProgressIndicator(
                        progress = { used / 100f },
                        modifier = Modifier.fillMaxWidth().progressInfo(stringResource(R.string.rf_storage), used / 100f),
                        color = T.accent, trackColor = T.surface2,
                    )
                }
            }
        }
        if (st?.storageFull == false && "storage_access" in st.actions) {
            item {
                SoftButton(stringResource(R.string.browse_full_ask), onFullAccess, Modifier.fillMaxWidth(), icon = R.drawable.ic_lucide_folder)
            }
        }
        if (lister.waiting && lister.entries.isEmpty()) item { Muted(stringResource(R.string.browse_loading), Modifier.announce()) }
        lister.error?.let { e -> item { Muted(rawError(e), Modifier.announce()) } }
        if (!lister.waiting && lister.error == null && lister.entries.isEmpty()) {
            item { EmptyState(lister, false) }
        }
        if (shortcuts.isNotEmpty()) {
            val tiles = shortcuts.map { s ->
                val (icon, h, label) = when (s.category) {
                    Category.Downloads -> Triple(R.drawable.ic_lucide_download, Hue.Blue, R.string.rf_cat_downloads)
                    Category.Images -> Triple(R.drawable.ic_lucide_image, Hue.Violet, R.string.rf_cat_images)
                    Category.Videos -> Triple(R.drawable.ic_lucide_video, Hue.Red, R.string.rf_cat_videos)
                    Category.Audio -> Triple(R.drawable.ic_lucide_music, Hue.Amber, R.string.rf_cat_audio)
                    Category.Documents -> Triple(R.drawable.ic_lucide_file_text, Hue.Green, R.string.rf_cat_documents)
                }
                Triple(Triple(icon, h, ctx.getString(label)), s.root, s.path)
            }
            // Three to a line, so home fits without scrolling.
            tiles.chunked(3).forEach { row ->
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { (look, r, p) -> HomeTile(look.first, look.second, look.third, Modifier.weight(1f)) { onOpen(r, p) } }
                        repeat(3 - row.size) { Box(Modifier.weight(1f)) {} }
                    }
                }
            }
        }
        if (lister.entries.isNotEmpty()) {
            item { SectionTitle(stringResource(R.string.rf_shared_folders)) }
            lister.entries.chunked(3).forEach { row ->
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { e -> HomeTile(R.drawable.ic_lucide_folder, Hue.Cyan, e.name, Modifier.weight(1f)) { onOpen(e.name, "") } }
                        repeat(3 - row.size) { Box(Modifier.weight(1f)) {} }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeTile(icon: Int, h: Hue, label: String, modifier: Modifier, onClick: () -> Unit) {
    SoftCard(modifier, onClick = onClick, padding = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            IconBubble(icon, h, 36.dp)
            Text(label, style = MaterialTheme.typography.labelLarge, color = T.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Nothing to show: empty folder, no matches, or why it can't be read. */
@Composable
private fun EmptyState(lister: Lister, searching: Boolean) {
    if (lister.waiting && lister.entries.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Muted(stringResource(R.string.browse_loading), Modifier.announce()) }
        return
    }
    val err = lister.error
    val (icon, text) = when {
        err != null -> R.drawable.ic_lucide_triangle_alert to rawError(err)
        searching -> R.drawable.ic_lucide_search to stringResource(R.string.rf_no_matches)
        lister.root.isEmpty() -> R.drawable.ic_lucide_hard_drive to stringResource(R.string.browse_none_shared)
        else -> R.drawable.ic_lucide_folder_open to stringResource(R.string.browse_empty)
    }
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LIcon(icon, T.text3, 48.dp)
        Muted(text, Modifier.announce(), center = true)
    }
}

private fun iconOf(k: Kind): Pair<Int, Hue> = when (k) {
    Kind.Folder -> R.drawable.ic_lucide_folder to Hue.Cyan
    Kind.Image -> R.drawable.ic_lucide_image to Hue.Violet
    Kind.Video -> R.drawable.ic_lucide_video to Hue.Red
    Kind.Audio -> R.drawable.ic_lucide_music to Hue.Amber
    Kind.Document -> R.drawable.ic_lucide_file_text to Hue.Green
    Kind.Archive -> R.drawable.ic_lucide_archive to Hue.Blue
    Kind.Other -> R.drawable.ic_lucide_file to Hue.Muted
}

@Composable
private fun SelBox(selected: Boolean) {
    Checkbox(
        selected, onCheckedChange = null,
        colors = CheckboxDefaults.colors(checkedColor = T.accent, checkmarkColor = T.onPrimary, uncheckedColor = T.controlBorder),
    )
}

/** A row: type-coloured icon, name, "size · date"; long press selects. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListRow(
    e: RemoteFile, selecting: Boolean, selected: Boolean, tap: () -> Unit, long: () -> Unit, ctx: Context, menu: () -> Unit,
) {
    val (icon, h) = iconOf(RemoteFilesPlan.kindOf(e.name, e.dir))
    val sub = if (e.dir) "" else listOf(
        Formatter.formatShortFileSize(ctx, e.size),
        if (e.modified > 0) DateUtils.getRelativeTimeSpanString(e.modified * 1000).toString() else "",
    ).filter { it.isNotEmpty() }.joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .semantics(mergeDescendants = true) { if (selecting) stateDescription = ctx.getString(if (selected) R.string.rf_state_selected else R.string.rf_state_not_selected) }
            .combinedClickable(role = Role.Button, onClick = tap, onLongClick = long)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) { SelBox(selected); Box(Modifier.padding(start = 8.dp)) {} }
        IconBubble(icon, h, 40.dp)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(e.name, style = MaterialTheme.typography.bodyMedium, color = T.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Muted(sub)
        }
        if (!selecting) {
            IconButton(onClick = menu) { LIcon(R.drawable.ic_lucide_ellipsis_vertical, T.text, 24.dp, stringResource(R.string.rf_item_menu, e.name)) }
        }
    }
}

/** A grid cell: a big icon over the name. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridCell(e: RemoteFile, selecting: Boolean, selected: Boolean, tap: () -> Unit, long: () -> Unit) {
    val ctx = LocalContext.current
    val (icon, h) = iconOf(RemoteFilesPlan.kindOf(e.name, e.dir))
    Column(
        Modifier.fillMaxWidth().heightIn(min = 104.dp)
            .semantics(mergeDescendants = true) { if (selecting) stateDescription = ctx.getString(if (selected) R.string.rf_state_selected else R.string.rf_state_not_selected) }
            .combinedClickable(role = Role.Button, onClick = tap, onLongClick = long)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box {
            IconBubble(icon, h, 56.dp)
            if (selecting) Box(Modifier.align(Alignment.TopEnd)) { SelBox(selected) }
        }
        Text(e.name, style = MaterialTheme.typography.bodySmall, color = T.text, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

/** An icon over its label, in the bottom bar. */
@Composable
private fun BarButton(icon: Int, label: Int, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        LIcon(icon, T.text, 22.dp)
        Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = T.text2, maxLines = 1)
    }
}

/** A device's reason for no listing, in plain words where we know it. */
@Composable
private fun rawError(raw: String): String {
    val r = raw.lowercase()
    return when {
        "not shared" in r -> stringResource(R.string.browse_err_not_shared)
        "not found" in r || "missing" in r -> stringResource(R.string.browse_err_missing)
        "permission" in r || "can't read" in r -> stringResource(R.string.browse_err_access)
        else -> raw
    }
}

/** Device > folder > folder: scrolls sideways; tap a step to go there. */
@Composable
private fun Breadcrumb(name: String, root: String, path: String, go: (String, String) -> Unit) {
    val crumbs = RemoteFilesPlan.crumbs(root, path)
    val scroll = rememberScrollState()
    LaunchedEffect(crumbs.size) { scroll.animateScrollTo(scroll.maxValue) }
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        crumbs.forEachIndexed { i, c ->
            val last = i == crumbs.lastIndex
            if (i > 0) LIcon(R.drawable.ic_lucide_chevron_right, T.text3, 16.dp)
            Box(
                Modifier.heightIn(min = 48.dp).clickable(enabled = !last, role = Role.Button) { go(c.root, c.path) }.padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(c.label ?: name, style = MaterialTheme.typography.bodyMedium, color = if (last) T.text else T.accentFg)
            }
        }
    }
}

/** A name to type: Rename and New folder. */
@Composable
private fun NameDialog(
    title: String, label: String, initial: String, confirm: String,
    onDismiss: () -> Unit, onDone: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    val ok = RemoteFilesPlan.validName(text) && text != initial
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = T.bar,
        title = { Text(title, color = T.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field(text, { text = it }, label, onDone = { if (ok) onDone(text) })
                if (text.isNotEmpty() && !RemoteFilesPlan.validName(text)) {
                    Text(stringResource(R.string.rf_err_name), Modifier.announce(), style = MaterialTheme.typography.bodySmall, color = T.warning)
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDone(text) }, enabled = ok) { Text(confirm, color = if (ok) T.accentFg else T.text3) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = T.text) } },
    )
}

/** The switch for "phone" on a device's page: whether that device may
 *  read this phone's texts, call history and contacts and send texts from
 *  it (off until allowed; asked the first time it wants them). */
@Composable
fun PhoneAllowTile(node: String, name: String) {
    val toast = LocalToast.current
    val failed = stringResource(R.string.error_generic)
    var allowed by remember(node) { mutableStateOf(com.mydomain.android.PeerPerms.phoneAllowedAlways(node)) }
    Tile(title = stringResource(R.string.perm_phone_title)) {
        SwitchRow(stringResource(R.string.perm_phone_switch, name), allowed, hint = stringResource(R.string.perm_phone_hint, name)) { on ->
            if (com.mydomain.android.PeerPerms.setPhoneAllowed(node, on)) allowed = on else toast(failed)
        }
        // Android's own permissions are a second yes: show them, and a way to give them here.
        val ctx = LocalContext.current
        var status by remember { mutableStateOf(com.mydomain.android.PhoneData.status(ctx)) }
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            status = com.mydomain.android.PhoneData.status(ctx)
            if (r.values.any { it }) {
                com.mydomain.android.PhoneData.watch(ctx)
                com.mydomain.android.core.AppScope.bg("phone data allowed") { Core.engine()?.phoneDataChanged() }
            } else if (r.isNotEmpty()) {
                // Denied for good: no prompt shows any more; App info instead.
                (ctx as? android.app.Activity)?.let { act ->
                    if (r.keys.none { act.shouldShowRequestPermissionRationale(it) }) {
                        android.widget.Toast.makeText(ctx, R.string.phone_allow_in_app_info, android.widget.Toast.LENGTH_LONG).show()
                        openOrSay(ctx, android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${ctx.packageName}")))
                    }
                }
            }
        }
        // A change made in Android's settings shows without leaving this page.
        LaunchedEffect(Unit) {
            while (true) {
                status = com.mydomain.android.PhoneData.status(ctx)
                delay(2000)
            }
        }
        Text(stringResource(R.string.phone_perm_head), style = MaterialTheme.typography.bodySmall, color = T.text2)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            status.forEach { (label, ok) ->
                val name = stringResource(label)
                val said = stringResource(if (ok) R.string.phone_perm_yes else R.string.phone_perm_no, name)
                Text(
                    (if (ok) "\u2713 " else "\u2715 ") + name,
                    Modifier.semantics { contentDescription = said },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (ok) T.success else T.warning,
                )
            }
        }
        if (status.any { !it.second }) {
            SoftButton(stringResource(R.string.phone_perm_allow), { ask.launch(com.mydomain.android.PhoneData.permissions()) })
        }
        Text(stringResource(R.string.phone_perm_note), style = MaterialTheme.typography.bodySmall, color = T.text3)
    }
}

/** The switch for "change files" on a device's page: whether that device
 *  may delete, rename, move, copy, upload and open files in the folders
 *  this one shares (off until allowed). */
@Composable
fun FilesAllowTile(node: String, name: String) {
    val toast = LocalToast.current
    val failed = stringResource(R.string.error_generic)
    var allowed by remember(node) { mutableStateOf(com.mydomain.android.PeerPerms.filesAllowed(node)) }
    Tile(title = stringResource(R.string.perm_files_title)) {
        SwitchRow(stringResource(R.string.perm_files_switch, name), allowed, hint = stringResource(R.string.perm_files_hint, name)) { on ->
            if (com.mydomain.android.PeerPerms.setFilesAllowed(node, on)) allowed = on else toast(failed)
        }
    }
}
