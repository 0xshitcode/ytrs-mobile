//! The Android side: JNI into the app's Java glue (`aeri.AeriActivity`, built from
//! `android/aeri/`) for what Android only does in Java — the sign-in webview, wake
//! locks, the system document pickers, toasts and opening links.
//!
//! Every Java method called here is a `static` on the activity's own class, so the
//! class is found through the activity object (`getClass()`) and never with
//! `FindClass`, which a native thread can't do for app classes. The activity pointer
//! from `ndk-context` is the `ANativeActivity.clazz` global reference: borrowed here,
//! never freed.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{LazyLock, Mutex, OnceLock};

use jni::objects::{JObject, JString, JValue, JValueOwned};
use jni::sys::{jint, jlong};
use jni::{JNIEnv, JavaVM, NativeMethod};

/// Events from Java's `nativeEvent(IIJ)V` (the `what` argument).
const EVENT_WEBVIEW_CLOSED: i32 = 1;
const EVENT_PICK_DONE: i32 = 2;
const EVENT_PICK_CANCEL: i32 = 3;
const EVENT_NEW_INTENT: i32 = 4;

/// The notification's and lock screen's transport controls (same `what` space).
pub const MEDIA_PLAY: i32 = 10;
pub const MEDIA_PAUSE: i32 = 11;
pub const MEDIA_NEXT: i32 = 12;
pub const MEDIA_PREV: i32 = 13;
pub const MEDIA_STOP: i32 = 14;
pub const MEDIA_SEEK: i32 = 15;

/// Where a picker left its result for [`PickResult`].
pub enum PickResult {
    /// Copies of picked documents in the app's cache.
    Paths(Vec<PathBuf>),
    /// A `content://` URI the app writes to with [`copy_to_uri`].
    Uri(String),
    /// A folder as a real path ("" when the picked tree isn't one).
    Folder(PathBuf),
    Cancelled,
}

static WAKE: OnceLock<egui::Context> = OnceLock::new();
static REGISTERED: OnceLock<()> = OnceLock::new();
static WEBVIEW_CLOSED: AtomicBool = AtomicBool::new(false);
static NEXT_SEQ: AtomicI32 = AtomicI32::new(1);
static PICKS: LazyLock<Mutex<HashMap<i32, crossbeam_channel::Sender<bool>>>> = LazyLock::new(|| Mutex::new(HashMap::new()));
/// The audio engine's door for transport controls: what [`MEDIA_PLAY`] and its
/// siblings name. Set by the media controls (`media.rs`) when they attach.
static MEDIA: Mutex<Option<Box<dyn Fn(i32, i64) + Send + Sync>>> = Mutex::new(None);

/// Hands transport controls (play, pause, skip, seek) from the notification and lock
/// screen to `f`, as the [`MEDIA_PLAY`]…[`MEDIA_SEEK`] codes.
pub fn set_media_events(f: impl Fn(i32, i64) + Send + Sync + 'static) {
    *MEDIA.lock().unwrap() = Some(Box::new(f));
}

/// The UI's context, woken when Java calls back (a link opened the app, a picker
/// finished). Set once from `main` when the app starts.
pub fn set_wake(ctx: egui::Context) {
    let _ = WAKE.set(ctx);
}

fn wake() {
    if let Some(ctx) = WAKE.get() {
        ctx.request_repaint();
    }
}

/// Runs `f` with a `JNIEnv` attached to this thread and the activity object. `f` picks
/// its own shape (a JNI step can fail midway), so it answers `Option`.
fn with_java<R>(f: impl FnOnce(&mut JNIEnv, &JObject) -> Option<R>) -> Option<R> {
    let ctx = ndk_context::android_context();
    let vm = unsafe { JavaVM::from_raw(ctx.vm().cast()) }.ok()?;
    let mut guard = vm.attach_current_thread().ok()?;
    let env: &mut JNIEnv = &mut guard;
    // ANativeActivity.clazz is a global reference the system owns: borrow it only.
    let activity = std::mem::ManuallyDrop::new(unsafe { JObject::from_raw(ctx.context().cast()) });
    register(env, &activity);
    f(env, &activity)
}

/// The activity's class: what all the glue's `static` methods live on.
fn glue_class<'a>(env: &mut JNIEnv<'a>, activity: &JObject) -> jni::errors::Result<jni::objects::JClass<'a>> {
    env.get_object_class(activity)
}

/// After a Java call: an exception thrown there would make every later call fail until
/// it's cleared. Described in the log, then cleared.
fn clear_exception(env: &mut JNIEnv) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

