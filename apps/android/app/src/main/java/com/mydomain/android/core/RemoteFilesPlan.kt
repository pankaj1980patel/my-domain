package com.mydomain.android.core

/**
 * The plain logic of the remote file manager (`RemoteFilesScreen`): paths
 * inside another device's shared folders, the breadcrumb, which folders a
 * move or copy may go to, and what a device's reason means. Tested on the
 * JVM. The device checks everything again (mdcore `features::fsops`):
 * this only keeps the screen from asking for what can't work.
 */
object RemoteFilesPlan {
    /** One step of the breadcrumb: [label] null is the device's list of
     *  shared folders; [root] and [path] are where tapping it goes. */
    data class Crumb(val label: String?, val root: String, val path: String)

    /** Device ▸ shared folder ▸ each folder down to [path]. */
    fun crumbs(root: String, path: String): List<Crumb> {
        val out = mutableListOf(Crumb(null, "", ""))
        if (root.isEmpty()) return out
        out += Crumb(root, root, "")
        var at = ""
        for (part in path.split('/').filter { it.isNotEmpty() }) {
            at = child(at, part)
            out += Crumb(part, root, at)
        }
        return out
    }

    fun child(path: String, name: String): String = if (path.isEmpty()) name else "$path/$name"

    fun parent(path: String): String = path.substringBeforeLast('/', "")

    /** Where Up goes from [root]/[path]: the folder above, else the list
     *  of shared folders. */
    fun up(root: String, path: String): Pair<String, String>? = when {
        root.isEmpty() -> null
        path.isEmpty() -> "" to ""
        else -> root to parent(path)
    }

    /** A name for something new (a rename, a new folder): what the device
     *  accepts: plain, not hidden, none of `/ \ : * ? " < > |`. */
    fun validName(name: String): Boolean {
        if (name.isEmpty() || name != name.trim() || name.length > 200 || name.startsWith('.') || name.endsWith('.')) return false
        return name.none { it.isISOControl() || it in "/\\:*?\"<>|" }
    }

    /** Can [src] (in [srcRoot], a folder if [srcIsDir]) go into the folder
     *  [destRoot]/[destPath]? Not into itself or below itself, and not where
     *  it already is. */
    fun canMoveInto(srcRoot: String, srcPath: String, srcIsDir: Boolean, destRoot: String, destPath: String): Boolean {
        if (destRoot.isEmpty()) return false
        if (srcIsDir && destRoot == srcRoot && (destPath == srcPath || destPath.startsWith("$srcPath/"))) return false
        return !(destRoot == srcRoot && destPath == parent(srcPath))
    }

    /** Copy into the folder it's in is allowed (the device numbers the
     *  copy); otherwise the same rule as a move. */
    fun canCopyInto(srcRoot: String, srcPath: String, srcIsDir: Boolean, destRoot: String, destPath: String): Boolean {
        if (destRoot.isEmpty()) return false
        return !(srcIsDir && destRoot == srcRoot && (destPath == srcPath || destPath.startsWith("$srcPath/")))
    }

