//! Changing files on another device: from a device's page (or a phone's
//! file manager) you delete, rename, make folders, move, copy, upload into
//! and open files in that device's shared folders (`features::browse`).
//!
//!   fs_op   { from, req, op, root, path, name?, to_root?, to_path?,
//!             recursive? }                      asker → device (reliable)
//!   fs_done { from, req, op, ok, error?, why? } device → asker (reliable)
//!
//! `op` is one of
//! - `delete`: remove `root`/`path`; a folder only with `recursive: true`
//!   (otherwise it must be empty),
//! - `rename`: `root`/`path` becomes `name` (same folder),
//! - `mkdir`: make folder `name` inside the folder `root`/`path`,
//! - `move`: `root`/`path` goes into the folder `to_root`/`to_path`,
//! - `copy`: the same, leaving the original (a taken name gets `(1)`),
//! - `open`: open the file with this device's default app for it (the host
//!   does: `CoreEvent::OpenFile`; the answer only says it was handed over).
//!
//! An upload is not a message of its own: it is the usual file transfer
//! (`features::files`) whose offer carries `"to": {"root", "path"}`, the
//! folder to put the file in; see [`upload_dest`].
//!
//! Safety, all on the device that owns the files:
//! - Nothing happens unless the asker is one of this device's devices and
//!   is allowed `Perm::Files` ("change files"), always or once. Otherwise
//!   `fs_done` says `not_allowed`, the asker gets `perm_refused` (if it
//!   reads it) and the owner is asked (`PermissionAsk`: Allow once /
//!   Always / Don't allow). An upload that isn't allowed is rejected
//!   (`not_allowed`, nothing is saved) and the owner is asked; the
//!   permission is checked again when the file has arrived.
//! - Every path is inside a shared folder: no `..`, no absolute paths, no
//!   hidden names, and a link is never followed or touched (the parent is
//!   resolved and must stay inside the shared folder; the item itself must
//!   not be a link). A shared folder itself can't be deleted, renamed or
//!   moved. New names are plain file names.
//! - Nothing is overwritten: a taken name is an error (copy numbers it).
//!   New files and folders are created exclusively; a rename or move of a
//!   file claims the new name with a hard link first (a folder, or a disk
//!   without links, is checked right before the rename: a tiny window
//!   remains there). Only what a call itself created is cleaned up.
//! - A move that has to copy (another disk, and only then) fails, leaving
//!   the original, if anything can't be copied (links, special files,
//!   unreadable entries); the original goes only after a complete copy.
//! - A shared folder, or a folder with another shared folder inside it,
//!   can't be deleted, renamed or moved.
//! - `open` refuses programs, scripts, installers and anything executable
//!   (`not_openable`): an upload plus an open would run code.
//! - An answer (`fs_done`) counts only for a request this device made, from
//!   the device it was made to.
//! - An `fs_op` with no usable request id (empty or over 64 characters) is
//!   dropped without an answer: there is no id to answer with, and a
//!   device built on this code never sends one. At most `MAX_OPS` run at
//!   once; more are answered `busy`.
//! - Nothing is done to a device that doesn't say `fsops` in its status
//!   (see [`supports`]): an older one would show the request as chat, or
//!   put an upload in its downloads.

use std::collections::HashMap;
use std::io::ErrorKind;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use parking_lot::Mutex;
use serde_json::{json, Value};

use crate::engine::NetCtx;
use crate::events::CoreEvent;
use crate::platform::Platform;

use super::perms::Perm;
use super::{ControlHandler, ControlMsg};

/// The status (and `addr_update`) flag: this device takes `fs_op` and
/// uploads into folders; and its version.
pub const FLAG: &str = "fsops";
const VERSION: u64 = 1;
/// The reason for a refusal (`fs_done.error` and `why`).
pub const NOT_ALLOWED: &str = "not_allowed";
/// A folder copy goes this deep at most (a loop that isn't a link).
const MAX_DEPTH: usize = 64;
/// File operations running at once (each has a thread).
const MAX_OPS: usize = 8;
/// Requests waiting for an answer, at most, and for how long.
const MAX_PENDING: usize = 1024;
const PENDING_FOR: Duration = Duration::from_secs(3600);
/// The reason for an open that is refused for what the file is.
pub const NOT_OPENABLE: &str = "not_openable";
/// The reason when too many operations run already.
pub const BUSY: &str = "busy";