/// A `static` method on `aeri.AeriActivity`, its return read by `get` while the value
/// is alive. Java exceptions are logged and cleared.
fn call_with<R>(
    env: &mut JNIEnv,
    activity: &JObject,
    name: &str,
    sig: &str,
    args: &[JValue],
    get: impl FnOnce(&mut JNIEnv, JValueOwned) -> jni::errors::Result<R>,
) -> Option<R> {
    let class = glue_class(env, activity).ok()?;
    let out = env.call_static_method(&class, name, sig, args).ok();
    clear_exception(env);
    out.and_then(|v| get(env, v).ok())
}

fn void(env: &mut JNIEnv, activity: &JObject, name: &str, sig: &str, args: &[JValue]) {
    call_with(env, activity, name, sig, args, |_, _| Ok(()));
}

fn jbool(env: &mut JNIEnv, activity: &JObject, name: &str, sig: &str, args: &[JValue]) -> bool {
    call_with(env, activity, name, sig, args, |_, v| v.z()).unwrap_or(false)
}

fn jstring(env: &mut JNIEnv, activity: &JObject, name: &str, sig: &str, args: &[JValue]) -> String {
    call_with(env, activity, name, sig, args, |env, v| {
        let obj = v.l()?;
        if obj.is_null() {
            return Ok(String::new());
        }
        let js = JString::from(obj);
        Ok(env.get_string(&js)?.into())
    })
    .unwrap_or_default()
}

/// Register `nativeEvent` on the glue class, once. Lazy: it needs the activity, which
/// only exists after the app starts.
fn register(env: &mut JNIEnv, activity: &JObject) {
    if REGISTERED.get().is_some() {
        return;
    }
    if let Ok(class) = glue_class(env, activity) {
        let methods = [NativeMethod {
            name: "nativeEvent".into(),
            sig: "(IIJ)V".into(),
            fn_ptr: native_event as *mut std::ffi::c_void,
        }];
        if let Err(e) = env.register_native_methods(&class, &methods) {
            log::warn!("android: could not register nativeEvent: {e:?}");
        }
        clear_exception(env);
        let _ = REGISTERED.set(());
    }
}

/// What Java calls, on the thread Java called from (so its `env` is the one to use).
/// `seq` names a picker waiting in [`PICKS`]; `val` carries a document pick's count or
/// a new intent's marker.
extern "system" fn native_event(mut env: JNIEnv, _class: jni::objects::JClass, what: jint, seq: jint, val: jlong) {
    match what {
        EVENT_WEBVIEW_CLOSED => {
            WEBVIEW_CLOSED.store(true, Ordering::Relaxed);
            wake();
        }
        EVENT_PICK_DONE | EVENT_PICK_CANCEL => {
            if let Some(tx) = PICKS.lock().unwrap().remove(&seq) {
                let _ = tx.send(what == EVENT_PICK_DONE);
            }
            let _ = val;
            wake();
        }
        EVENT_NEW_INTENT => {
            if let Some(link) = intent_link_in(&mut env) {
                crate::deeplink::push(link);
            }
            wake();
        }
        MEDIA_PLAY..=MEDIA_SEEK => {
            if let Some(f) = MEDIA.lock().unwrap().as_ref() {
                f(what, val);
            }
        }
        _ => {}
    }
}

/// Registers `nativeEvent` as soon as the library loads: a media button can reach a
/// freshly started process before the app itself has called into Java. Here `FindClass`
/// sees the app's classes (the class loader that loaded the library is the app's).
#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: JavaVM, _reserved: *mut std::ffi::c_void) -> jint {
    if let Ok(mut env) = vm.attach_current_thread_permanently() {
        match env.find_class("aeri/AeriActivity") {
            Ok(class) => {
                let methods = [NativeMethod {
                    name: "nativeEvent".into(),
                    sig: "(IIJ)V".into(),
                    fn_ptr: native_event as *mut std::ffi::c_void,
                }];
                if let Err(e) = env.register_native_methods(&class, &methods) {
                    log::warn!("android: JNI_OnLoad could not register nativeEvent: {e:?}");
                }
                clear_exception(&mut env);
                let _ = REGISTERED.set(());
            }
            Err(e) => {
                log::warn!("android: JNI_OnLoad could not find the glue class: {e:?}");
                clear_exception(&mut env);
            }
        }
    }
    jni::sys::JNI_VERSION_1_6
}

/// The link that opened (or was handed to) the app, from the launch intent or the last
/// `onNewIntent`: a jam's, a theme's, or a YouTube Music or YouTube address.
fn intent_link_in(env: &mut JNIEnv) -> Option<crate::link::Link> {
    let ctx = ndk_context::android_context();
    let activity = std::mem::ManuallyDrop::new(unsafe { JObject::from_raw(ctx.context().cast()) });
    let raw = jstring(env, &activity, "intentData", "()Ljava/lang/String;", &[]);
    crate::link::parse(&raw)
}

/// The launch intent's link, for `main` to queue before the window opens.
pub fn intent_link() -> Option<crate::link::Link> {
    with_java(|env, activity| {
        let raw = jstring(env, activity, "intentData", "()Ljava/lang/String;", &[]);
        crate::link::parse(&raw)
    })
}

