//! Small JNI boundary. Networking is owned by remote session workers; inspect
//! is a bounded background operation invoked by the Java executor.
use crate::{remote, shell};
use jni::{
    JNIEnv, JavaVM,
    objects::{GlobalRef, JClass, JObject, JString},
    sys::{jboolean, jint, jlong, jstring},
};
use std::sync::{Mutex, OnceLock};
use zeroize::Zeroizing;

struct AndroidContext {
    _vm: JavaVM,
    _application: GlobalRef,
}
static ANDROID_CONTEXT: OnceLock<AndroidContext> = OnceLock::new();
static INITIALIZE: Mutex<()> = Mutex::new(());

fn bounded_string(
    env: &mut JNIEnv<'_>,
    value: &JString<'_>,
    limit: usize,
) -> jni::errors::Result<Option<Zeroizing<String>>> {
    if value.is_null() {
        return Ok(None);
    }
    let length = env.call_method(value, "length", "()I", &[])?.i()?;
    if length < 0 || length as usize > limit {
        return Ok(None);
    }
    let value = Zeroizing::new(String::from(env.get_string(value)?));
    Ok((value.len() <= limit).then_some(value))
}
fn fail(env: &mut JNIEnv<'_>, message: &str) {
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/IllegalStateException", message);
    }
}
fn result_string(env: &mut JNIEnv<'_>, result: remote::Result<String>) -> jstring {
    match result {
        Ok(value) => match env.new_string(value) {
            Ok(value) => value.into_raw(),
            Err(_) => {
                fail(env, "Cannot return remote result");
                std::ptr::null_mut()
            }
        },
        Err(error) => {
            fail_with(env, &error);
            std::ptr::null_mut()
        }
    }
}
/// Throws `RemoteError(kind, coreKind, message)`: Java decides by the kind, never the text
/// (audit E). Falls back to an IllegalStateException if the class cannot be made.
fn fail_with(env: &mut JNIEnv<'_>, error: &remote::Error) {
    if env.exception_check().unwrap_or(true) {
        return;
    }
    let message = error.to_string();
    if throw_remote_error(env, error.kind().as_str(), error.core_kind().unwrap_or(""), &message).is_err() {
        let _ = env.exception_clear();
        fail(env, &message);
    }
}
fn throw_remote_error(env: &mut JNIEnv<'_>, kind: &str, core_kind: &str, message: &str) -> jni::errors::Result<()> {
    let kind = env.new_string(kind)?;
    let core_kind = env.new_string(core_kind)?;
    let message = env.new_string(message)?;
    let error = env.new_object(
        "dev/herdr/android/RemoteError",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
        &[
            jni::objects::JValue::Object(&kind),
            jni::objects::JValue::Object(&core_kind),
            jni::objects::JValue::Object(&message),
        ],
    )?;
    env.throw(jni::objects::JThrowable::from(error))
}
fn read(env: &mut JNIEnv<'_>, value: &JString<'_>, limit: usize) -> Option<Zeroizing<String>> {
    match bounded_string(env, value, limit) {
        Ok(Some(value)) => Some(value),
        _ => {
            fail(env, "Invalid or oversized remote argument");
            None
        }
    }
}

#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_initialize(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    context: JObject<'_>,
) {
    let _guard = INITIALIZE
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    if ANDROID_CONTEXT.get().is_some() {
        return;
    }
    let initialize = || -> jni::errors::Result<AndroidContext> {
        let application = env
            .call_method(
                context,
                "getApplicationContext",
                "()Landroid/content/Context;",
                &[],
            )?
            .l()?;
        if application.is_null() {
            return Err(jni::errors::Error::NullPtr("application context"));
        }
        let application = env.new_global_ref(application)?;
        let vm = env.get_java_vm()?;
        // SAFETY: JavaVM is process-lived and application is a retained global
        // ref. INITIALIZE plus OnceLock serialize this sole initialization.
        // SurfaceView GPUI uses its own activity global and does not initialize
        // ndk-context; no NativeActivity entry point is used by this application.
        unsafe {
            ndk_context::initialize_android_context(
                vm.get_java_vm_pointer().cast(),
                application.as_obj().as_raw().cast(),
            );
        }
        Ok(AndroidContext {
            _vm: vm,
            _application: application,
        })
    };
    match initialize() {
        Ok(context) => {
            let _ = ANDROID_CONTEXT.set(context);
        }
        Err(_) => fail(&mut env, "Could not initialize Android application context"),
    }
}

