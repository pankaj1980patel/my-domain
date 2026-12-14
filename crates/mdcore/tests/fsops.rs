//! Changing files on another device (`features::fsops`): delete, rename,
//! new folder, move, copy, open and upload into a shared folder, all only
//! with the per-device "files" permission, only inside shared folders, and
//! only for a device that says it can.

// Test-only file: helpers unwrap freely, a panic IS the failure report.
#![allow(clippy::unwrap_used)]

use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use md_testkit::{TestNode, WAIT};
use mdcore::model::SharedFolder;
use mdcore::CoreEvent;

const BIG_WAIT: Duration = Duration::from_secs(60);

fn temp_dir(name: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("md-fsops-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    std::fs::create_dir_all(&d).unwrap();
    d
}

fn share(node: &TestNode, folders: &[(&str, &Path)]) {
    let folders: Vec<SharedFolder> = folders
        .iter()
        .map(|(name, path)| SharedFolder {
            name: name.to_string(),
            path: path.to_string_lossy().into_owned(),
        })
        .collect();
    node.engine.set_shared_folders(&folders).unwrap();
}

/// `a` asks, `b` owns the files. Linked, and each knows the other's status.
fn pair(test: &str) -> (TestNode, TestNode) {
    let a = TestNode::start(&format!("{test}-a"));
    let b = TestNode::start(&format!("{test}-b"));
    TestNode::pair(&a, &b);
    a.engine.connect(&b.node_id()).unwrap();
    assert!(a.wait_connected(&b, Duration::from_secs(10)).is_some());
    wait_status(&a, &b);
    wait_status(&b, &a);
    (a, b)
}

fn wait_status(a: &TestNode, b: &TestNode) {
    let deadline = Instant::now() + WAIT;
    loop {
        a.engine.request_status(&b.node_id()).ok();
        let who = b.node_id();
        if a.sink
            .wait_until(Duration::from_millis(500), |e| match e {
                CoreEvent::DeviceStatus { from, .. } if *from == who => Some(()),
                _ => None,
            })
            .is_some()
        {
            return;
        }
        assert!(Instant::now() < deadline, "no status");
    }
}

/// What `b` answered to request `req`: Ok, or its reason.
fn done(a: &TestNode, req: &str) -> Result<(), String> {
    a.sink
        .wait_until(WAIT, |e| match e {
            CoreEvent::FolderOpDone {
                req: got,
                ok,
                error,
                ..
            } if got == req => Some(if *ok {
                Ok(())
            } else {
                Err(error.clone().unwrap_or_default())
            }),
            _ => None,
        })
        .unwrap_or_else(|| panic!("no answer; got {:#?}", a.sink.all()))
}

fn allow(b: &TestNode, a: &TestNode) {
    b.engine
        .set_peer_permission(&a.node_id(), "files", true)
        .unwrap();
}

#[test]
fn only_a_device_that_says_so_can_be_asked_and_nothing_is_allowed_at_first() {
    let a = TestNode::start("fsops-cap-a");
    let b = TestNode::start("fsops-cap-b");
    TestNode::pair(&a, &b);
    // Its status hasn't come: it isn't known to take operations (an older
    // app would show the request as chat).
    assert!(!a.engine.files_supported(&b.node_id()));
    assert!(a
        .engine
        .remote_delete(&b.node_id(), "Docs", "x.txt", false)
        .is_err());
    assert!(a
        .engine
        .upload_file(&b.node_id(), "/nonexistent", "Docs", "")
        .is_err());
    a.engine.connect(&b.node_id()).unwrap();
    assert!(a.wait_connected(&b, Duration::from_secs(10)).is_some());
    wait_status(&a, &b);
    assert!(a.engine.files_supported(&b.node_id()));
    assert!(!b.engine.peer_permissions(&a.node_id()).files);
    assert!(b.engine.all_permissions().is_empty());
}

#[test]
fn without_the_permission_nothing_changes_and_the_owner_is_asked() {
    let (a, b) = pair("fsops-denied");
    let dir = temp_dir("denied");
    std::fs::write(dir.join("keep.txt"), b"keep").unwrap();
    share(&b, &[("Docs", &dir)]);

    let req = a
        .engine
        .remote_delete(&b.node_id(), "Docs", "keep.txt", false)
        .unwrap();
    assert_eq!(done(&a, &req), Err("not_allowed".to_string()));
    assert!(dir.join("keep.txt").exists());
    // The asker hears why; the owner is asked.
    a.sink
        .wait_until(WAIT, |e| match e {
            CoreEvent::PermissionRefused { perm, why, .. } if perm == "files" => {
                assert_eq!(why, "not_allowed");
                Some(())
            }
            _ => None,
        })
        .expect("no refusal");
    let who = a.node_id();
    b.sink
        .wait_until(WAIT, |e| match e {
            CoreEvent::PermissionAsk { from, perm } if *from == who && perm == "files" => Some(()),
            _ => None,
        })
        .expect("the owner wasn't asked");
    // Every kind of operation is refused the same way.
    for req in [
        a.engine
            .remote_rename(&b.node_id(), "Docs", "keep.txt", "new.txt")
            .unwrap(),
        a.engine
            .remote_mkdir(&b.node_id(), "Docs", "", "Sub")
            .unwrap(),
        a.engine
            .remote_copy(&b.node_id(), "Docs", "keep.txt", "Docs", "")
            .unwrap(),
        a.engine
            .remote_open(&b.node_id(), "Docs", "keep.txt")
            .unwrap(),
    ] {
        assert_eq!(done(&a, &req), Err("not_allowed".to_string()));
    }
    assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 1);
    assert!(!b
        .sink
        .all()
        .iter()
        .any(|e| matches!(e, CoreEvent::OpenFile { .. })));
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn allow_once_works_and_dont_allow_ends_it() {
    let (a, b) = pair("fsops-once");
    let dir = temp_dir("once");
    std::fs::write(dir.join("a.txt"), b"a").unwrap();
    std::fs::write(dir.join("b.txt"), b"b").unwrap();
    share(&b, &[("Docs", &dir)]);

    b.engine
        .permission_answer(&a.node_id(), "files", "once")
        .unwrap();
    let req = a
        .engine
        .remote_delete(&b.node_id(), "Docs", "a.txt", false)
        .unwrap();
    assert_eq!(done(&a, &req), Ok(()));
    assert!(!dir.join("a.txt").exists());
    // Not "always": the list stays empty.
    assert!(!b.engine.peer_permissions(&a.node_id()).files);

    // Turned off (as the owner does on the device's page): ends at once.
    b.engine
        .set_peer_permission(&a.node_id(), "files", false)
        .unwrap();
    let req = a
        .engine
        .remote_delete(&b.node_id(), "Docs", "b.txt", false)
        .unwrap();
    assert_eq!(done(&a, &req), Err("not_allowed".to_string()));
    assert!(dir.join("b.txt").exists());
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn delete_rename_and_new_folder() {
    let (a, b) = pair("fsops-basic");
    let dir = temp_dir("basic");
    std::fs::create_dir_all(dir.join("Full/inner")).unwrap();
    std::fs::write(dir.join("Full/inner/x.txt"), b"x").unwrap();
    std::fs::create_dir_all(dir.join("Empty")).unwrap();
    std::fs::write(dir.join("one.txt"), b"1").unwrap();
    std::fs::write(dir.join("two.txt"), b"2").unwrap();
    share(&b, &[("Docs", &dir)]);
    allow(&b, &a);
    let n = b.node_id();

    // A file.
    let r = a
        .engine
        .remote_delete(&n, "Docs", "one.txt", false)
        .unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    assert!(!dir.join("one.txt").exists());
    // An empty folder goes without the flag; a full one needs it.
    let r = a.engine.remote_delete(&n, "Docs", "Empty", false).unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    let r = a.engine.remote_delete(&n, "Docs", "Full", false).unwrap();
    assert_eq!(done(&a, &r), Err("the folder isn't empty".to_string()));
    assert!(dir.join("Full/inner/x.txt").exists());
    let r = a.engine.remote_delete(&n, "Docs", "Full", true).unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    assert!(!dir.join("Full").exists());
    // Gone already.
    let r = a.engine.remote_delete(&n, "Docs", "Full", true).unwrap();
    assert_eq!(done(&a, &r), Err("not found".to_string()));

    // Rename.
    let r = a
        .engine
        .remote_rename(&n, "Docs", "two.txt", "three.txt")
        .unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    assert!(dir.join("three.txt").exists() && !dir.join("two.txt").exists());
    // Never over something.
    std::fs::write(dir.join("four.txt"), b"4").unwrap();
    let r = a
        .engine
        .remote_rename(&n, "Docs", "four.txt", "three.txt")
        .unwrap();
    assert_eq!(done(&a, &r), Err("that name is taken".to_string()));
    assert_eq!(std::fs::read(dir.join("three.txt")).unwrap(), b"2");
    // Names that aren't plain are refused before they're sent.
    for bad in ["", ".hidden", "a/b", "..", "a\\b", "x:y"] {
        assert!(
            a.engine.remote_rename(&n, "Docs", "four.txt", bad).is_err(),
            "{bad:?}"
        );
        assert!(
            a.engine.remote_mkdir(&n, "Docs", "", bad).is_err(),
            "{bad:?}"
        );
    }

    // New folder, here and inside another.
    let r = a.engine.remote_mkdir(&n, "Docs", "", "Fresh").unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    let r = a
        .engine
        .remote_mkdir(&n, "Docs", "Fresh", "Deeper")
        .unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    assert!(dir.join("Fresh/Deeper").is_dir());
    let r = a.engine.remote_mkdir(&n, "Docs", "", "Fresh").unwrap();
    assert_eq!(done(&a, &r), Err("that name is taken".to_string()));
    let r = a.engine.remote_mkdir(&n, "Docs", "Nope", "X").unwrap();
    assert_eq!(done(&a, &r), Err("not found".to_string()));
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn move_and_copy_stay_on_the_device_across_its_shared_folders() {
    let (a, b) = pair("fsops-movecopy");
    let (docs, pics) = (temp_dir("mc-docs"), temp_dir("mc-pics"));
    std::fs::create_dir_all(docs.join("Album/sub")).unwrap();
    std::fs::write(docs.join("Album/sub/p.jpg"), b"jpg").unwrap();
    std::fs::write(docs.join("note.txt"), b"note").unwrap();
    std::fs::create_dir_all(pics.join("Trip")).unwrap();
    std::fs::write(pics.join("Trip/note.txt"), b"other").unwrap();
    share(&b, &[("Docs", &docs), ("Pictures", &pics)]);
    allow(&b, &a);
    let n = b.node_id();

    // Copy into the same folder: a free name, original untouched.
    let r = a
        .engine
        .remote_copy(&n, "Docs", "note.txt", "Docs", "")
        .unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    assert_eq!(std::fs::read(docs.join("note (1).txt")).unwrap(), b"note");
    assert!(docs.join("note.txt").exists());
    // A folder, with what's in it, into another shared folder.
    let r = a
        .engine
        .remote_copy(&n, "Docs", "Album", "Pictures", "Trip")
        .unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    assert_eq!(
        std::fs::read(pics.join("Trip/Album/sub/p.jpg")).unwrap(),
        b"jpg"
    );
    assert!(docs.join("Album/sub/p.jpg").exists());

    // Move: gone from where it was.
    let r = a
        .engine
        .remote_move(&n, "Docs", "Album", "Pictures", "")
        .unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    assert!(pics.join("Album/sub/p.jpg").exists() && !docs.join("Album").exists());
    // Never over a taken name (Trip/note.txt exists).
    let r = a
        .engine
        .remote_move(&n, "Docs", "note.txt", "Pictures", "Trip")
        .unwrap();
    assert_eq!(done(&a, &r), Err("that name is taken".to_string()));
    assert_eq!(std::fs::read(docs.join("note.txt")).unwrap(), b"note");
    assert_eq!(std::fs::read(pics.join("Trip/note.txt")).unwrap(), b"other");
    // Not into itself or below it.
    for op in ["move", "copy"] {
        let r = if op == "move" {
            a.engine
                .remote_move(&n, "Pictures", "Trip", "Pictures", "Trip")
        } else {
            a.engine
                .remote_copy(&n, "Pictures", "Album", "Pictures", "Album/sub")
        }
        .unwrap();
        assert!(done(&a, &r).is_err(), "{op}");
    }
    assert!(pics.join("Trip/note.txt").exists());
    // Into a folder that isn't shared, or one that's missing.
    let r = a
        .engine
        .remote_move(&n, "Pictures", "Album", "Secret", "")
        .unwrap();
    assert_eq!(done(&a, &r), Err("that folder isn't shared".to_string()));
    let r = a
        .engine
        .remote_copy(&n, "Pictures", "Album", "Pictures", "Nope")
        .unwrap();
    assert_eq!(done(&a, &r), Err("not found".to_string()));
    // Into a file.
    let r = a
        .engine
        .remote_copy(&n, "Pictures", "Album", "Docs", "note.txt")
        .unwrap();
    assert_eq!(done(&a, &r), Err("not a folder".to_string()));
    for d in [&docs, &pics] {
        let _ = std::fs::remove_dir_all(d);
    }
}

#[test]
fn nothing_outside_a_shared_folder_can_be_touched() {
    let (a, b) = pair("fsops-escape");
    let (shared, secret) = (temp_dir("esc-shared"), temp_dir("esc-secret"));
    std::fs::write(secret.join("passwords.txt"), b"hunter2").unwrap();
    std::fs::write(shared.join("ok.txt"), b"ok").unwrap();
    share(&b, &[("Shared", &shared)]);
    allow(&b, &a);
    let n = b.node_id();

    // The asking side refuses obvious escapes and the shared folder itself.
    assert!(a.engine.remote_delete(&n, "Shared", "../x", true).is_err());
    assert!(a.engine.remote_delete(&n, "Shared", "", true).is_err());
    assert!(a.engine.remote_delete(&n, "Shared", "/", true).is_err());
    assert!(a.engine.remote_rename(&n, "Shared", "", "x").is_err());
    assert!(a
        .engine
        .remote_move(&n, "Shared", "ok.txt", "Shared", "../a")
        .is_err());
    assert!(a.engine.remote_mkdir(&n, "Shared", "../a", "x").is_err());
    assert!(a.engine.upload_file(&n, "/x", "Shared", "../a").is_err());

    // The same asked by hand, as a hostile device would: the owner still
    // refuses each one, and the files are still there.
    for (i, body) in [
        serde_json::json!({"op": "delete", "root": "Shared", "path": "../md-fsops-esc-secret/passwords.txt", "recursive": true}),
        serde_json::json!({"op": "delete", "root": "Shared", "path": "", "recursive": true}),
        serde_json::json!({"op": "rename", "root": "Shared", "path": "ok.txt", "name": "../moved.txt"}),
        serde_json::json!({"op": "mkdir", "root": "Shared", "path": "", "name": "../evil"}),
        serde_json::json!({"op": "copy", "root": "Shared", "path": "ok.txt", "to_root": "Shared", "to_path": "../x"}),
        serde_json::json!({"op": "delete", "root": "Elsewhere", "path": "x", "recursive": true}),
    ]
    .into_iter()
    .enumerate()
    {
        let req = format!("h{i}");
        let mut m = serde_json::json!({ "type": "fs_op", "from": a.node_id(), "req": req });
        m.as_object_mut()
            .unwrap()
            .extend(body.as_object().unwrap().clone());
        a.engine.send(&n, &m.to_string()).unwrap();
    }
    // Answers to requests never made are dropped on the asking side too.
    std::thread::sleep(Duration::from_millis(1500));
    assert!(!a
        .sink
        .all()
        .iter()
        .any(|e| matches!(e, CoreEvent::FolderOpDone { .. })));
    assert!(secret.join("passwords.txt").exists());
    assert!(shared.join("ok.txt").exists());
    assert!(!shared.parent().unwrap().join("moved.txt").exists());

    // A link inside the shared folder that leads out of it.
    #[cfg(unix)]
    {
        std::os::unix::fs::symlink(&secret, shared.join("way-out")).unwrap();
        std::os::unix::fs::symlink(secret.join("passwords.txt"), shared.join("pw-link")).unwrap();
        // Through the link.
        let r = a
            .engine
            .remote_delete(&n, "Shared", "way-out/passwords.txt", true)
            .unwrap();
        assert_eq!(done(&a, &r), Err("not found".to_string()));
        // The link itself isn't an item (it isn't listed either).
        for path in ["way-out", "pw-link"] {
            let r = a.engine.remote_delete(&n, "Shared", path, true).unwrap();
            assert_eq!(done(&a, &r), Err("not found".to_string()), "{path}");
            let r = a
                .engine
                .remote_rename(&n, "Shared", path, "renamed")
                .unwrap();
            assert_eq!(done(&a, &r), Err("not found".to_string()), "{path}");
        }
        // Into or out of one.
        let r = a
            .engine
            .remote_copy(&n, "Shared", "ok.txt", "Shared", "way-out")
            .unwrap();
        assert_eq!(done(&a, &r), Err("not found".to_string()));
        let r = a.engine.remote_mkdir(&n, "Shared", "way-out", "x").unwrap();
        assert_eq!(done(&a, &r), Err("not found".to_string()));
        assert!(secret.join("passwords.txt").exists());
        assert!(!secret.join("x").exists() && !secret.join("ok.txt").exists());
        assert!(shared.join("way-out").is_symlink() && shared.join("pw-link").is_symlink());
    }
    for d in [&shared, &secret] {
        let _ = std::fs::remove_dir_all(d);
    }
}

#[test]
fn open_hands_the_file_to_the_host() {
    let (a, b) = pair("fsops-open");
    let dir = temp_dir("open");
    std::fs::create_dir_all(dir.join("Movies")).unwrap();
    std::fs::write(dir.join("Movies/film.mp4"), b"video").unwrap();
    share(&b, &[("Videos", &dir)]);
    allow(&b, &a);
    let n = b.node_id();

    let r = a
        .engine
        .remote_open(&n, "Videos", "Movies/film.mp4")
        .unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    let (name, path) = b
        .sink
        .wait_until(WAIT, |e| match e {
            CoreEvent::OpenFile { from, name, path } => {
                assert_eq!(*from, a.node_id());
                Some((name.clone(), path.clone()))
            }
            _ => None,
        })
        .expect("the host wasn't asked to open it");
    assert_eq!(name, "film.mp4");
    assert_eq!(
        std::fs::canonicalize(path).unwrap(),
        std::fs::canonicalize(dir.join("Movies/film.mp4")).unwrap()
    );
    // A folder isn't opened, nor a file that isn't there.
    let r = a.engine.remote_open(&n, "Videos", "Movies").unwrap();
    assert_eq!(done(&a, &r), Err("not a file".to_string()));
    let r = a.engine.remote_open(&n, "Videos", "gone.mp4").unwrap();
    assert_eq!(done(&a, &r), Err("not found".to_string()));
    let _ = std::fs::remove_dir_all(&dir);
}

fn sent(a: &TestNode, id: &str) {
    a.sink
        .wait_until(BIG_WAIT, |e| match e {
            CoreEvent::FileSent { id: got, .. } if got == id => Some(()),
            _ => None,
        })
        .unwrap_or_else(|| panic!("not sent; got {:#?}", a.sink.all()));
}

#[test]
fn an_upload_lands_in_the_folder_being_viewed_when_allowed() {
    let (a, b) = pair("fsops-upload");
    let (shared, downloads, src) = (temp_dir("up-shared"), temp_dir("up-dl"), temp_dir("up-src"));
    std::fs::create_dir_all(shared.join("Trip")).unwrap();
    share(&b, &[("Docs", &shared)]);
    b.engine.set_download_dir(downloads.to_str().unwrap());
    allow(&b, &a);
    let data: Vec<u8> = (0..300_000u32).map(|i| (i * 13) as u8).collect();
    let file = src.join("photo.jpg");
    std::fs::write(&file, &data).unwrap();

    let id = a
        .engine
        .upload_file(&b.node_id(), file.to_str().unwrap(), "Docs", "Trip")
        .unwrap();
    sent(&a, &id);
    assert_eq!(std::fs::read(shared.join("Trip/photo.jpg")).unwrap(), data);
    // Not in the downloads, and no half file left in the shared folder.
    assert!(!downloads.join("photo.jpg").exists());
    assert!(std::fs::read_dir(shared.join("Trip")).unwrap().count() == 1);
    // In its place: the host is told to leave it there.
    let placed = b.sink.wait_until(WAIT, |e| match e {
        CoreEvent::FileReceived { id: got, sync, .. } if *got == id => Some(*sync),
        _ => None,
    });
    assert_eq!(placed, Some(true));
    // The same name again gets a number, never overwrites.
    let id = a
        .engine
        .upload_file(&b.node_id(), file.to_str().unwrap(), "Docs", "Trip")
        .unwrap();
    sent(&a, &id);
    assert!(shared.join("Trip/photo (1).jpg").exists());

    // A folder that isn't there fails; the file isn't saved anywhere.
    let id = a
        .engine
        .upload_file(&b.node_id(), file.to_str().unwrap(), "Docs", "Nowhere")
        .unwrap();
    let why = a
        .sink
        .wait_until(WAIT, |e| match e {
            CoreEvent::FileFailed {
                id: got, reason, ..
            } if *got == id => Some(reason.clone()),
            _ => None,
        })
        .expect("no failure");
    assert_eq!(why, "not found");
    assert!(!downloads.join("photo.jpg").exists());
    for d in [&shared, &downloads, &src] {
        let _ = std::fs::remove_dir_all(d);
    }
}

#[test]
fn an_upload_that_isnt_allowed_is_rejected_and_the_owner_is_asked() {
    let (a, b) = pair("fsops-upload-denied");
    let (shared, downloads, src) = (
        temp_dir("upd-shared"),
        temp_dir("upd-dl"),
        temp_dir("upd-src"),
    );
    share(&b, &[("Docs", &shared)]);
    b.engine.set_download_dir(downloads.to_str().unwrap());
    let file = src.join("a.txt");
    std::fs::write(&file, b"hello").unwrap();

    let id = a
        .engine
        .upload_file(&b.node_id(), file.to_str().unwrap(), "Docs", "")
        .unwrap();
    // The sender hears it failed, not that it was sent.
    let why = a
        .sink
        .wait_until(WAIT, |e| match e {
            CoreEvent::FileFailed {
                id: got, reason, ..
            } if *got == id => Some(reason.clone()),
            CoreEvent::FileSent { id: got, .. } if *got == id => panic!("reported as sent"),
            _ => None,
        })
        .expect("no failure");
    assert_eq!(why, "not_allowed");
    assert!(!downloads.join("a.txt").exists());
    assert!(!shared.join("a.txt").exists());
    let who = a.node_id();
    b.sink
        .wait_until(WAIT, |e| match e {
            CoreEvent::PermissionAsk { from, perm } if *from == who && perm == "files" => Some(()),
            _ => None,
        })
        .expect("the owner wasn't asked");
    assert!(!b
        .sink
        .all()
        .iter()
        .any(|e| matches!(e, CoreEvent::FileReceived { .. })));
    for d in [&shared, &downloads, &src] {
        let _ = std::fs::remove_dir_all(d);
    }
}

#[test]
fn an_answer_that_was_never_asked_for_is_dropped() {
    let (a, b) = pair("fsops-stray-done");
    let dir = temp_dir("stray");
    share(&b, &[("Docs", &dir)]);
    allow(&b, &a);
    // `b` says it did something `a` never asked of it.
    let m = serde_json::json!({
        "type": "fs_done", "from": b.node_id(), "req": "nonsense1", "op": "delete", "ok": true,
    });
    b.engine.send(&a.node_id(), &m.to_string()).unwrap();
    // A real request is answered once; its answer repeated is dropped.
    let req = a
        .engine
        .remote_mkdir(&b.node_id(), "Docs", "", "New")
        .unwrap();
    assert_eq!(done(&a, &req), Ok(()));
    let again = serde_json::json!({
        "type": "fs_done", "from": b.node_id(), "req": req, "op": "mkdir", "ok": false,
        "error": "forged",
    });
    b.engine.send(&a.node_id(), &again.to_string()).unwrap();
    std::thread::sleep(Duration::from_millis(1500));
    let answers: Vec<_> = a
        .sink
        .all()
        .into_iter()
        .filter_map(|e| match e {
            CoreEvent::FolderOpDone { req, .. } => Some(req),
            _ => None,
        })
        .collect();
    assert_eq!(answers, vec![req]);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn open_refuses_programs_and_scripts() {
    let (a, b) = pair("fsops-open-prog");
    let dir = temp_dir("openprog");
    for name in [
        "x.exe",
        "Setup.BAT",
        "run.sh",
        "evil.pdf.exe",
        "a.command",
        "t.txt.",
    ] {
        std::fs::write(dir.join(name), b"x").unwrap();
    }
    std::fs::create_dir_all(dir.join("Thing.app")).unwrap();
    std::fs::write(dir.join("ok.txt"), b"x").unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::write(dir.join("tool"), b"x").unwrap();
        std::fs::set_permissions(dir.join("tool"), std::fs::Permissions::from_mode(0o755)).unwrap();
    }
    share(&b, &[("Docs", &dir)]);
    allow(&b, &a);
    let n = b.node_id();
    let mut bad = vec![
        "x.exe",
        "Setup.BAT",
        "run.sh",
        "evil.pdf.exe",
        "a.command",
        "Thing.app",
    ];
    #[cfg(unix)]
    bad.push("tool");
    for name in bad {
        let r = a.engine.remote_open(&n, "Docs", name).unwrap();
        assert_eq!(done(&a, &r), Err("not_openable".to_string()), "{name}");
    }
    assert!(!b
        .sink
        .all()
        .iter()
        .any(|e| matches!(e, CoreEvent::OpenFile { .. })));
    let r = a.engine.remote_open(&n, "Docs", "ok.txt").unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn a_folder_with_a_shared_folder_inside_cant_be_deleted_renamed_or_moved() {
    let (a, b) = pair("fsops-nested");
    let outer = temp_dir("nest");
    std::fs::create_dir_all(outer.join("Inner/deep")).unwrap();
    std::fs::create_dir_all(outer.join("Plain")).unwrap();
    share(&b, &[("Outer", &outer), ("Inner", &outer.join("Inner"))]);
    allow(&b, &a);
    let n = b.node_id();
    let nope = "a shared folder is inside that".to_string();

    // `Inner` is shared on its own: from the outer share it can't go.
    let r = a.engine.remote_delete(&n, "Outer", "Inner", true).unwrap();
    assert_eq!(done(&a, &r), Err(nope.clone()));
    let r = a
        .engine
        .remote_rename(&n, "Outer", "Inner", "Other")
        .unwrap();
    assert_eq!(done(&a, &r), Err(nope.clone()));
    let r = a
        .engine
        .remote_move(&n, "Outer", "Inner", "Outer", "Plain")
        .unwrap();
    assert_eq!(done(&a, &r), Err(nope));
    assert!(outer.join("Inner/deep").is_dir());
    // Other folders are fine.
    let r = a
        .engine
        .remote_rename(&n, "Outer", "Plain", "Plainer")
        .unwrap();
    assert_eq!(done(&a, &r), Ok(()));
    let _ = std::fs::remove_dir_all(&outer);
}

#[test]
fn a_hostile_offer_cannot_place_a_file_outside_the_shared_folder() {
    // Offer by hand with a destination that climbs out.
    let (a, b) = pair("fsops-upload-escape");
    let (shared, downloads) = (temp_dir("upe-shared"), temp_dir("upe-dl"));
    share(&b, &[("Docs", &shared)]);
    b.engine.set_download_dir(downloads.to_str().unwrap());
    allow(&b, &a);
    let offer = serde_json::json!({
        "type": "file_offer", "from": a.node_id(), "id": "deadbeef01", "name": "evil.txt",
        "size": 4, "sha256": "00", "to": { "root": "Docs", "path": "../.." },
    });
    a.engine.send(&b.node_id(), &offer.to_string()).unwrap();
    // Refused at the offer: it never starts (no partial file, no progress).
    std::thread::sleep(Duration::from_millis(1500));
    assert!(!b.sink.all().iter().any(|e| matches!(
        e,
        CoreEvent::FileProgress { id, .. } | CoreEvent::FileReceived { id, .. } if id == "deadbeef01"
    )));
    assert!(!downloads.join(".mydomain-partial/deadbeef01.part").exists());
    assert!(!shared.parent().unwrap().join("evil.txt").exists());
    for d in [&shared, &downloads] {
        let _ = std::fs::remove_dir_all(d);
    }
}