// --- wake locks and the screen ---

/// Holds a partial wake lock while `hold`: the CPU stays awake with the screen off, so
/// music keeps playing.
pub fn wake_lock(hold: bool) {
    with_java(|env, activity| Some(void(env, activity, "wakeLock", "(Z)V", &[JValue::Bool(hold.into())])));
}

/// Keeps the screen on and unlocked while `on` (a music video, or the setting).
pub fn keep_screen_on(on: bool) {
    with_java(|env, activity| Some(void(env, activity, "keepScreenOn", "(Z)V", &[JValue::Bool(on.into())])));
}

/// Holds the Wi-Fi multicast lock while `hold`, so mDNS can see AirPlay and Cast
/// speakers.
pub fn multicast_lock(hold: bool) {
    with_java(|env, activity| Some(void(env, activity, "multicastLock", "(Z)V", &[JValue::Bool(hold.into())])));
}

// --- small things ---

pub fn toast(message: &str) {
    with_java(|env, activity| {
        let msg = env.new_string(message).ok();
        if let Some(msg) = msg {
            void(env, activity, "toast", "(Ljava/lang/String;)V", &[JValue::Object(&msg)]);
        }
        Some(())
    });
}

/// Opens `url` (a link, or a `file://`/path) with the system's app for it.
pub fn open_uri(url: &str) {
    with_java(|env, activity| {
        let u = env.new_string(url).ok();
        if let Some(u) = u {
            void(env, activity, "openInBrowser", "(Ljava/lang/String;)V", &[JValue::Object(&u)]);
        }
        Some(())
    });
}

/// Whether the app may read and write shared storage (`/sdcard`): the downloads folder
/// and the folder picker need it.
pub fn storage_granted() -> bool {
    with_java(|env, activity| Some(jbool(env, activity, "storageGranted", "()Z", &[]))).unwrap_or(false)
}

/// Sends the user to the All files access setting for this app.
pub fn storage_request() {
    with_java(|env, activity| Some(void(env, activity, "storageRequest", "()V", &[])));
}

// --- the sign-in webview ---

/// Opens the webview overlay on `url` with an optional user agent (see
/// [`crate::proxy::FIREFOX_UA`]). False when a webview is already open.
pub fn webview_open(url: &str, user_agent: Option<&str>) -> bool {
    WEBVIEW_CLOSED.store(false, Ordering::Relaxed);
    with_java(|env, activity| {
        let jurl = env.new_string(url).ok()?;
        let jua = match user_agent {
            Some(ua) => Some(env.new_string(ua).ok()?),
            None => None,
        };
        let null = JObject::null();
        let ua: &JObject = match &jua {
            Some(ua) => ua,
            None => &null,
        };
        Some(jbool(env, activity, "webviewOpen", "(Ljava/lang/String;Ljava/lang/String;)Z", &[JValue::Object(&jurl), JValue::Object(ua)]))
    })
    .unwrap_or(false)
}

/// The webview's current address ("" while it loads the first one).
pub fn webview_url() -> String {
    with_java(|env, activity| Some(jstring(env, activity, "webviewUrl", "()Ljava/lang/String;", &[]))).unwrap_or_default()
}

/// The cookies the webview would send to `url`, in `Cookie` header form
/// (`"NAME=value; NAME2=value2"`), HttpOnly ones included.
pub fn webview_cookies(url: &str) -> String {
    with_java(|env, activity| {
        let jurl = env.new_string(url).ok()?;
        Some(jstring(env, activity, "webviewCookies", "(Ljava/lang/String;)Ljava/lang/String;", &[JValue::Object(&jurl)]))
    })
    .unwrap_or_default()
}

/// Closes the webview overlay.
pub fn webview_close() {
    with_java(|env, activity| Some(void(env, activity, "webviewClose", "()V", &[])));
}

/// Forgets every cookie in the webview, so the next sign-in starts fresh.
pub fn webview_clear_cookies() {
    with_java(|env, activity| Some(void(env, activity, "webviewClearCookies", "()V", &[])));
}

/// The user closed the webview (its Back).
pub fn webview_closed() -> bool {
    WEBVIEW_CLOSED.load(Ordering::Relaxed)
}

// --- document pickers ---

/// Waits for a picker Java started on `seq`; `done` says whether it produced a result.
fn await_pick(seq: i32) -> bool {
    let (tx, rx) = crossbeam_channel::bounded(1);
    PICKS.lock().unwrap().insert(seq, tx);
    rx.recv_timeout(std::time::Duration::from_secs(600)).unwrap_or(false)
}

fn next_seq() -> i32 {
    NEXT_SEQ.fetch_add(1, Ordering::Relaxed)
}