#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_inspect(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    config: JString<'_>,
) -> jstring {
    let Some(config) = read(&mut env, &config, 8192) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::inspect(&config))
}

/// Canonical profile fields for pasted Iroh text and a relay URL. Parsing
/// only: safe on the UI thread.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_irohTarget(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    text: JString<'_>,
    relay: JString<'_>,
) -> jstring {
    // Larger than the parser's limits so oversized text gets its specific error.
    let Some(text) = read(&mut env, &text, 8192) else {
        return std::ptr::null_mut();
    };
    let Some(relay) = read(&mut env, &relay, 2048) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::iroh_target(&text, &relay))
}

/// Reports the client grid and negotiates surface interest in the initial hello.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_connectGrid(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    config: JString<'_>,
    credentials: JString<'_>,
    grid: JString<'_>,
    surface_active: jboolean,
) -> jlong {
    let Some(config) = read(&mut env, &config, 8192) else {
        return 0;
    };
    let Some(credentials) = read(&mut env, &credentials, remote::MAX_CREDENTIAL_JSON) else {
        return 0;
    };
    let Some(grid) = read(&mut env, &grid, 64) else {
        return 0;
    };
    match remote::connect_credentials_grid(&config, &credentials, &grid, surface_active != 0) {
        Ok(handle) => handle as jlong,
        Err(error) => {
            fail(&mut env, &error.to_string());
            0
        }
    }
}

#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_connect(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    config: JString<'_>,
    credentials: JString<'_>,
) -> jlong {
    let Some(config) = read(&mut env, &config, 8192) else {
        return 0;
    };
    let Some(credentials) = read(&mut env, &credentials, remote::MAX_CREDENTIAL_JSON) else {
        return 0;
    };
    match remote::connect_credentials(&config, &credentials) {
        Ok(handle) => handle as jlong,
        Err(error) => {
            fail(&mut env, &error.to_string());
            0
        }
    }
}