#[derive(Default)]
pub struct FsOps {
    /// node → it says `fsops`.
    caps: Mutex<HashMap<String, bool>>,
    /// req → (the node it was asked of, when): what an `fs_done` may answer.
    pending: Mutex<HashMap<String, (String, Instant)>>,
    /// Operations running now (owner side).
    running: Arc<AtomicUsize>,
}

/// Counts one running operation; ends it when dropped.
struct Slot(Arc<AtomicUsize>);

impl Slot {
    fn take(n: &Arc<AtomicUsize>) -> Option<Slot> {
        if n.fetch_add(1, Ordering::AcqRel) >= MAX_OPS {
            n.fetch_sub(1, Ordering::AcqRel);
            return None;
        }
        Some(Slot(Arc::clone(n)))
    }
}

impl Drop for Slot {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn st<P: Platform>(ctx: &NetCtx<P>) -> &FsOps {
    &ctx.extras.fsops
}

// --- capability ---------------------------------------------------------------

/// Say in this device's status (and `addr_update`) that it takes file
/// operations.
pub fn extend_status<P: Platform>(_ctx: &NetCtx<P>, status: &mut Value) {
    status[FLAG] = VERSION.into();
}

/// `node` said (`flag`: the `fsops` of its status or `addr_update`) whether
/// it takes file operations. A status that leaves it out says it doesn't.
pub fn remember<P: Platform>(ctx: &NetCtx<P>, node: &str, flag: &Value) {
    if node.is_empty() {
        return;
    }
    let on = flag.as_u64().is_some_and(|v| v >= VERSION);
    st(ctx).caps.lock().insert(node.to_string(), on);
}

/// `node` takes file operations and uploads into folders.
pub fn supports<P: Platform>(ctx: &NetCtx<P>, node: &str) -> bool {
    st(ctx).caps.lock().get(node).copied().unwrap_or(false)
}

// --- paths ----------------------------------------------------------------------

/// A name for something new (a rename, a new folder): a plain file name,
/// not hidden, nothing that changes when it's cleaned.
pub fn valid_new_name(name: &str) -> bool {
    !name.is_empty() && !name.starts_with('.') && super::files::safe_name(name) == name
}

/// The canonical folder behind shared folder `root`.
fn base_of<P: Platform>(ctx: &NetCtx<P>, root: &str) -> Result<PathBuf, String> {
    let base = ctx
        .files
        .shared
        .lock()
        .iter()
        .find(|(name, _)| name == root)
        .map(|(_, p)| p.clone())
        .ok_or("that folder isn't shared")?;
    std::fs::canonicalize(&base).map_err(|_| "the shared folder is missing".to_string())
}

/// An existing folder inside shared folder `root` (the root itself for an
/// empty `path`), links followed but never out of the root.
fn dir_in<P: Platform>(ctx: &NetCtx<P>, root: &str, path: &str) -> Result<PathBuf, String> {
    let base = base_of(ctx, root)?;
    let parts = super::browse::path_parts(path).ok_or("not found")?;
    let mut full = base.clone();
    full.extend(parts);
    let real = std::fs::canonicalize(&full).map_err(|_| "not found".to_string())?;
    if !real.starts_with(&base)
        || super::browse::hidden_below(&base, &real)
        || super::browse::off_limits(&real)
    {
        return Err("not found".into());
    }
    if !real.is_dir() {
        return Err("not a folder".into());
    }
    Ok(real)
}

/// An existing file or folder inside shared folder `root`: its parent is
/// resolved (and must stay inside), the item itself must not be a link.
/// Never the shared folder itself.
fn item_in<P: Platform>(ctx: &NetCtx<P>, root: &str, path: &str) -> Result<PathBuf, String> {
    let base = base_of(ctx, root)?;
    let parts = super::browse::path_parts(path).ok_or("not found")?;
    let Some((last, dirs)) = parts.split_last() else {
        return Err("a shared folder itself can't be changed".into());
    };
    let mut parent = base.clone();
    parent.extend(dirs);
    let parent = std::fs::canonicalize(&parent).map_err(|_| "not found".to_string())?;
    if !parent.starts_with(&base) || super::browse::hidden_below(&base, &parent) {
        return Err("not found".into());
    }
    let full = parent.join(last);
    if super::browse::off_limits(&full) {
        return Err("not found".into());
    }
    let meta = std::fs::symlink_metadata(&full).map_err(|_| "not found".to_string())?;
    if meta.file_type().is_symlink() {
        return Err("not found".into());
    }
    Ok(full)
}

/// `item` is, or has inside it, a shared folder (this one or another): it
/// can't be deleted, renamed or moved from under the share.
fn holds_a_share<P: Platform>(ctx: &NetCtx<P>, item: &Path) -> bool {
    let roots: Vec<PathBuf> = ctx
        .files
        .shared
        .lock()
        .iter()
        .map(|(_, p)| p.clone())
        .collect();
    roots.iter().any(|r| {
        // A missing share can't be inside anything real.
        std::fs::canonicalize(r).is_ok_and(|r| r.starts_with(item))
    })
}

/// `item_in` for what is about to be deleted, renamed or moved.
fn movable_in<P: Platform>(ctx: &NetCtx<P>, root: &str, path: &str) -> Result<PathBuf, String> {
    let item = item_in(ctx, root, path)?;
    if holds_a_share(ctx, &item) {
        return Err("a shared folder is inside that".into());
    }
    Ok(item)
}

fn name_of(p: &Path) -> String {
    p.file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn io_err(e: &std::io::Error) -> String {
    use std::io::ErrorKind::*;
    match e.kind() {
        PermissionDenied => "permission denied".into(),
        NotFound => "not found".into(),
        AlreadyExists => "that name is taken".into(),
        _ => format!("couldn't do that: {e}"),
    }
}

// --- the operations ---------------------------------------------------------------

fn do_delete(item: &Path, recursive: bool) -> Result<(), String> {
    let meta = std::fs::symlink_metadata(item).map_err(|e| io_err(&e))?;
    if meta.is_dir() {
        if recursive {
            std::fs::remove_dir_all(item).map_err(|e| io_err(&e))
        } else {
            std::fs::remove_dir(item).map_err(|e| {
                if std::fs::read_dir(item).is_ok_and(|mut d| d.next().is_some()) {
                    "the folder isn't empty".to_string()
                } else {
                    io_err(&e)
                }
            })
        }
    } else {
        std::fs::remove_file(item).map_err(|e| io_err(&e))
    }
}

/// Rename `src` to `dest`, never over something that is there.
fn rename_noreplace(src: &Path, dest: &Path) -> Result<(), String> {
    let taken = || "that name is taken".to_string();
    if std::fs::symlink_metadata(src).is_ok_and(|m| m.is_file()) {
        // A hard link fails if the name exists: nothing is replaced, even
        // by something that appeared just now.
        match std::fs::hard_link(src, dest) {
            Ok(()) => {
                return std::fs::remove_file(src).map_err(|e| {
                    let _ = std::fs::remove_file(dest);
                    io_err(&e)
                });
            }
            Err(e) if e.kind() == ErrorKind::AlreadyExists => return Err(taken()),
            // No links here (another kind of disk): the check below.
            Err(_) => {}
        }
    }
    // A folder, or no links: check right before (a rename replaces on
    // unix); the window left is only the time between these two calls.
    if std::fs::symlink_metadata(dest).is_ok() {
        return Err(taken());
    }
    std::fs::rename(src, dest).map_err(|e| io_err(&e))
}

fn do_rename(item: &Path, name: &str) -> Result<(), String> {
    if !valid_new_name(name) {
        return Err("that name isn't allowed".into());
    }
    let dest = item.with_file_name(name);
    if dest == item {
        return Ok(());
    }
    if only_case(item, name) {
        return std::fs::rename(item, &dest).map_err(|e| io_err(&e));
    }
    rename_noreplace(item, &dest)
}

/// `name` is `item`'s own name in other letter case, and no other entry has
/// exactly that name. On a disk that folds case `name` then "exists" (it is
/// `item`), which `rename_noreplace` would take for taken.
fn only_case(item: &Path, name: &str) -> bool {
    if name_of(item).to_lowercase() != name.to_lowercase() {
        return false;
    }
    item.parent()
        .and_then(|dir| std::fs::read_dir(dir).ok())
        .is_some_and(|mut entries| !entries.any(|e| e.is_ok_and(|e| e.file_name() == *name)))
}

fn do_mkdir(dir: &Path, name: &str) -> Result<(), String> {
    if !valid_new_name(name) {
        return Err("that name isn't allowed".into());
    }
    // `create_dir` fails if it exists: never over anything.
    std::fs::create_dir(dir.join(name)).map_err(|e| io_err(&e))
}

/// What to do with a link or a special file in a tree that is copied.
#[derive(Clone, Copy, PartialEq)]
enum Odd {
    /// A copy leaves them out (as a folder copy always did).
    Skip,
    /// A move can't: the original would be deleted with them in it.
    Fail,
}

/// Copy `src` (a file or a folder) to exactly `dest`, which must not exist:
/// everything is created exclusively, an unreadable entry is an error.
/// `made` says `dest` itself was created by this call (so it is ours to
/// clean up, and nothing else is).
fn copy_tree(
    src: &Path,
    dest: &Path,
    depth: usize,
    odd: Odd,
    made: &mut bool,
) -> Result<(), String> {
    if depth > MAX_DEPTH {
        return Err("the folder goes too deep".into());
    }
    let meta = std::fs::symlink_metadata(src).map_err(|e| io_err(&e))?;
    if meta.is_dir() {
        std::fs::create_dir(dest).map_err(|e| io_err(&e))?;
        *made = true;
        for entry in std::fs::read_dir(src).map_err(|e| io_err(&e))? {
            let entry = entry.map_err(|e| io_err(&e))?;
            let mut inner = false;
            copy_tree(
                &entry.path(),
                &dest.join(entry.file_name()),
                depth + 1,
                odd,
                &mut inner,
            )?;
        }
        Ok(())
    } else if meta.is_file() {
        let mut from = std::fs::File::open(src).map_err(|e| io_err(&e))?;
        let mut to = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(dest)
            .map_err(|e| io_err(&e))?;
        *made = true;
        std::io::copy(&mut from, &mut to).map_err(|e| io_err(&e))?;
        let _ = std::fs::set_permissions(dest, meta.permissions());
        Ok(())
    } else if odd == Odd::Skip {
        Ok(())
    } else {
        Err("it has links or special files in it".into())
    }
}

/// `src` can't go into `into` if `into` is `src` or inside it.
fn into_itself(src: &Path, into: &Path) -> bool {
    src.is_dir() && into.starts_with(src)
}

/// A rename that failed because the two places are on different disks.
pub(crate) fn cross_device(e: &std::io::Error) -> bool {
    if e.kind() == ErrorKind::CrossesDevices {
        return true;
    }
    #[cfg(unix)]
    {
        e.raw_os_error() == Some(18) // EXDEV
    }
    #[cfg(not(unix))]
    {
        e.raw_os_error() == Some(17) // ERROR_NOT_SAME_DEVICE
    }
}

fn do_move(src: &Path, into: &Path) -> Result<(), String> {
    if into_itself(src, into) {
        return Err("a folder can't go into itself".into());
    }
    let dest = into.join(name_of(src));
    if dest == src {
        return Ok(());
    }
    if std::fs::symlink_metadata(&dest).is_ok() {
        return Err("that name is taken".into());
    }
    // The same disk: a rename. A file claims its new name with a link.
    let renamed = if std::fs::symlink_metadata(src).is_ok_and(|m| m.is_file()) {
        match std::fs::hard_link(src, &dest) {
            Ok(()) => {
                return std::fs::remove_file(src).map_err(|e| {
                    let _ = std::fs::remove_file(&dest);
                    io_err(&e)
                });
            }
            Err(e) if e.kind() == ErrorKind::AlreadyExists => {
                return Err("that name is taken".into())
            }
            Err(e) if cross_device(&e) => Err(e),
            Err(_) => try_rename(src, &dest),
        }
    } else {
        try_rename(src, &dest)
    };
    match renamed {
        Ok(()) => Ok(()),
        // Another disk (a card): copy it all, then remove the original;
        // any other error (no room, no permission) is the answer.
        Err(e) if cross_device(&e) => {
            let mut made = false;
            if let Err(why) = copy_tree(src, &dest, 0, Odd::Fail, &mut made) {
                if made {
                    let _ = do_delete(&dest, true);
                }
                return Err(why);
            }
            do_delete(src, true)
        }
        Err(e) => Err(io_err(&e)),
    }
}

/// A rename, but not over a name that is taken right now.
fn try_rename(src: &Path, dest: &Path) -> std::io::Result<()> {
    if std::fs::symlink_metadata(dest).is_ok() {
        return Err(ErrorKind::AlreadyExists.into());
    }
    std::fs::rename(src, dest)
}

fn do_copy(src: &Path, into: &Path) -> Result<(), String> {
    if into_itself(src, into) {
        return Err("a folder can't be copied into itself".into());
    }
    let name = name_of(src);
    // The name is claimed by creating it: if it's taken in the meantime,
    // the next free one is tried.
    for _ in 0..32 {
        let dest = super::files::free_path(into, &name);
        let mut made = false;
        match copy_tree(src, &dest, 0, Odd::Skip, &mut made) {
            Ok(()) => return Ok(()),
            Err(_) if !made && std::fs::symlink_metadata(&dest).is_ok() => continue,
            Err(e) => {
                if made {
                    let _ = do_delete(&dest, true);
                }
                return Err(e);
            }
        }
    }
    Err("that name is taken".into())
}

/// Files that run when opened: programs, scripts, installers, shortcuts,
/// app bundles. `open` is refused for them.
const PROGRAM_EXTS: &[&str] = &[
    "exe",
    "bat",
    "cmd",
    "com",
    "msi",
    "msp",
    "scr",
    "pif",
    "ps1",
    "psm1",
    "vbs",
    "vbe",
    "js",
    "jse",
    "wsf",
    "wsh",
    "hta",
    "cpl",
    "reg",
    "jar",
    "sh",
    "bash",
    "zsh",
    "csh",
    "command",
    "app",
    "pkg",
    "dmg",
    "desktop",
    "appimage",
    "run",
    "bin",
    "py",
    "pyw",
    "pl",
    "rb",
    "php",
    "scpt",
    "scptd",
    "workflow",
    "action",
    "lnk",
    "url",
    "webloc",
    "terminal",
    "apk",
    "deb",
    "rpm",
    "gadget",
    "appref-ms",
    "application",
    "inf",
    "ws",
];

/// Whether `open` may hand this (an existing file or folder) to the
/// default app.
fn openable(item: &Path) -> bool {
    let name = name_of(item);
    // Windows ignores trailing dots and spaces in a name.
    let name = name.trim_end_matches(['.', ' ']).to_lowercase();
    if let Some((_, ext)) = name.rsplit_once('.') {
        if PROGRAM_EXTS.contains(&ext) {
            return false;
        }
    }
    // Not on Android: shared storage there shows every file as executable.
    #[cfg(all(unix, not(target_os = "android")))]
    {
        use std::os::unix::fs::PermissionsExt;
        if std::fs::symlink_metadata(item)
            .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
        {
            return false;
        }
    }
    true
}

/// What an `fs_op` asks, read out of the message.
struct Op {
    op: String,
    root: String,
    path: String,
    name: String,
    to_root: String,
    to_path: String,
    recursive: bool,
}

impl Op {
    fn of(msg: &ControlMsg) -> Op {
        Op {
            op: msg.str("op"),
            root: msg.str("root"),
            path: msg.str("path"),
            name: msg.str("name"),
            to_root: msg.str("to_root"),
            to_path: msg.str("to_path"),
            recursive: msg.flag("recursive"),
        }
    }
}

/// Run `o` for the (already allowed) asker `from`.
fn run<P: Platform>(ctx: &NetCtx<P>, o: &Op, from: &str) -> Result<(), String> {
    // Where a move or copy goes: a folder of any shared folder.
    let target = || dir_in(ctx, &o.to_root, &o.to_path);
    match o.op.as_str() {
        "delete" => do_delete(&movable_in(ctx, &o.root, &o.path)?, o.recursive),
        "rename" => do_rename(&movable_in(ctx, &o.root, &o.path)?, &o.name),
        "mkdir" => do_mkdir(&dir_in(ctx, &o.root, &o.path)?, &o.name),
        "move" => do_move(&movable_in(ctx, &o.root, &o.path)?, &target()?),
        "copy" => do_copy(&item_in(ctx, &o.root, &o.path)?, &target()?),
        "open" => {
            let item = item_in(ctx, &o.root, &o.path)?;
            if !openable(&item) {
                return Err(NOT_OPENABLE.into());
            }
            if !item.is_file() {
                return Err("not a file".into());
            }
            ctx.sink.emit(CoreEvent::OpenFile {
                from: from.to_string(),
                name: name_of(&item),
                path: item.to_string_lossy().into_owned(),
            });
            Ok(())
        }
        _ => Err("not supported".into()),
    }
}

fn me<P: Platform>(ctx: &NetCtx<P>) -> String {
    ctx.identity.lock().node_id.clone()
}

fn reply<P: Platform>(ctx: &NetCtx<P>, to: &str, req: &str, op: &str, result: Result<(), String>) {
    let mut m = json!({
        "type": "fs_done", "from": me(ctx), "req": req, "op": op, "ok": result.is_ok(),
    });
    if let Err(e) = result {
        if e == NOT_ALLOWED || e == NOT_OPENABLE || e == BUSY {
            m["why"] = e.clone().into();
        }
        m["error"] = e.into();
    }
    crate::engine::send_reliably(ctx, to, &m.to_string());
}

fn on_op<P: Platform>(ctx: &NetCtx<P>, msg: &ControlMsg, from: &str) {
    let (req, op) = (msg.str("req"), msg.str("op"));
    // No usable id to answer with (see the module docs).
    if req.is_empty() || req.len() > 64 {
        return;
    }
    if !super::perms::allowed(ctx, Perm::Files, from) {
        super::perms::refuse(ctx, Perm::Files, from, true);
        return reply(ctx, from, &req, &op, Err(NOT_ALLOWED.into()));
    }
    // Off the link's thread: a big copy takes a while.
    let ctx = ctx.clone();
    let Some(slot) = Slot::take(&st(&ctx).running) else {
        return reply(&ctx, from, &req, &op, Err(BUSY.into()));
    };
    let (o, from) = (Op::of(msg), from.to_string());
    std::thread::spawn(move || {
        let result = run(&ctx, &o, &from);
        reply(&ctx, &from, &req, &o.op, result);
        drop(slot);
    });
}

/// Where an uploaded file goes: the folder `to` (`{root, path}`, from the
/// offer) names, for `from`. `None`: the offer has no destination, or
/// `from` isn't allowed (the owner is asked), so it's received like any
/// file. `Some(Err)`: allowed, but the folder isn't usable.
pub fn upload_dest<P: Platform>(
    ctx: &NetCtx<P>,
    from: &str,
    to: &Value,
) -> Option<Result<PathBuf, String>> {
    let to = to.as_object()?;
    if !super::perms::allowed(ctx, Perm::Files, from) {
        super::perms::refuse(ctx, Perm::Files, from, true);
        return None;
    }
    let get = |k: &str| to.get(k).and_then(Value::as_str).unwrap_or_default();
    Some(dir_in(ctx, get("root"), get("path")))
}

/// The folder of an upload that has arrived, looked at again now: `from`
/// must still be allowed, and `root`/`path` must still be a folder inside
/// the share (it isn't made if it's gone, and a link put there since is
/// resolved and kept inside).
pub fn upload_final<P: Platform>(
    ctx: &NetCtx<P>,
    from: &str,
    root: &str,
    path: &str,
) -> Result<PathBuf, String> {
    if !super::perms::allowed(ctx, Perm::Files, from) {
        return Err(NOT_ALLOWED.into());
    }
    dir_in(ctx, root, path)
}

// --- asking another device ----------------------------------------------------------

/// One operation to ask `node` for. Returns the request id (the answer is
/// `CoreEvent::FolderOpDone` with it).
pub fn ask<P: Platform>(
    ctx: &NetCtx<P>,
    node: &str,
    op: &str,
    fields: Value,
) -> crate::Result<String> {
    if !super::known(ctx, node) {
        return Err(crate::error::CoreError::PeerNotFound);
    }
    if !supports(ctx, node) {
        return Err("that device can't change files".to_string().into());
    }
    let req = crate::transport::outbox::new_id();
    {
        let mut pending = st(ctx).pending.lock();
        let now = Instant::now();
        pending.retain(|_, (_, at)| now.duration_since(*at) < PENDING_FOR);
        if pending.len() >= MAX_PENDING {
            return Err("too many file operations waiting".to_string().into());
        }
        pending.insert(req.clone(), (node.to_string(), now));
    }
    let mut m = json!({ "type": "fs_op", "from": me(ctx), "req": req, "op": op });
    if let (Value::Object(extra), Some(obj)) = (fields, m.as_object_mut()) {
        obj.extend(extra);
    }
    crate::engine::send_reliably(ctx, node, &m.to_string());
    Ok(req)
}

pub struct FsOpsHandler;

impl<P: Platform> ControlHandler<P> for FsOpsHandler {
    fn kinds(&self) -> &'static [&'static str] {
        &["fs_op", "fs_done"]
    }

    fn handle(&self, ctx: &NetCtx<P>, msg: &ControlMsg) {
        let from = msg.sender();
        if !super::known(ctx, &from) {
            return;
        }
        match msg.kind() {
            "fs_op" => on_op(ctx, msg, &from),
            "fs_done" => {
                let req = msg.str("req");
                // Only the answer to a request made of that device, once.
                let mine = {
                    let mut pending = st(ctx).pending.lock();
                    if pending.get(&req).is_some_and(|(node, _)| *node == from) {
                        pending.remove(&req);
                        true
                    } else {
                        false
                    }
                };
                if mine {
                    ctx.sink.emit(CoreEvent::FolderOpDone {
                        from,
                        req,
                        op: msg.str("op"),
                        ok: msg.flag("ok"),
                        error: msg.opt("error"),
                    });
                }
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn new_names_are_plain() {
        for ok in ["a.txt", "My folder", "a (1).jpg", "ä"] {
            assert!(valid_new_name(ok), "{ok}");
        }
        for bad in [
            "", ".", "..", ".hidden", "a/b", "a\\b", "x:y", "a*b", " a", "a ", "a\nb",
        ] {
            assert!(!valid_new_name(bad), "{bad:?}");
        }
    }

    #[cfg(unix)]
    #[test]
    fn a_copy_for_a_move_fails_on_links_and_unreadable_entries() {
        use std::os::unix::fs::PermissionsExt;
        let d = std::env::temp_dir().join(format!("md-fsops-copy-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(d.join("src/sub")).unwrap();
        std::fs::write(d.join("src/sub/f.txt"), b"f").unwrap();
        // A plain tree copies completely, files exclusive.
        let mut made = false;
        copy_tree(&d.join("src"), &d.join("ok"), 0, Odd::Fail, &mut made).unwrap();
        assert!(made && d.join("ok/sub/f.txt").exists());
        let mut made = false;
        assert!(copy_tree(&d.join("src"), &d.join("ok"), 0, Odd::Fail, &mut made).is_err());
        assert!(!made, "never claims what was already there");
        // A link: a copy leaves it out, a move refuses.
        std::os::unix::fs::symlink("f.txt", d.join("src/sub/link")).unwrap();
        let mut made = false;
        copy_tree(&d.join("src"), &d.join("skip"), 0, Odd::Skip, &mut made).unwrap();
        assert!(!d.join("skip/sub/link").exists());
        let mut made = false;
        let r = copy_tree(&d.join("src"), &d.join("fail"), 0, Odd::Fail, &mut made);
        assert!(r.is_err() && made);
        // The move's original is untouched.
        assert!(d.join("src/sub/f.txt").exists());
        std::fs::remove_file(d.join("src/sub/link")).unwrap();
        // An unreadable folder fails the copy (unless run as root).
        std::fs::set_permissions(d.join("src/sub"), std::fs::Permissions::from_mode(0o000))
            .unwrap();
        let unreadable = std::fs::read_dir(d.join("src/sub")).is_err();
        let mut made = false;
        let r = copy_tree(&d.join("src"), &d.join("unread"), 0, Odd::Fail, &mut made);
        assert!(!unreadable || r.is_err());
        std::fs::set_permissions(d.join("src/sub"), std::fs::Permissions::from_mode(0o755))
            .unwrap();
        let _ = std::fs::remove_dir_all(&d);
    }

    #[cfg(unix)]
    #[test]
    fn a_copy_never_writes_through_a_dangling_link_or_over_a_file() {
        let d = std::env::temp_dir().join(format!("md-fsops-dang-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(&d).unwrap();
        std::fs::write(d.join("a.txt"), b"a").unwrap();
        let outside = d.join("outside.txt");
        std::os::unix::fs::symlink(&outside, d.join("a (1).txt")).unwrap();
        do_copy(&d.join("a.txt"), &d).unwrap();
        assert!(!outside.exists());
        assert_eq!(std::fs::read(d.join("a (2).txt")).unwrap(), b"a");
        // A rename onto a taken name is refused, the original stays.
        std::fs::write(d.join("b.txt"), b"b").unwrap();
        assert!(do_rename(&d.join("b.txt"), "a.txt").is_err());
        assert_eq!(std::fs::read(d.join("a.txt")).unwrap(), b"a");
        assert!(d.join("b.txt").exists());
        let _ = std::fs::remove_dir_all(&d);
    }

    #[test]
    fn programs_are_not_openable() {
        assert!(!openable(Path::new("/x/a.EXE")));
        assert!(!openable(Path::new("/x/a.exe.")));
        assert!(!openable(Path::new("/x/Thing.app")));
        assert!(openable(Path::new("/nonexistent/a.mp4")));
    }

    #[test]
    fn a_folder_cannot_go_into_itself() {
        let d = std::env::temp_dir().join(format!("md-fsops-unit-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(d.join("a/b")).unwrap();
        assert!(into_itself(&d.join("a"), &d.join("a")));
        assert!(into_itself(&d.join("a"), &d.join("a/b")));
        assert!(!into_itself(&d.join("a/b"), &d.join("a")));
        assert!(do_move(&d.join("a"), &d.join("a/b")).is_err());
        assert!(do_copy(&d.join("a"), &d.join("a/b")).is_err());
        let _ = std::fs::remove_dir_all(&d);
    }
}