/// The system's document picker: copies of the picked files land in the app's cache.
pub fn pick_documents(mimes: &[String], multiple: bool) -> PickResult {
    let seq = next_seq();
    let opened = with_java(|env, activity| {
        let class = match glue_class(env, activity) {
            Ok(c) => c,
            Err(_) => return None,
        };
        let null = JObject::null();
        let array = env.new_object_array(mimes.len() as i32, "java/lang/String", &null);
        let Ok(array) = array else { return None };
        for (i, mime) in mimes.iter().enumerate() {
            let Ok(jm) = env.new_string(mime) else { continue };
            let _ = env.set_object_array_element(&array, i as i32, &jm);
        }
        let _ = env.call_static_method(&class, "pickOpen", "(I[Ljava/lang/String;Z)V", &[JValue::Int(seq), JValue::Object(&array), JValue::Bool(multiple.into())]);
        clear_exception(env);
        Some(true)
    })
    .unwrap_or(false);
    if !opened || !await_pick(seq) {
        return PickResult::Cancelled;
    }
    with_java(|env, activity| {
        let class = glue_class(env, activity).ok()?;
        let out = env.call_static_method(&class, "pickResultPaths", "(I)[Ljava/lang/String;", &[JValue::Int(seq)]).ok()?;
        clear_exception(env);
        let array = jni::objects::JObjectArray::from(out.l().ok()?);
        let len = env.get_array_length(&array).ok()? as i32;
        let mut paths = Vec::new();
        for i in 0..len {
            let obj = env.get_object_array_element(&array, i).ok()?;
            if obj.is_null() {
                continue;
            }
            let js = JString::from(obj);
            let s = env.get_string(&js).ok()?;
            paths.push(PathBuf::from(String::from(s)));
        }
        Some(PickResult::Paths(paths))
    })
    .unwrap_or(PickResult::Cancelled)
}

/// The system's "create a document" picker: where the app writes with [`copy_to_uri`].
/// The `name` is the file name offered (the user may change it).
pub fn create_document(name: &str, mime: &str) -> PickResult {
    let seq = next_seq();
    let opened = with_java(|env, activity| {
        let jname = env.new_string(name).ok()?;
        let jmime = env.new_string(mime).ok()?;
        void(env, activity, "pickSave", "(ILjava/lang/String;Ljava/lang/String;)V", &[JValue::Int(seq), JValue::Object(&jname), JValue::Object(&jmime)]);
        Some(true)
    })
    .unwrap_or(false);
    if !opened || !await_pick(seq) {
        return PickResult::Cancelled;
    }
    let uri = with_java(|env, activity| {
        let class = glue_class(env, activity).ok()?;
        let out = env.call_static_method(&class, "pickResultUri", "(I)Ljava/lang/String;", &[JValue::Int(seq)]).ok()?;
        clear_exception(env);
        let obj = out.l().ok()?;
        if obj.is_null() {
            return None;
        }
        let js = JString::from(obj);
        Some(String::from(env.get_string(&js).ok()?))
    })
    .unwrap_or_default();
    if uri.is_empty() {
        PickResult::Cancelled
    } else {
        PickResult::Uri(uri)
    }
}

/// The system's folder picker. Android's trees are URIs, but the app's downloads are
/// plain paths: the Java side maps the tree back to one ("" when it can't).
pub fn pick_folder() -> PickResult {
    let seq = next_seq();
    let opened = with_java(|env, activity| {
        void(env, activity, "pickTree", "(I)V", &[JValue::Int(seq)]);
        Some(true)
    })
    .unwrap_or(false);
    if !opened || !await_pick(seq) {
        return PickResult::Cancelled;
    }
    let path = with_java(|env, activity| {
        let class = glue_class(env, activity).ok()?;
        let out = env.call_static_method(&class, "pickResultUri", "(I)Ljava/lang/String;", &[JValue::Int(seq)]).ok()?;
        clear_exception(env);
        let obj = out.l().ok()?;
        if obj.is_null() {
            return Some(String::new());
        }
        let js = JString::from(obj);
        Some(String::from(env.get_string(&js).ok()?))
    })
    .unwrap_or_default();
    if path.is_empty() {
        PickResult::Cancelled
    } else {
        PickResult::Folder(PathBuf::from(path))
    }
}

/// Copies `src` out to the `content://` URI a "create document" picker returned.
pub fn copy_to_uri(uri: &str, src: &Path) -> bool {
    with_java(|env, activity| {
        let juri = env.new_string(uri).ok()?;
        let jsrc = env.new_string(src.to_string_lossy().as_ref()).ok()?;
        Some(jbool(env, activity, "copyToUri", "(Ljava/lang/String;Ljava/lang/String;)Z", &[JValue::Object(&juri), JValue::Object(&jsrc)]))
    })
    .unwrap_or(false)
}