#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_poll(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    since: jlong,
    mirror: jboolean,
) -> jstring {
    result_string(
        &mut env,
        remote::poll(handle as u64, since as u64, mirror != 0),
    )
}
#[cfg(feature = "android-ui")]
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_pollTerminal(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    since: jlong,
    since_chrome: jlong,
    generation: jlong,
    host_id: JString<'_>,
    shortcuts: JString<'_>,
) -> jstring {
    let Some(host_id) = read(&mut env, &host_id, 1024) else {
        return std::ptr::null_mut();
    };
    let Some(shortcuts) = read(&mut env, &shortcuts, crate::model::MAX_SHORTCUT_JSON) else {
        return std::ptr::null_mut();
    };
    result_string(
        &mut env,
        remote::poll_terminal(
            handle as u64,
            since as u64,
            since_chrome as u64,
            generation,
            &host_id,
            &shortcuts,
        ),
    )
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_input(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    pane: JString<'_>,
    command: JString<'_>,
) -> jstring {
    let Some(pane) = read(&mut env, &pane, 1024) else {
        return std::ptr::null_mut();
    };
    let Some(command) = read(&mut env, &command, crate::model::MAX_COMMAND_JSON) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::input(handle as u64, &pane, &command))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_focus(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    pane: JString<'_>,
) -> jstring {
    let Some(pane) = read(&mut env, &pane, 1024) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::focus(handle as u64, &pane))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_focusTab(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    tab: JString<'_>,
) -> jstring {
    let Some(tab) = read(&mut env, &tab, 1024) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::focus_tab(handle as u64, &tab))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_focusWorkspace(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    workspace: JString<'_>,
) -> jstring {
    let Some(workspace) = read(&mut env, &workspace, 1024) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::focus_workspace(handle as u64, &workspace))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_sessionAction(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    action: JString<'_>,
) -> jstring {
    // JSON edits (space ids, folders, a git look over many folders) are far
    // longer than the plain action names; TabEdit::parse bounds each field.
    let Some(action) = read(&mut env, &action, crate::core_session::MAX_ACTION) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::session_action(handle as u64, &action))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_scrollHeld(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    delta: jlong,
    latest: jboolean,
) -> jstring {
    result_string(&mut env, Ok(remote::scroll_held(delta, latest != 0)))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_savePane(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    pane: JString<'_>,
    path: JString<'_>,
) -> jboolean {
    let Some(pane) = read(&mut env, &pane, 1024) else {
        return 0;
    };
    let Some(path) = read(&mut env, &path, 4096) else {
        return 0;
    };
    match remote::save_pane(u64::try_from(handle).unwrap_or(0), &pane, &path) {
        Ok(saved) => u8::from(saved),
        Err(error) => {
            fail(&mut env, &error.to_string());
            0
        }
    }
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_holdNote(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    pane: JString<'_>,
    title: JString<'_>,
    note: JString<'_>,
    cols: jint,
    rows: jint,
) -> jlong {
    let (Some(pane), Some(title), Some(note)) = (
        read(&mut env, &pane, 1024),
        read(&mut env, &title, 4096),
        read(&mut env, &note, 4096),
    ) else {
        return 0;
    };
    let size = |value: jint| u16::try_from(value.clamp(0, 400)).unwrap_or(80);
    match remote::hold_note(&pane, &title, &note, size(cols), size(rows)) {
        Ok(id) => id as jlong,
        Err(error) => {
            fail(&mut env, &error.to_string());
            0
        }
    }
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_openSaved(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    path: JString<'_>,
) -> jlong {
    let Some(path) = read(&mut env, &path, 4096) else {
        return 0;
    };
    match remote::open_saved(&path) {
        Ok(id) => id as jlong,
        Err(error) => {
            fail(&mut env, &error.to_string());
            0
        }
    }
}
/// A held message, typed into the attach `attach` only (the one on screen
/// at Wolf's tap). Blocks: Java calls it from the outbox's thread.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_compose(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    attach: jlong,
    text: JString<'_>,
) -> jstring {
    let Some(text) = read(&mut env, &text, crate::model::MAX_TEXT_BYTES) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::compose(handle as u64, attach as u64, &text))
}
/// The send-now key of `provider` (its view name) pressed on the attach
/// `attach` only, while that agent still works and within `within_ms` (see
/// `remote::press`). Blocks: Java calls it from a worker thread.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_press(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    attach: jlong,
    provider: JString<'_>,
    within_ms: jlong,
) -> jstring {
    let Some(provider) = read(&mut env, &provider, 32) else {
        return std::ptr::null_mut();
    };
    let within = std::time::Duration::from_millis(u64::try_from(within_ms).unwrap_or(0));
    result_string(&mut env, remote::press(handle as u64, attach as u64, &provider, within))
}
/// A bounded transcript read of the pane `terminal` (see `remote::read_transcript`).
/// Blocks: Java calls it from a worker thread.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_readTranscript(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    terminal: JString<'_>,
    lines: jint,
    max_bytes: jint,
) -> jstring {
    let Some(terminal) = read(&mut env, &terminal, 1024) else {
        return std::ptr::null_mut();
    };
    let (Ok(lines), Ok(max_bytes)) = (usize::try_from(lines), usize::try_from(max_bytes)) else {
        fail(&mut env, "Invalid or oversized remote argument");
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::read_transcript(handle as u64, &terminal, lines, max_bytes))
}
/// `terminal.put` for an image the phone picked, snapped or pasted: its bytes
/// go to the terminal's machine over the core connection; the reply names the
/// path. Blocks: Java calls it from a worker thread.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_putFile(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    terminal: JString<'_>,
    name: JString<'_>,
    data: jni::objects::JByteArray<'_>,
) -> jstring {
    let Some(terminal) = read(&mut env, &terminal, 1024) else {
        return std::ptr::null_mut();
    };
    let Some(name) = read(&mut env, &name, 256) else {
        return std::ptr::null_mut();
    };
    let bytes = match env.convert_byte_array(&data) {
        Ok(bytes) => bytes,
        Err(_) => {
            fail(&mut env, "Invalid or oversized remote argument");
            return std::ptr::null_mut();
        }
    };
    result_string(&mut env, remote::put_file(handle as u64, &terminal, &name, bytes))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_scrollLocal(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    delta: jlong,
    generation: jlong,
    title: JString<'_>,
    status: JString<'_>,
    shortcuts: JString<'_>,
) -> jstring {
    let Some(title) = read(&mut env, &title, 1024) else {
        return std::ptr::null_mut();
    };
    let Some(status) = read(&mut env, &status, 4096) else {
        return std::ptr::null_mut();
    };
    let Some(shortcuts) = read(&mut env, &shortcuts, 65536) else {
        return std::ptr::null_mut();
    };
    let paint = remote::UiPaint {
        generation,
        title: &title,
        status: &status,
        shortcuts: &shortcuts,
    };
    result_string(&mut env, remote::scroll_local(handle as u64, delta, paint))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_scrollLocalOnly(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    delta: jlong,
) -> jstring {
    result_string(&mut env, remote::scroll_local_only(handle as u64, delta))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_fileRefs(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    result_string(&mut env, remote::file_refs(handle as u64))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_scrollTo(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    offset: jlong,
) -> jstring {
    result_string(&mut env, remote::scroll_to(handle as u64, offset))
}
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_close(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    remote::close(handle as u64);
}

/// Waits up to `wait_ms` for session `handle`'s native work to end: see
/// [`remote::await_exit`]. Blocks: worker threads only.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_awaitExit(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    wait_ms: jlong,
) -> jboolean {
    let wait = std::time::Duration::from_millis(u64::try_from(wait_ms).unwrap_or(0));
    u8::from(remote::await_exit(handle as u64, wait))
}

/// The phone shows (true) or parks (false) this session: see [`remote::set_visible`].
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_setVisible(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    visible: jboolean,
) {
    // A session already closed has nothing to show or hide.
    let _ = remote::set_visible(handle as u64, visible != 0);
}

/// The phone's link machine opens or closes this session's input: see
/// [`remote::set_input_allowed`]. Takes the session's state lock briefly.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_setInputAllowed(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    allowed: jboolean,
) {
    // A session already closed takes nothing anyway.
    let _ = remote::set_input_allowed(handle as u64, allowed != 0);
}

/// Session `handle`'s input epoch while its gate is open, -1 while it is
/// closed or the session is gone: see [`remote::input_epoch`].
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_inputEpoch(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jlong {
    match remote::input_epoch(handle as u64) {
        Ok(Some(epoch)) => jlong::try_from(epoch).unwrap_or(jlong::MAX),
        Ok(None) | Err(_) => -1,
    }
}

/// The phone wants proof number `probe` of this session's link: see [`remote::probe`].
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_probe(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    probe: jlong,
) {
    // A session already closed has nothing to prove; its race is lost anyway.
    let _ = remote::probe(handle as u64, probe.max(0) as u64);
}

/// The phone's network changed: see [`remote::network_changed`]. Cheap: a
/// value bumped that each Iroh connection's follower wakes on.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_networkChanged(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    remote::network_changed();
}

/// Wolf used the phone (item 71): see [`remote::used`]. Cheap: an atomic store.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_used(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    remote::used();
}

/// Opens a raw login shell. Blocks for the SSH handshake: Java's worker only.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_openShell(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    config: JString<'_>,
    credentials: JString<'_>,
    columns: jint,
    rows: jint,
) -> jlong {
    let Some(config) = read(&mut env, &config, 8192) else {
        return 0;
    };
    let Some(credentials) = read(&mut env, &credentials, remote::MAX_CREDENTIAL_JSON) else {
        return 0;
    };
    let columns = columns.clamp(2, 1000) as u16;
    let rows = rows.clamp(1, 1000) as u16;
    match shell::open(&config, &credentials, columns, rows) {
        Ok(handle) => handle as jlong,
        Err(error) => {
            fail(&mut env, &error.to_string());
            0
        }
    }
}

