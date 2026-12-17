//! Listing a folder on a terminal's machine.

use super::*;

fn names(reply: &Value) -> Vec<String> {
    reply["entries"].as_array().into_iter().flatten().filter_map(|e| e["name"].as_str().map(str::to_owned)).collect()
}

#[test]
fn a_folder_lists_folders_first_then_by_name_with_size_and_time() {
    let out = "f\t120\t1795394359.5\tissues.jsonl\nd\t4096\t1795394000.0\tbackup\nf\t9\t1795394001.0\t.gitignore\n";
    let reply = folder_reply("/home/wolf/beads/drive-backups", out);
    assert_eq!(reply["folder"], true);
    assert_eq!(reply["queued"], true);
    assert_eq!(reply["path"], "/home/wolf/beads/drive-backups");
    assert_eq!(names(&reply), ["backup", ".gitignore", "issues.jsonl"]);
    assert_eq!(reply["entries"][0]["dir"], true);
    assert_eq!(reply["entries"][2]["size"], 120);
    assert_eq!(reply["entries"][2]["mtime"], 1795394359);
    assert_eq!(reply["more"], false);
}

#[test]
fn without_gnu_find_the_names_still_list_and_a_name_with_a_control_character_is_left_out() {
    let reply = folder_reply("/x", "b.txt\nsub/\nbad\u{7}name\n");
    assert_eq!(names(&reply), ["sub", "b.txt"]);
    assert_eq!(reply["entries"][0]["dir"], true);
    assert!(reply["entries"][1]["size"].is_null());
}

#[test]
fn a_long_folder_is_bounded_and_says_so() {
    let out: String = (0..FOLDER_ENTRIES + 7).map(|n| format!("f\t1\t1\tf{n:04}\n")).collect();
    let reply = folder_reply("/x", &out);
    assert_eq!(names(&reply).len(), FOLDER_ENTRIES);
    assert_eq!(reply["more"], true);
}

#[test]
fn the_folder_path_reaches_the_script_as_an_argument_never_as_script_text() {
    assert!(LIST_FOLDER.contains("\"$1\""));
    assert!(!LIST_FOLDER.contains("{"));
}
