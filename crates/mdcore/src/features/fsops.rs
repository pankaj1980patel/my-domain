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
//!   Always / Don't allow). An upload that isn't allowed is received like
//!   any file instead (into the downloads folder) and the owner is asked.
//! - Every path is inside a shared folder: no `..`, no absolute paths, no
//!   hidden names, and a link is never followed or touched (the parent is
//!   resolved and must stay inside the shared folder; the item itself must
//!   not be a link). A shared folder itself can't be deleted, renamed or
//!   moved. New names are plain file names.
//! - Nothing is overwritten: a taken name is an error (copy numbers it).
//! - Nothing is done to a device that doesn't say `fsops` in its status
//!   (see [`supports`]): an older one would show the request as chat, or
//!   put an upload in its downloads.

use std::collections::HashMap;
use std::path::{Path, PathBuf};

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

#[derive(Default)]
pub struct FsOps {
    /// node → it says `fsops`.
    caps: Mutex<HashMap<String, bool>>,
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
    if !real.starts_with(&base) {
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
    if !parent.starts_with(&base) {
        return Err("not found".into());
    }
    let full = parent.join(last);
    let meta = std::fs::symlink_metadata(&full).map_err(|_| "not found".to_string())?;
    if meta.file_type().is_symlink() {
        return Err("not found".into());
    }
    Ok(full)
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

fn do_rename(item: &Path, name: &str) -> Result<(), String> {
    if !valid_new_name(name) {
        return Err("that name isn't allowed".into());
    }
    let dest = item.with_file_name(name);
    if dest == item {
        return Ok(());
    }
    if std::fs::symlink_metadata(&dest).is_ok() {
        return Err("that name is taken".into());
    }
    std::fs::rename(item, &dest).map_err(|e| io_err(&e))
}

fn do_mkdir(dir: &Path, name: &str) -> Result<(), String> {
    if !valid_new_name(name) {
        return Err("that name isn't allowed".into());
    }
    // `create_dir` fails if it exists: never over anything.
    std::fs::create_dir(dir.join(name)).map_err(|e| io_err(&e))
}

/// Copy `src` (a file or a folder, links skipped) to exactly `dest`.
fn copy_tree(src: &Path, dest: &Path, depth: usize) -> Result<(), String> {
    if depth > MAX_DEPTH {
        return Err("the folder goes too deep".into());
    }
    let meta = std::fs::symlink_metadata(src).map_err(|e| io_err(&e))?;
    if meta.file_type().is_symlink() {
        return Ok(());
    }
    if meta.is_dir() {
        std::fs::create_dir(dest).map_err(|e| io_err(&e))?;
        for entry in std::fs::read_dir(src).map_err(|e| io_err(&e))?.flatten() {
            copy_tree(&entry.path(), &dest.join(entry.file_name()), depth + 1)?;
        }
        Ok(())
    } else if meta.is_file() {
        std::fs::copy(src, dest).map(|_| ()).map_err(|e| io_err(&e))
    } else {
        Ok(())
    }
}

/// `src` can't go into `into` if `into` is `src` or inside it.
fn into_itself(src: &Path, into: &Path) -> bool {
    src.is_dir() && into.starts_with(src)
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
    match std::fs::rename(src, &dest) {
        Ok(()) => Ok(()),
        // Another disk (a card): copy, then remove the original.
        Err(_) => {
            if let Err(e) = copy_tree(src, &dest, 0) {
                let _ = do_delete(&dest, true);
                return Err(e);
            }
            do_delete(src, true)
        }
    }
}

fn do_copy(src: &Path, into: &Path) -> Result<(), String> {
    if into_itself(src, into) {
        return Err("a folder can't be copied into itself".into());
    }
    let name = name_of(src);
    let dest = if std::fs::symlink_metadata(into.join(&name)).is_ok() {
        super::files::free_path(into, &name)
    } else {
        into.join(&name)
    };
    copy_tree(src, &dest, 0).inspect_err(|_| {
        let _ = do_delete(&dest, true);
    })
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
        "delete" => do_delete(&item_in(ctx, &o.root, &o.path)?, o.recursive),
        "rename" => do_rename(&item_in(ctx, &o.root, &o.path)?, &o.name),
        "mkdir" => do_mkdir(&dir_in(ctx, &o.root, &o.path)?, &o.name),
        "move" => do_move(&item_in(ctx, &o.root, &o.path)?, &target()?),
        "copy" => do_copy(&item_in(ctx, &o.root, &o.path)?, &target()?),
        "open" => {
            let item = item_in(ctx, &o.root, &o.path)?;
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
        if e == NOT_ALLOWED {
            m["why"] = NOT_ALLOWED.into();
        }
        m["error"] = e.into();
    }
    crate::engine::send_reliably(ctx, to, &m.to_string());
}

fn on_op<P: Platform>(ctx: &NetCtx<P>, msg: &ControlMsg, from: &str) {
    let (req, op) = (msg.str("req"), msg.str("op"));
    if req.is_empty() || req.len() > 64 {
        return;
    }
    if !super::perms::allowed(ctx, Perm::Files, from) {
        super::perms::refuse(ctx, Perm::Files, from, true);
        return reply(ctx, from, &req, &op, Err(NOT_ALLOWED.into()));
    }
    // Off the link's thread: a big copy takes a while.
    let ctx = ctx.clone();
    let (o, from) = (Op::of(msg), from.to_string());
    std::thread::spawn(move || {
        let result = run(&ctx, &o, &from);
        reply(&ctx, &from, &req, &o.op, result);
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
            "fs_done" => ctx.sink.emit(CoreEvent::FolderOpDone {
                from,
                req: msg.str("req"),
                op: msg.str("op"),
                ok: msg.flag("ok"),
                error: msg.opt("error"),
            }),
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