/// Sends one mailbox command; false means the input queue was full.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_shellInput(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    command: JString<'_>,
) -> jboolean {
    let Some(command) = read(&mut env, &command, crate::model::MAX_COMMAND_JSON) else {
        return 0;
    };
    match shell::input(handle as u64, &command) {
        Ok(sent) => u8::from(sent),
        Err(error) => {
            fail(&mut env, &error.to_string());
            0
        }
    }
}

#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_shellAlive(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jboolean {
    u8::from(shell::alive(handle as u64))
}

/// Whether the host ended the shell (it exited), not a lost connection.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_shellExited(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jboolean {
    u8::from(shell::exited(handle as u64))
}

/// The shell's screen text for copying, or null once it is closed.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_shellText(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    shell::text(handle as u64)
        .and_then(|text| env.new_string(text).ok())
        .map_or(std::ptr::null_mut(), |text| text.into_raw())
}

/// Never blocks: the SSH connection ends on a background thread.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_closeShell(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    shell::close(handle as u64);
}

#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_discover(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    result_string(&mut env, remote::discover(handle as u64))
}

/// A new Ed25519 device key. Blocks only on the OS random number generator.
#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_herdr_android_RemoteNative_generateIdentity(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    comment: JString<'_>,
) -> jstring {
    let Some(comment) = read(&mut env, &comment, 128) else {
        return std::ptr::null_mut();
    };
    result_string(&mut env, remote::generate_identity(&comment))
}
