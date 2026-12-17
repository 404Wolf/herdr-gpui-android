//! The session's parts that need no socket: operations and layout edits parsed and applied,
//! frames read, the deacon's folder, and discovery.

#![allow(clippy::unwrap_used, clippy::expect_used)]
use super::{DEACON_DIR, deacon_dir};
#[test]
fn heard_reports_quiet_time_since_the_last_byte() {
    let heard = crate::remote::Heard::default();
    std::thread::sleep(Duration::from_millis(40));
    let before = heard.quiet_ms();
    assert!(before >= 40);
    heard.mark();
    assert!(heard.quiet_ms() < before);
    // Pane output is counted apart from the link's own traffic.
    assert_eq!(heard.output(), 0);
    heard.printed(12);
    heard.printed(3);
    assert_eq!(heard.output(), 15);
}

#[test]
fn the_deacons_folder_is_home_herdr_deacon_made_and_read_back() {
    // The script, run for real with HOME in a scratch folder (spaces and quotes included).
    let home = std::env::temp_dir().join(format!("herdr deacon 'home' {}", std::process::id()));
    let _ = std::fs::remove_dir_all(&home);
    std::fs::create_dir_all(&home).ok();
    let out = std::process::Command::new("sh")
        .args(["-c", DEACON_DIR])
        .env("HOME", &home)
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default();
    let made = home.join(".herdr/deacon");
    assert!(made.is_dir());
    let canonical = std::fs::canonicalize(&made).ok().map(|p| p.to_string_lossy().into_owned());
    assert_eq!(deacon_dir(&out), canonical, "{out}");
    let _ = std::fs::remove_dir_all(&home);
    // Only an absolute .herdr/deacon path is accepted.
    assert_eq!(deacon_dir("/home/wolf/.herdr/deacon\n").as_deref(), Some("/home/wolf/.herdr/deacon"));
    assert_eq!(deacon_dir("/home/wolf/Config\n"), None);
    assert_eq!(deacon_dir("relative/.herdr/deacon\n"), None);
    assert_eq!(deacon_dir("/a/.herdr/deacon\n/b\n"), None);
    assert_eq!(deacon_dir(""), None);
}
use super::{GIT_LOOK, add_space, attach_params, canonical_deacon, deacon_line, existing_at, initial_grid, resize_frame, send_refusal};
#[test]
fn the_attach_replys_grid_is_used_only_when_negotiated() {
    let reply = json!({"channel":3,"resize_notifications":true,"terminal":{"cols":174,"rows":69}});
    assert_eq!(initial_grid(&reply), Some((174, 69)));
    let old = json!({"channel":3,"terminal":{"cols":174,"rows":69}});
    assert_eq!(initial_grid(&old), None);
    let off = json!({"channel":3,"resize_notifications":false,"terminal":{"cols":174,"rows":69}});
    assert_eq!(initial_grid(&off), None);
    let empty = json!({"channel":3,"resize_notifications":true,"terminal":{"cols":0,"rows":69}});
    assert_eq!(initial_grid(&empty), None);
}
#[test]
fn attach_asks_for_resize_frames_and_reads_them() {
    let params = attach_params("t3", 120, 40, false, None);
    assert_eq!(params["resize_notifications"], true);
    assert_eq!((params["cols"].as_u64(), params["rows"].as_u64()), (Some(120), Some(40)));
    let mut bytes = Vec::from(80u16.to_le_bytes());
    bytes.extend(24u16.to_le_bytes());
    assert_eq!(resize_frame(&bytes), Some((80, 24)));
    assert_eq!(resize_frame(&[0, 0, 24, 0]), None);
    assert_eq!(resize_frame(&[80, 0, 24]), None);
}
#[test]
fn a_send_to_a_blocked_program_is_refused_never_forced() {
    let rpc = |kind: &str| Error::Rpc { kind: kind.into(), message: format!("t3 is {kind}") };
    let refused = send_refusal(&rpc("blocked"));
    assert_eq!(refused["queued"], false);
    assert_eq!(refused["refused"], "blocked");
    assert_eq!(refused["code"], 9);
    let other = send_refusal(&rpc("not_found"));
    assert_eq!(other["queued"], false);
    assert!(other["refused"].is_null());
    assert!(other["error"].as_str().is_some_and(|e| e.contains("not_found")));
}
#[test]
fn reopening_a_worktree_finds_the_space_already_there() {
    let doc = json!({"spaces":[{"id":"sp1","folder":"/w/lane/","tabs":[]}]});
    let t = |id: &str, space: &str, cwd: &str| json!({"address":id,"state":"live","cwd":cwd,"labels":{"herdr.space":space}});
    // The space made by a first try whose answer timed out: found by its folder.
    let first = json!([t("t1", "other", "/w"), t("t7", "sp1", "/home")]);
    assert_eq!(existing_at(&first, &doc, "/w/lane").as_deref(), Some("t7"));
    // Or a terminal already working inside it.
    let inside = json!([t("t2", "x", "/w/lane-2"), t("t3", "x", "/w/lane/src")]);
    assert_eq!(existing_at(&inside, &json!({}), "/w/lane").as_deref(), Some("t3"));
    // Nothing there: open it.
    assert_eq!(existing_at(&json!([t("t2", "x", "/w/lane-2"), t("server/t3", "x", "/w/lane")]), &json!({}), "/w/lane"), None);
}
#[test]
fn a_deacon_whose_claude_was_missing_is_found_again_not_relaunched() {
    // The first start's terminal: labelled at birth, claude missing, kept as a shell.
    let kept = json!([{"address":"t9","state":"live","labels":{"role":"deacon","herdr.space":"spX"},"status":{},"created_ms":5}]);
    assert_eq!(canonical_deacon(&kept, &json!({})).as_deref(), Some("t9"));
}
#[test]
fn adding_a_space_keeps_every_existing_space_and_tab() {
    let mut doc = json!({"spaces":[{"id":"s1","name":"botd","tabs":[{"id":"a","name":"pm"},{"id":"b"}]}],"other":1});
    let entry = json!({"id":"spX","name":"deacon","tabs":[{"id":"tbX","name":"deacon"}]});
    assert!(add_space(&mut doc, &entry).is_ok());
    assert!(add_space(&mut doc, &entry).is_ok());
    assert_eq!(doc["spaces"].as_array().map(Vec::len), Some(2));
    assert_eq!(doc["spaces"][0]["tabs"].as_array().map(Vec::len), Some(2));
    assert_eq!(doc["other"], 1);
    assert_eq!(doc["spaces"][1]["name"], "deacon");
    let mut empty = Value::Null;
    assert!(add_space(&mut empty, &entry).is_ok());
    assert_eq!(empty["spaces"][0]["id"], "spX");
}
#[test]
fn git_look_names_each_repo_once_with_its_worktrees() {
    let dir = std::env::temp_dir().join(format!("herdr-git-look-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let main = dir.join("kache");
    let run = |args: &[&str]| {
        std::process::Command::new("git").args(args).output().map(|o| o.status.success()).unwrap_or(false)
    };
    std::fs::create_dir_all(&main).ok();
    let m = main.to_string_lossy().into_owned();
    if !run(&["-C", &m, "init", "-q", "-b", "main"]) {
        // A host without git skips this test; the CI shell sets HERDR_TESTS_REQUIRE_GIT.
        assert!(
            std::env::var_os("HERDR_TESTS_REQUIRE_GIT").is_none(),
            "`git init` failed, and HERDR_TESTS_REQUIRE_GIT is set"
        );
        return;
    }
    assert!(run(&["-C", &m, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "x"]));
    assert!(run(&["-C", &m, "branch", "--no-track", "upstream"]));
    let lane = dir.join("custom place/lane 1");
    let l = lane.to_string_lossy().into_owned();
    assert!(run(&["-C", &m, "worktree", "add", "-q", "-b", "lane-1", &l]));
    assert!(run(&[
        "-C",
        &l,
        "branch",
        "--set-upstream-to=upstream",
        "lane-1"
    ]));
    assert!(run(&[
        "-C",
        &l,
        "-c",
        "user.name=t",
        "-c",
        "user.email=t@t",
        "commit",
        "-q",
        "--allow-empty",
        "-m",
        "ahead"
    ]));
    assert!(run(&[
        "-C",
        &m,
        "-c",
        "user.name=t",
        "-c",
        "user.email=t@t",
        "commit",
        "-q",
        "--allow-empty",
        "-m",
        "behind"
    ]));
    assert!(run(&["-C", &m, "branch", "-f", "upstream", "main"]));
    let sub = lane.join("src");
    assert!(std::fs::create_dir_all(&sub).is_ok());
    let sub = sub.to_string_lossy().into_owned();
    let out = std::process::Command::new("sh")
        .args([
            "-c",
            GIT_LOOK,
            "sh",
            &m,
            &l,
            &format!("{l}/"),
            &sub,
            "/nonexistent",
        ])
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default();
    let _ = std::fs::remove_dir_all(&dir);
    let common = format!("{m}/.git");
    assert!(
        out.contains(&format!("P\t{m}\t{common}\t{m}\tmain\t0\t0\n")),
        "{out}"
    );
    assert!(
        out.contains(&format!("P\t{l}\t{common}\t{l}\tlane-1\t1\t1\n")),
        "{out}"
    );
    assert!(
        out.contains(&format!("P\t{l}/\t{common}\t{l}\tlane-1\t1\t1\n")),
        "{out}"
    );
    assert!(
        out.contains(&format!("P\t{sub}\t{common}\t{l}\tlane-1\t1\t1\n")),
        "{out}"
    );
    assert!(out.contains("P\t/nonexistent\n"), "{out}");
    assert_eq!(out.matches("\nR\t").count() + usize::from(out.starts_with("R\t")), 1, "{out}");
    assert!(out.contains(&format!("worktree {l}\n")) && out.contains("branch refs/heads/lane-1\n"), "{out}");
    assert!(out.contains("\nE\nP\t"), "{out}");
}
use serde_json::{Value, json};
#[test]
fn deacon_line_quotes_any_machine_name_as_one_word() {
    let line = deacon_line("Wolf's \"box\" $(rm -rf ~) `x`; echo");
    // The brief is one single-quoted word; the only way out of it is '\''.
    let brief = line.rsplit_once(" -lic 'claude \"$0\"' ").map(|(_, b)| b).unwrap_or("");
    assert!(brief.starts_with('\'') && brief.ends_with('\''));
    assert!(brief.contains(r"Wolf'\''s"));
    // A real shell reads it back as the exact brief, nothing run.
    let said = std::process::Command::new("sh")
        .arg("-c")
        .arg(format!("printf %s {brief}"))
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default();
    assert!(said.contains("(Wolf's \"box\" $(rm -rf ~) `x`; echo)"), "{said}");
    // No cd: the Deacon starts in its own folder, given as terminal.run's cwd.
    assert!(line.starts_with("exec \"${SHELL:-/bin/sh}\" -lic "));
    assert!(!line.contains("Config"));
    assert!(deacon_line("").contains("Deacon for this computer;"));
    assert!(deacon_line("a\nb").contains("(ab)"));
}
#[test]
fn canonical_deacon_prefers_the_oldest_labelled_then_the_deacon_space() {
    let doc = json!({"spaces":[
        {"id":"s1","name":"botd","tabs":[{"id":"a"}]},
        {"id":"s2","name":"Deacon","tabs":[{"id":"x"},{"id":"y"}]}
    ]});
    let t = |id: &str, labels: Value, created: u64, status: &str| json!({
        "address":id,"state":"live","labels":labels,"created_ms":created,"status":{"state":status}
    });
    // Duplicate labels: the oldest wins, a federated one never counts.
    let both = json!([
        t("t9", json!({"role":"deacon"}), 50, "idle"),
        t("t3", json!({"role":"deacon"}), 10, "working"),
        t("server/t1", json!({"role":"deacon"}), 1, "idle"),
    ]);
    assert_eq!(canonical_deacon(&both, &doc).as_deref(), Some("t3"));
    // No label: the first unlabelled agent of the deacon space, by tab.
    let fallback = json!([
        t("t5", json!({"herdr.space":"s2","herdr.tab":"y"}), 1, "idle"),
        t("t6", json!({"herdr.space":"s2","herdr.tab":"x"}), 9, "working"),
        t("t7", json!({"herdr.space":"s2","herdr.tab":"x","role":"pm"}), 0, "idle"),
        t("t8", json!({"herdr.space":"s1","herdr.tab":"a"}), 0, "idle"),
        t("t4", json!({"herdr.space":"s2","herdr.tab":"x"}), 0, ""),
    ]);
    assert_eq!(canonical_deacon(&fallback, &doc).as_deref(), Some("t6"));
    // None at all: a start may launch.
    let none = json!([t("t8", json!({"herdr.space":"s1"}), 0, "idle"),
        json!({"address":"t2","state":"finished","labels":{"role":"deacon"}})]);
    assert_eq!(canonical_deacon(&none, &doc), None);
}
#[test]
fn open_file_events_are_read_and_bounded() {
    let event = |data: Value| json!({"jsonrpc":"2.0","method":"event","params":{"type":"open_file","terminal":"server/t7","seq":9,"data":data}});
    assert_eq!(
        open_file_event(&event(json!({"path":"/w/a.rs","line":12}))),
        Some(json!({"terminal":"server/t7","path":"/w/a.rs","line":12,"seq":9}))
    );
    assert_eq!(
        open_file_event(&event(json!({"path":"/w/a.rs"}))).map(|v| v["line"].clone()),
        Some(json!(0))
    );
    assert_eq!(open_file_event(&event(json!({"path":"rel.rs"}))), None);
    assert_eq!(open_file_event(&event(json!({"path":"/a\nb"}))), None);
    let other = json!({"method":"event","params":{"type":"status","terminal":"t1","data":{"path":"/x"}}});
    assert_eq!(open_file_event(&other), None);
}
#[test]
fn file_reads_parse_a_terminal_and_a_bounded_path() {
    assert_eq!(
        TabEdit::parse(r#"{"op":"file.read","terminal":"t3","path":"src/a.rs"}"#),
        Some(TabEdit::FileRead { terminal: "t3".into(), path: "src/a.rs".into(), limit: FILE_LINES })
    );
    // The phone's offline copies ask for fewer lines; never more than a tap reads.
    assert_eq!(
        TabEdit::parse(r#"{"op":"file.read","terminal":"t3","path":"a.md","limit":2000}"#),
        Some(TabEdit::FileRead { terminal: "t3".into(), path: "a.md".into(), limit: 2000 })
    );
    assert_eq!(TabEdit::parse(r#"{"op":"file.read","terminal":"t3","path":"a.md","limit":0}"#), None);
    let over = format!(r#"{{"op":"file.read","terminal":"t3","path":"a.md","limit":{}}}"#, FILE_LINES + 1);
    assert_eq!(TabEdit::parse(&over), None);
    assert_eq!(TabEdit::parse(r#"{"op":"file.read","terminal":"t3","path":""}"#), None);
    assert_eq!(TabEdit::parse(r#"{"op":"file.read","path":"/a"}"#), None);
    assert_eq!(TabEdit::parse(r#"{"op":"file.read","terminal":"t3","path":"/a
b"}"#), None);
}
#[test]
fn a_new_project_window_is_a_layout_tab_that_renames_for_good() {
    let mut doc = json!({"spaces":[{"id":"s1","name":"monopoly","tabs":[]}]});
    let tab = window_tab("mobile-1-9", "t44", "p9", "claude");
    add_window_tab(&mut doc, "s1", "monopoly", &Value::Null, &tab).unwrap();
    add_window_tab(&mut doc, "s1", "monopoly", &Value::Null, &tab).unwrap();
    assert_eq!(doc["spaces"][0]["tabs"].as_array().unwrap().len(), 1, "added once");
    let terminals = json!([{"address":"t44","state":"live","labels":{"herdr.space":"s1","herdr.tab":"mobile-1-9","parent":"t5"},"title":"Fix tests","status":{}}]);
    let mut view = json!({"pane_id":"t44"});
    project(&mut view, &terminals, &doc).unwrap();
    assert_eq!(view["tabs"][0]["named"], false, "goes by its task until renamed");
    // A rename finds it in the layout and names it for good.
    rename_tab(&mut doc, "s1", "mobile-1-9", "review").unwrap();
    project(&mut view, &terminals, &doc).unwrap();
    assert_eq!((view["tabs"][0]["label"].clone(), view["tabs"][0]["named"].clone()), (json!("review"), json!(true)));
}

#[test]
fn a_pms_group_reaches_the_phone_herdr_group_first() {
    let doc = json!({"spaces":[{"id":"s1","name":"work","tabs":[{"id":"x"}]}]});
    let terminals = json!([
        {"address":"t5","state":"live","labels":{"herdr.space":"s1","herdr.tab":"x","role":"pm","project":"app","herdr.group":"herdr"},"title":"pm","status":{}},
        {"address":"t6","state":"live","labels":{"herdr.space":"s1","herdr.tab":"x","role":"pm","project":"web","group":"not-ours"},"title":"pm","status":{}},
        {"address":"t7","state":"live","labels":{"herdr.space":"s1","herdr.tab":"x","role":"pm","herdr.group":"x".repeat(129)},"title":"pm","status":{}},
        {"address":"t8","state":"live","labels":{"herdr.space":"s1","herdr.tab":"x","role":"pm","project":"api","herdr.group":"new","group":"old"},"title":"pm","status":{}},
        {"address":"t9","state":"live","labels":{"herdr.space":"s1","herdr.tab":"x","role":"pm","project":"cli"},"title":"pm","status":{}}]);
    let mut view = json!({"pane_id":"t5"});
    project(&mut view, &terminals, &doc).unwrap();
    let group = |id: &str| view["panes"].as_array().unwrap().iter().find(|p| p["id"] == id).unwrap()["group"].clone();
    let old = |id: &str| view["panes"].as_array().unwrap().iter().find(|p| p["id"] == id).unwrap()["old_group"].clone();
    assert_eq!(group("t5"), "herdr");
    // herdr.group ?? group (factory-r8f.8): the older label groups too, and is said on its own.
    assert_eq!(group("t6"), "not-ours");
    assert_eq!(old("t6"), "not-ours");
    assert_eq!(group("t8"), "new", "herdr.group comes first");
    assert_eq!(old("t8"), "old");
    assert_eq!(group("t9"), "");
    assert_eq!(old("t9"), "");
    assert_eq!(group("t7"), "", "an overlong label is no group");
}

#[test]
fn a_parked_agent_survives_a_refresh_loose_and_still_under_its_pm() {
    let doc = json!({"spaces":[{"id":"s1","name":"work","tabs":[{"id":"x"}]}]});
    let terminals = json!([
        {"address":"t5","state":"live","labels":{"herdr.space":"s1","herdr.tab":"x","role":"pm","project":"app"},"title":"pm","status":{}},
        {"address":"t44","state":"live","labels":{"herdr.space":"","herdr.tab":"","parent":"t5","agent.kind":"claude"},"title":"Fix tests","status":{"state":"working"}}]);
    let mut view = json!({"pane_id":"t5"});
    for _ in 0..2 {
        project(&mut view, &terminals, &doc).unwrap();
        let parked = view["panes"].as_array().unwrap().iter().find(|p| p["id"] == "t44").unwrap().clone();
        assert_eq!(parked["workspace_id"], "loose");
        assert_eq!(parked["tab_id"], "t44");
        assert_eq!(parked["parent"], "t5");
        assert_eq!(parked["status"], "working");
        assert!(!view["workspaces"].as_array().unwrap().iter().any(|s| s["id"] == ""), "no blank-named space");
    }
}

#[test]
fn a_window_whose_tab_was_not_saved_keeps_the_layout_failure_as_its_source() {
    use std::error::Error as _;
    let error = Error::WindowNotPlaced(Box::new(Error::Rpc { kind: "denied".into(), message: "read-only".into() }));
    // The layout write's own error, typed, as the source (boxed: Error holds itself).
    let source = error.source().and_then(|s| s.downcast_ref::<Box<Error>>()).map(|b| &**b);
    assert!(matches!(source, Some(Error::Rpc { kind, .. }) if kind == "denied"));
    assert!(matches!(&error, Error::WindowNotPlaced(cause) if matches!(**cause, Error::Rpc { .. })));
    assert!(error.to_string().starts_with("The window started, but its tab could not be saved in the layout"));
    assert!(error.to_string().contains("read-only"));
}

#[test]
fn a_window_of_a_lead_the_layout_lacks_gets_a_space_there_and_renames() {
    // A PM only labels place (herdr.space s9, not in herdr-app's layout),
    // and one in no space at all.
    let terminals = json!([
        {"address":"t5","state":"live","labels":{"herdr.space":"s9","herdr.tab":"x","role":"pm","project":"research-ui"},"cwd":"/w/monopoly","title":"pm","status":{}},
        {"address":"t6","state":"live","labels":{"role":"pm","project":"incident-fixes"},"cwd":"/w/other","title":"pm","status":{}}]);
    let mut doc = json!({"spaces":[{"id":"s1","name":"work","tabs":[]}]});
    let mut view = json!({"pane_id":"t5"});
    project(&mut view, &terminals, &doc).unwrap();
    assert_eq!(window_space(&view, "s9", "t5"), ("s9".to_owned(), "monopoly".to_owned()));
    let tab = window_tab("mobile-1-9", "t44", "p9", "claude");
    add_window_tab(&mut doc, "s9", "monopoly", &json!("/w/monopoly"), &tab).unwrap();
    add_window_tab(&mut doc, "s9", "monopoly", &json!("/w/monopoly"), &tab).unwrap();
    assert_eq!(doc["spaces"][1]["tabs"].as_array().unwrap().len(), 1, "added once");
    let mut terminals = terminals;
    terminals.as_array_mut().unwrap().push(json!({"address":"t44","state":"live","labels":{"herdr.space":"s9","herdr.tab":"mobile-1-9","parent":"t5"},"title":"Fix tests","status":{}}));
    project(&mut view, &terminals, &doc).unwrap();
    assert!(view["panes"].as_array().unwrap().iter().any(|p| p["id"] == "t5" && p["workspace_id"] == "s9"), "the lead keeps its space");
    rename_tab(&mut doc, "s9", "mobile-1-9", "review").unwrap();
    project(&mut view, &terminals, &doc).unwrap();
    let renamed = view["tabs"].as_array().unwrap().iter().find(|t| t["id"] == "mobile-1-9").unwrap().clone();
    assert_eq!((renamed["label"].clone(), renamed["named"].clone()), (json!("review"), json!(true)));
    // A lead in no space: a space of its own, named after its project.
    let (id, name) = window_space(&view, "loose", "t6");
    assert!(id.starts_with("mobile-") && id != "loose");
    assert_eq!(name, "incident-fixes");
    // A layout space without a tab list gets one.
    let mut bare = json!({"spaces":[{"id":"s2","name":"b"}]});
    add_window_tab(&mut bare, "s2", "b", &Value::Null, &tab).unwrap();
    assert_eq!(bare["spaces"][0]["tabs"][0]["id"], "mobile-1-9");
}

#[test]
fn window_moves_keep_their_own_list_in_projects_order() {
    let ids = |v: &[&str]| v.iter().map(|x| x.to_string()).collect::<Vec<_>>();
    let w = |p: &str| OrderScope::Windows(p.to_owned());
    // As herdr-projects-order's test_item_79: its own list beside the others.
    let got = order_move(&json!({"repos":[],"projects":{"monopoly":["cleanup","qos"]}}), &w("research-ui"), "t1s7", "t1s6", false,
        &ids(&["t1s6", "t1s7", "tab:s3/4"])).unwrap().unwrap();
    assert_eq!(got, json!({"repos":[],"projects":{"monopoly":["cleanup","qos"]},"windows":{"research-ui":["t1s7","t1s6","tab:s3/4"]}}));
    // Windows that ended leave the list at the next move; a new one joins.
    let again = order_move(&got, &w("research-ui"), "t1new", "t1s6", false, &ids(&["t1s6", "t1new"])).unwrap().unwrap();
    assert_eq!(again["windows"]["research-ui"], json!(["t1new", "t1s6"]));
    // Nothing moves: the same place, a name not shown (the lead), or onto itself.
    assert!(order_move(&again, &w("research-ui"), "t1new", "t1s6", false, &ids(&["t1new", "t1s6"])).unwrap().is_none());
    assert!(order_move(&again, &w("research-ui"), "t9r", "t1s6", false, &ids(&["t1new", "t1s6"])).unwrap().is_none());
    assert!(order_move(&again, &w("research-ui"), "t1s6", "t1s6", true, &ids(&["t1new", "t1s6"])).unwrap().is_none());
    // After, and a doc that was never written.
    let fresh = order_move(&Value::Null, &w("x#t1"), "a", "c", true, &ids(&["a", "b", "c"])).unwrap().unwrap();
    assert_eq!(fresh, json!({"repos":[],"projects":{},"windows":{"x#t1":["b","c","a"]}}));
    // A doc with no windows yet reads without the key, as the tool keeps it.
    assert_eq!(order_clean(&json!({"repos":["a"],"projects":{},"windows":{}})), json!({"repos":["a"],"projects":{}}));
}

#[test]
fn a_move_keeps_every_key_it_does_not_own_and_moves_groups() {
    let ids = |v: &[&str]| v.iter().map(|x| x.to_string()).collect::<Vec<_>>();
    // factory-r8f.8: a window's move used to drop the groups' order and any newer key.
    let doc = json!({"repos":["mono"],"projects":{"mono":["qos"]},"groups":["herdr","agents"],
        "grouped":{"herdr":["factory","aswap"]},"pinned":{"x":1},"future":["kept"]});
    let got = order_move(&doc, &OrderScope::Windows("factory".into()), "t2", "t1", false, &ids(&["t1", "t2"])).unwrap().unwrap();
    for key in ["repos", "projects", "groups", "grouped", "pinned", "future"] {
        assert_eq!(got[key], doc[key], "{key}");
    }
    assert_eq!(got["windows"]["factory"], json!(["t2", "t1"]));
    // The groups, and one group's projects, by the same rule; only that list changes.
    let groups = order_move(&doc, &OrderScope::Groups, "agents", "herdr", false, &ids(&["herdr", "agents"])).unwrap().unwrap();
    assert_eq!(groups["groups"], json!(["agents", "herdr"]));
    assert_eq!(groups["grouped"], doc["grouped"]);
    let inside = order_move(&doc, &OrderScope::Group("herdr".into()), "factory", "aswap", true, &ids(&["factory", "aswap", "newpm"])).unwrap().unwrap();
    assert_eq!(inside["grouped"]["herdr"], json!(["aswap", "factory", "newpm"]));
    assert_eq!(inside["groups"], doc["groups"]);
    // A new group's list starts from what is shown; a group's list is not a repo's.
    let fresh = order_move(&doc, &OrderScope::Group("agents".into()), "b", "a", false, &ids(&["a", "b"])).unwrap().unwrap();
    assert_eq!(fresh["grouped"], json!({"herdr":["factory","aswap"],"agents":["b","a"]}));
    assert_eq!(fresh["projects"], doc["projects"]);
    // Groups and grouped read only once something is stored, as the tool writes them.
    assert_eq!(order_clean(&json!({"repos":[],"projects":{},"groups":[],"grouped":{}})), json!({"repos":[],"projects":{}}));
}

#[test]
fn the_shared_drop_cases_move_the_list_they_name() {
    // t47c's fixture (home-manager-conf 8cfb8310, test-fixtures/order-cases.json), the phone's copy.
    let cases: Value = serde_json::from_str(include_str!("../../../../app/src/test/resources/order-cases.json")).unwrap();
    let mut moves = 0;
    for case in cases["drops"].as_array().unwrap() {
        let Some(m) = case["expect"].get("move") else { continue };
        let scope = OrderScope::parse(m["scope"].as_str().unwrap()).unwrap();
        let peers: Vec<String> = m["peers"].as_array().unwrap().iter().map(|x| x.as_str().unwrap().to_owned()).collect();
        let (id, target, after) = (m["id"].as_str().unwrap(), m["target"].as_str().unwrap(), m["after"].as_bool().unwrap());
        let got = order_move(&case["order"], &scope, id, target, after, &peers).unwrap().unwrap_or_else(|| panic!("{}", case["name"]));
        let (top, key) = scope.place();
        let list = match key { None => &got[top], Some(k) => &got[top][k] };
        let mut want: Vec<String> = peers.iter().filter(|x| *x != id).cloned().collect();
        let at = want.iter().position(|x| x == target).unwrap() + usize::from(after);
        want.insert(at, id.to_owned());
        assert_eq!(list, &json!(want), "{}", case["name"]);
        moves += 1;
    }
    assert!(moves >= 6, "the fixture's move cases: {moves}");
}

#[test]
fn a_list_at_its_cap_is_refused_out_loud_not_taken_for_a_no_op() {
    // Audit t483: a refusal at 1000 names was a silent success.
    let names: Vec<String> = (0..1000).map(|i| format!("p{i}")).collect();
    let doc = json!({"repos":[],"projects":{},"grouped":{"herdr":names}});
    let more: Vec<String> = names.iter().cloned().chain(["new".to_owned()]).collect();
    assert!(matches!(
        order_move(&doc, &OrderScope::Group("herdr".into()), "new", "p0", false, &more),
        Err(Error::Capacity)
    ));
    // At the cap itself, a move within it still works.
    assert!(order_move(&doc, &OrderScope::Group("herdr".into()), "p9", "p0", false, &names).unwrap().is_some());
}

#[test]
fn a_group_drop_sets_or_clears_herdr_group_only() {
    assert_eq!(
        TabEdit::parse(r#"{"op":"group.set","terminal":"t5","group":" herdr "}"#),
        Some(TabEdit::GroupSet { terminal: "t5".into(), group: Some("herdr".into()) })
    );
    assert_eq!(
        TabEdit::parse(r#"{"op":"group.set","terminal":"t5","group":null}"#),
        Some(TabEdit::GroupSet { terminal: "t5".into(), group: None })
    );
    for bad in [r#""group":"""#, r#""group":"none""#, r#""group":"a
b""#, r#""group":7"#] {
        let json = format!(r#"{{"op":"group.set","terminal":"t5",{bad}}}"#);
        assert_eq!(TabEdit::parse(&json), None, "{bad}");
    }
    let long = format!(r#"{{"op":"group.set","terminal":"t5","group":"{}"}}"#, "x".repeat(41));
    assert_eq!(TabEdit::parse(&long), None);
    assert_eq!(TabEdit::parse(r#"{"op":"group.set","terminal":"laptop/t5","group":"herdr"}"#), None);
    assert_eq!(TabEdit::parse(r#"{"op":"group.set","group":"herdr"}"#), None);
}

#[test]
fn order_moves_parse_their_scope() {
    assert_eq!(
        TabEdit::parse(r#"{"op":"order.move","scope":"group:herdr","id":"aswap","target":"factory","after":false,"shown":["factory","aswap"]}"#),
        Some(TabEdit::OrderMove { scope: OrderScope::Group("herdr".into()), id: "aswap".into(), target: "factory".into(), after: false, shown: vec!["factory".into(), "aswap".into()] })
    );
    assert!(matches!(TabEdit::parse(r#"{"op":"order.move","scope":"groups","id":"a","target":"b","after":true,"shown":[]}"#),
        Some(TabEdit::OrderMove { scope: OrderScope::Groups, .. })));
    assert!(matches!(TabEdit::parse(r#"{"op":"order.move","scope":"repo:","id":"a","target":"b","after":true,"shown":[]}"#),
        Some(TabEdit::OrderMove { scope: OrderScope::Repo(r), .. }) if r.is_empty()));
    for bad in ["group:", "windows:", "teams", "", "group:a\nb"] {
        let json = format!(r#"{{"op":"order.move","scope":"{bad}","id":"a","target":"b","after":true,"shown":[]}}"#);
        assert_eq!(TabEdit::parse(&json), None, "{bad}");
    }
    assert_eq!(TabEdit::parse(r#"{"op":"order.move","scope":"groups","id":"a","target":"a","after":true,"shown":[]}"#), None);
}

#[test]
fn a_project_window_works_for_its_lead_like_c_a_c() {
    let run = window_run("s1", "mobile-1-2", "t5", json!("/w/x"), "codex", 80, 24);
    assert_eq!(run["labels"]["parent"], "t5");
    assert_eq!(run["labels"]["herdr.space"], "s1");
    assert_eq!(run["labels"]["agent.kind"], "codex");
    assert_eq!(run["cwd"], "/w/x");
    assert!(run["labels"]["herdr.tab"].as_str().is_some_and(|t| t.starts_with("mobile-")));
    let shell = window_run("s1", "mobile-1-3", "t5", Value::Null, "shell", 80, 24);
    assert!(shell["line"].is_null() && shell["labels"]["agent.kind"].is_null());
    assert_eq!(shell["labels"]["parent"], "t5");
}

#[test]
fn tab_edits_parse_only_bounded_known_operations() {
    use super::TabEdit;
    assert_eq!(
        TabEdit::parse(r#"{"op":"tab.rename","space":"s1","tab":"a","name":" Fix "}"#),
        Some(TabEdit::Rename { space: "s1".into(), tab: "a".into(), name: "Fix".into() })
    );
    assert_eq!(
        TabEdit::parse(r#"{"op":"tab.move","space":"s1","tab":"a","index":2}"#),
        Some(TabEdit::Move { space: "s1".into(), tab: "a".into(), index: 2 })
    );
    assert_eq!(TabEdit::parse(r#"{"op":"tab.rename","space":"s1","tab":"a","name":"a\nb"}"#), None);
    assert_eq!(TabEdit::parse(r#"{"op":"tab.rm","space":"s1","tab":"a"}"#), None);
    assert_eq!(
        TabEdit::parse(r#"{"op":"deacon.start","name":"Macro (Google)"}"#),
        Some(TabEdit::DeaconStart { machine: "Macro (Google)".into() })
    );
    assert_eq!(
        TabEdit::parse(r#"{"op":"deacon.start"}"#),
        Some(TabEdit::DeaconStart { machine: String::new() })
    );
    assert_eq!(
        TabEdit::parse(r#"{"op":"git.look","paths":["/w/kache","/w/x y"]}"#),
        Some(TabEdit::GitLook { paths: vec!["/w/kache".into(), "/w/x y".into()] })
    );
    assert_eq!(TabEdit::parse(r#"{"op":"git.look","paths":["relative"]}"#), None);
    assert_eq!(TabEdit::parse(r#"{"op":"git.look","paths":[]}"#), None);
    assert_eq!(
        TabEdit::parse(r#"{"op":"space.open","folder":"/w/kache-wt"}"#),
        Some(TabEdit::SpaceOpen { folder: "/w/kache-wt".into() })
    );
    assert_eq!(TabEdit::parse(r#"{"op":"space.open","folder":"/w/a\nb"}"#), None);
    // A project's new window (the desktop's C-a c): its lead on this core only.
    assert_eq!(
        TabEdit::parse(r#"{"op":"window.new","space":"s1","lead":"t5","kind":"claude","folder":"/w/x"}"#),
        Some(TabEdit::WindowNew { space: "s1".into(), lead: "t5".into(), folder: Some("/w/x".into()), kind: "claude" })
    );
    assert_eq!(
        TabEdit::parse(r#"{"op":"window.new","space":"s1","lead":"t5","kind":"shell"}"#),
        Some(TabEdit::WindowNew { space: "s1".into(), lead: "t5".into(), folder: None, kind: "shell" })
    );
    assert_eq!(TabEdit::parse(r#"{"op":"window.new","space":"s1","lead":"laptop/t5","kind":"shell"}"#), None);
    assert_eq!(
        TabEdit::parse(r#"{"op":"windows.move","project":"same#t31","id":"t1c","target":"tab:s1/4","after":true,"shown":["t1c","tab:s1/4"]}"#),
        Some(TabEdit::OrderMove { scope: OrderScope::Windows("same#t31".into()), id: "t1c".into(), target: "tab:s1/4".into(), after: true, shown: vec!["t1c".into(), "tab:s1/4".into()] })
    );
    assert_eq!(TabEdit::parse(r#"{"op":"windows.move","project":"p","id":"a","target":"b","shown":[]}"#), None);
    assert_eq!(TabEdit::parse(r#"{"op":"windows.move","project":"p","id":"a\nb","target":"b","after":false,"shown":[]}"#), None);
    assert_eq!(TabEdit::parse(r#"{"op":"window.new","space":"s1","lead":"t5","kind":"vim"}"#), None);
    assert_eq!(TabEdit::parse(r#"{"op":"window.new","space":"s1","lead":"t5","kind":"shell","folder":"rel"}"#), None);
    assert_eq!(
        TabEdit::parse(r#"{"op":"pane.send","terminal":"t3","text":"I want to start a new project on server."}"#),
        Some(TabEdit::Send { terminal: "t3".into(), text: "I want to start a new project on server.".into() })
    );
    assert_eq!(TabEdit::parse(r#"{"op":"pane.send","terminal":"t3","text":"a\nb"}"#), None);
    assert_eq!(TabEdit::parse("tab.new"), None);
}

#[test]
fn tab_moves_and_renames_edit_the_layout_document() {
    let mut doc = json!({"spaces":[{"id":"s1","tabs":[{"id":"a","name":"A"},{"id":"b","name":"B"},{"id":"c","name":"C"}]}]});
    tab_mut(&mut doc, "s1", "b").unwrap()["name"] = json!("Bee");
    let tabs = tabs_mut(&mut doc, "s1").unwrap();
    let item = tabs.remove(2);
    tabs.insert(0, item);
    let names: Vec<_> = doc["spaces"][0]["tabs"].as_array().unwrap().iter().map(|t| t["name"].as_str().unwrap().to_owned()).collect();
    assert_eq!(names, ["C", "A", "Bee"]);
    assert!(tabs_mut(&mut doc, "nope").is_err());
}

use super::*;
#[test]
fn an_attach_reply_resize_and_data_in_one_read_come_out_in_order() -> Result<()> {
    // A negotiated attach: the reply on channel 0, the initial RESIZE at
    // byte 0 of channel 5, then its first paint, all in one read.
    let mut bytes = Vec::new();
    write_frame(&mut bytes, 0, 0, br#"{"id":4,"result":{"channel":5}}"#)?;
    let mut size = Vec::from(100u16.to_le_bytes());
    size.extend(30u16.to_le_bytes());
    write_frame(&mut bytes, 5, 3, &size)?;
    write_frame(&mut bytes, 5, 0, b"paint")?;
    let mut decoder = Decoder::default();
    decoder.bytes.extend_from_slice(&bytes);
    let reply = decoder.next()?.map(|f| (f.channel, f.kind));
    // What the call() that read the reply leaves behind stays buffered, in order.
    assert_eq!(reply, Some((0, 0)));
    let resize = decoder.next()?;
    assert_eq!(resize.as_ref().map(|f| (f.channel, f.kind)), Some((5, 3)));
    assert_eq!(resize.and_then(|f| resize_frame(&f.bytes)), Some((100, 30)));
    assert_eq!(decoder.next()?.map(|f| (f.channel, f.kind, f.bytes)), Some((5, 0, b"paint".to_vec())));
    assert_eq!(decoder.next()?, None);
    Ok(())
}
#[test]
fn fragmented_and_coalesced_frames_survive_idle_reads() -> Result<()> {
    let mut bytes = Vec::new();
    write_frame(&mut bytes, 7, 0, b"hello")?;
    write_frame(&mut bytes, 0, 0, b"{}")?;
    for split in 0..bytes.len() {
        let mut decoder = Decoder::default();
        let mut received = Vec::new();
        decoder.bytes.extend_from_slice(&bytes[..split]);
        while let Some(frame) = decoder.next()? {
            received.push(frame);
        }
        decoder.bytes.extend_from_slice(&bytes[split..]);
        while let Some(frame) = decoder.next()? {
            received.push(frame);
        }
        assert_eq!(
            received,
            vec![
                Frame {
                    channel: 7,
                    kind: 0,
                    bytes: b"hello".to_vec()
                },
                Frame {
                    channel: 0,
                    kind: 0,
                    bytes: b"{}".to_vec()
                }
            ]
        );
    }
    Ok(())
}
#[test]
fn oversized_frame_fails_before_payload_allocation() {
    let mut decoder = Decoder { bytes: vec![0; 9] };
    decoder.bytes[5..].copy_from_slice(&((MAX_FRAME + 1) as u32).to_le_bytes());
    assert!(matches!(decoder.next(), Err(Error::Protocol(_))));
}
#[test]
fn app_document_and_labels_supply_spaces_tabs_and_status() -> Result<()> {
    let mut view = json!({"revision":0});
    project(
        &mut view,
        &json!([{"id":"t1","state":"live","title":"Agent","labels":{"herdr.space":"s1","herdr.tab":"a","role":"pm","project":"billing","agent.kind":"codex"},"status":{"state":"blocked","msg":"Run the migration?","kind":"question"},"status_ms":42},{"id":"t2","state":"live","labels":{"role":"none"},"parent":"t1","argv":["/usr/bin/claude"]},{"id":"t3","state":"live","cwd":"/home/w/botd","labels":{"herdr.space":"sp9","where":"botd / w1-backend"}},{"id":"t4","state":"live","cwd":"/home/w/zulip/","labels":{"herdr.space":"sp8"}}]),
        &json!({"spaces":[{"id":"s1","name":"Code","tabs":[{"id":"a","name":"Fix"}]}]}),
    )?;
    assert_eq!(view["workspaces"][0]["label"], "Code");
    assert_eq!(view["tabs"][0]["label"], "Fix");
    assert_eq!(view["panes"][0]["status"], "blocked");
    assert_eq!(view["panes"][0]["msg"], "Run the migration?");
    assert_eq!(view["panes"][0]["wait_kind"], "question");
    assert_eq!(view["panes"][0]["status_ms"], 42);
    assert_eq!(view["panes"][1]["msg"], "");
    assert_eq!(
        [
            &view["panes"][0]["role"],
            &view["panes"][0]["project"],
            &view["panes"][0]["kind"]
        ],
        ["pm", "billing", "codex"]
    );
    assert_eq!(
        [
            &view["panes"][1]["parent"],
            &view["panes"][1]["kind"],
            &view["panes"][1]["role"]
        ],
        ["t1", "", ""]
    );
    // Each pane says which agent runs in it and how input reaches it.
    let provider = |i: usize| ["provider", "send_now", "history"].map(|k| view["panes"][i][k].clone());
    assert_eq!(provider(0), [json!("codex"), json!(""), json!("codex")]);
    assert_eq!(provider(1), [json!("claude-code"), json!("ctrl+enter"), json!("claude")]);
    assert_eq!(provider(2), [json!("shell"), json!(""), json!("")]);
    let label = |id: &str| {
        view["workspaces"]
            .as_array()
            .and_then(|spaces| spaces.iter().find(|s| s["id"] == id))
            .map(|s| s["label"].clone())
    };
    assert_eq!(label("sp9"), Some(json!("botd")));
    assert_eq!(label("sp8"), Some(json!("zulip")));
    assert_eq!(view["panes"][1]["workspace_id"], "loose");
    assert_eq!(view["panes"][1]["role"], "");
    Ok(())
}
#[test]
fn discovery_lists_self_first_then_online_peers_and_drops_unsafe_names() -> Result<()> {
    let peers = discovery_peers(&json!({
        "Self": {"HostName":"server","DNSName":"server.tail.ts.net.","OS":"linux"},
        "Peer": {
            "a": {"HostName":"zed","DNSName":"zed.tail.ts.net.","OS":"linux","Online":false},
            "b": {"HostName":"laptop","DNSName":"laptop.tail.ts.net.","OS":"linux","Online":true},
            "c": {"HostName":"evil","DNSName":"-oProxyCommand=x.","OS":"linux","Online":true},
            "d": {"HostName":"ipad","DNSName":"","TailscaleIPs":["100.64.0.9"],"OS":"iOS","Online":true}
        }
    }))?;
    let hosts: Vec<_> = peers
        .iter()
        .map(|p| p["host"].as_str().unwrap_or(""))
        .collect();
    assert_eq!(
        hosts,
        [
            "laptop.tail.ts.net",
            "server.tail.ts.net",
            "100.64.0.9",
            "zed.tail.ts.net"
        ]
    );
    assert_eq!(peers[1]["self"], true);
    Ok(())
}
#[test]
fn project_handles_large_fleets_above_legacy_limits() -> Result<()> {
    // 300 spaces (>256), 1200 live terminals (>1024), and 1200 tabs (>512)
    // including overlap with doc spaces/tabs so HashSet deduplication is exercised.
    let doc_spaces: Vec<Value> = (0..200)
        .map(|i| {
            json!({
                "id": format!("sp{i}"),
                "name": format!("Space {i}"),
                "tabs": [{"id": format!("tab{i}"), "name": format!("DocTab {i}")}]
            })
        })
        .collect();
    let mut terminals = Vec::with_capacity(1200);
    for i in 0..1200 {
        let sp = format!("sp{}", i % 300);
        let tab = if i < 200 {
            format!("tab{i}")
        } else {
            format!("t{i}")
        };
        terminals.push(json!({
            "id": format!("p{i}"),
            "state": "live",
            "title": format!("Term {i}"),
            "labels": {"herdr.space": sp, "herdr.tab": tab}
        }));
    }
    let mut view = json!({"revision": 0});
    project(
        &mut view,
        &Value::Array(terminals),
        &json!({"spaces": doc_spaces}),
    )?;
    assert_eq!(view["workspaces"].as_array().map(Vec::len), Some(300));
    assert_eq!(view["tabs"].as_array().map(Vec::len), Some(1200));
    assert_eq!(view["panes"].as_array().map(Vec::len), Some(1200));
    assert_eq!(view["revision"], 1);
    Ok(())
}
#[test]
fn discovery_caps_peers_at_1024_without_capacity_error() -> Result<()> {
    let mut peer_map = serde_json::Map::new();
    for i in 0..1100 {
        peer_map.insert(
            format!("k{i}"),
            json!({
                "HostName": format!("host-{i}"),
                "DNSName": format!("host-{i}.tail.ts.net."),
                "OS": "linux",
                "Online": true
            }),
        );
    }
    let peers = discovery_peers(&json!({
        "Self": {"HostName": "server", "DNSName": "server.tail.ts.net.", "OS": "linux"},
        "Peer": peer_map
    }))?;
    assert_eq!(peers.len(), 1024);
    Ok(())
}