    /** Folders first, then by name. */
    fun sorted(entries: List<RemoteFile>): List<RemoteFile> =
        entries.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))

    /** What a device's reason (or the core's) means. */
    enum class Reason { NotAllowed, Taken, NotEmpty, NotFound, NotShared, BadName, Itself, Access, NotOpenable, Busy, HasShare, Other }

    fun reasonOf(raw: String?): Reason {
        val r = (raw ?: return Reason.Other).lowercase()
        return when {
            r == "not_allowed" || "not allowed" in r -> Reason.NotAllowed
            // The core's codes: a program or script (never opened from
            // afar), too many at once, a shared folder inside this one.
            r == "not_openable" -> Reason.NotOpenable
            r == "busy" -> Reason.Busy
            "shared folder is inside" in r -> Reason.HasShare
            "name is taken" in r || "already exists" in r -> Reason.Taken
            "isn't empty" in r -> Reason.NotEmpty
            "isn't shared" in r -> Reason.NotShared
            "name isn't allowed" in r -> Reason.BadName
            "into itself" in r -> Reason.Itself
            "not found" in r || "missing" in r -> Reason.NotFound
            "permission denied" in r || "can't read" in r || "couldn't do that" in r -> Reason.Access
            else -> Reason.Other
        }
    }

    // --- file manager view: kinds, sort, search, home categories ------------------

    /** What a file is, for its colour and icon. */
    enum class Kind { Folder, Image, Video, Audio, Document, Archive, Other }

    private val IMAGE = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "svg", "avif", "raw", "dng")
    private val VIDEO = setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv", "wmv")
    private val AUDIO = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma", "amr", "mid")
    private val DOCUMENT = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "rtf", "odt", "ods", "epub", "json", "xml", "html")
    private val ARCHIVE = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "apk", "iso", "dmg")

    fun kindOf(name: String, dir: Boolean): Kind {
        if (dir) return Kind.Folder
        return when (name.substringAfterLast('.', "").lowercase()) {
            in IMAGE -> Kind.Image
            in VIDEO -> Kind.Video
            in AUDIO -> Kind.Audio
            in DOCUMENT -> Kind.Document
            in ARCHIVE -> Kind.Archive
            else -> Kind.Other
        }
    }

    enum class SortKey { Name, Date, Size }

    /** Folders first always, then by [key] ([asc]: smallest, oldest or A
     *  first); ties by name. */
    fun sort(entries: List<RemoteFile>, key: SortKey, asc: Boolean): List<RemoteFile> {
        val byName = compareBy<RemoteFile> { it.name.lowercase() }
        val main: Comparator<RemoteFile> = when (key) {
            SortKey.Name -> byName
            SortKey.Date -> compareBy<RemoteFile> { it.modified }.then(byName)
            // A folder has no size: by name among themselves.
            SortKey.Size -> compareBy<RemoteFile> { it.size }.then(byName)
        }
        val dirs = entries.filter { it.dir }.sortedWith(if (key == SortKey.Name && !asc) main.reversed() else byName)
        val files = entries.filter { !it.dir }.sortedWith(if (asc) main else main.reversed())
        return dirs + files
    }

    /** What [query] leaves of [entries]: names containing it, ignoring case. */
    fun filter(entries: List<RemoteFile>, query: String): List<RemoteFile> {
        val q = query.trim().lowercase()
        return if (q.isEmpty()) entries else entries.filter { q in it.name.lowercase() }
    }

    /** Whether everything in [items] (path, is a folder) can be pasted into
     *  [destRoot]/[destPath] from [srcRoot]. */
    fun canPaste(move: Boolean, srcRoot: String, items: List<Pair<String, Boolean>>, destRoot: String, destPath: String): Boolean =
        items.isNotEmpty() && items.all { (path, dir) ->
            if (move) canMoveInto(srcRoot, path, dir, destRoot, destPath) else canCopyInto(srcRoot, path, dir, destRoot, destPath)
        }

    /** The home view's coloured shortcuts. */
    enum class Category { Downloads, Images, Videos, Audio, Documents }

    data class Shortcut(val category: Category, val root: String, val path: String)

    /** Which shortcuts a device offers, from the shared folders it lists
     *  ([roots]) and, if it shares its whole storage, the folders at the top
     *  of it ([storageTop], null while unknown): a shortcut whose folder
     *  isn't there is left out. */
    fun shortcuts(roots: Set<String>, storageTop: Set<String>?): List<Shortcut> {
        val whole = wholeRoot(roots)
        fun find(vararg names: String): Pair<String, String>? {
            for (n in names) if (n in roots) return n to ""
            if (whole != null && storageTop != null) {
                for (n in names) {
                    val hit = storageTop.firstOrNull { it.equals(n, ignoreCase = true) }
                    if (hit != null) return whole to hit
                }
            }
            return null
        }
        return listOfNotNull(
            (find("Downloads", "Download") ?: find("my-domain"))?.let { Shortcut(Category.Downloads, it.first, it.second) },
            find("Pictures", "Images")?.let { Shortcut(Category.Images, it.first, it.second) },
            find("Videos", "Movies")?.let { Shortcut(Category.Videos, it.first, it.second) },
            find("Music", "Audio")?.let { Shortcut(Category.Audio, it.first, it.second) },
            find("Documents")?.let { Shortcut(Category.Documents, it.first, it.second) },
        )
    }

    /** The shared folder that is a device's whole storage: a phone's
     *  "Storage" (all files access) or a computer's "Home" (its user
     *  folder); null if it shares neither. */
    fun wholeRoot(roots: Set<String>): String? = listOf("Storage", "Home").firstOrNull { it in roots }

    /** Percent of [total] used, given [free] (null: not known). */
    fun usedPercent(free: Long?, total: Long?): Int? {
        if (free == null || total == null || total <= 0) return null
        return ((total - free.coerceIn(0, total)) * 100 / total).toInt()
    }

    /** The last part of a path. */
    fun nameOf(path: String): String = path.substringAfterLast('/')
}
