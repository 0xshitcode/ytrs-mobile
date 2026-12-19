//! Android's media controls: the app's own `MediaSession` (`aeri.MediaService`, a
//! foreground service with a MediaStyle notification), driven over JNI.
//!
//! Transport controls travel the other way — the service's buttons call the app's
//! `nativeEvent`, and the app hands them to its audio engine (`media.rs`); the
//! handler `attach` receives is therefore unused here. It stays in the signature so
//! the same code runs on every platform.

use std::fmt;

use crate::{MediaControlEvent, MediaMetadata, MediaPlayback, PlatformConfig};

/// A platform-specific error.
#[derive(Debug)]
pub struct Error(String);

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Error {}

/// A handle to OS media controls.
pub struct MediaControls;

impl MediaControls {
    /// Create media controls with the specified config (unused on Android).
    pub fn new(_config: PlatformConfig) -> Result<Self, Error> {
        Ok(Self)
    }

    /// Attach the media control events to a handler. On Android the events reach the
    /// app through its own JNI glue instead; see the module's note.
    pub fn attach<F>(&mut self, _event_handler: F) -> Result<(), Error>
    where
        F: Fn(MediaControlEvent) + Send + 'static,
    {
        glue::media_attach();
        Ok(())
    }

    /// Detach the event handler and stop the playback's service.
    pub fn detach(&mut self) -> Result<(), Error> {
        glue::media_detach();
        Ok(())
    }

    /// Set the current playback status.
    pub fn set_playback(&mut self, playback: MediaPlayback) -> Result<(), Error> {
        let (state, pos_ms) = match playback {
            MediaPlayback::Stopped => (0, 0),
            MediaPlayback::Paused { progress } => (1, ms(progress.map(|p| p.0))),
            MediaPlayback::Playing { progress } => (2, ms(progress.map(|p| p.0))),
        };
        glue::media_state(state, pos_ms);
        Ok(())
    }

    /// Set the metadata of the currently playing media item.
    pub fn set_metadata(&mut self, metadata: MediaMetadata) -> Result<(), Error> {
        glue::media_metadata(
            metadata.title.unwrap_or_default(),
            metadata.artist.unwrap_or_default(),
            metadata.album.unwrap_or_default(),
            metadata.cover_url.unwrap_or_default(),
            ms(metadata.duration),
        );
        Ok(())
    }
}

fn ms(d: Option<std::time::Duration>) -> i64 {
    d.map(|d| d.as_millis().min(i64::MAX as u128) as i64).unwrap_or(0)
}

/// The JNI calls into the app's Java glue (`aeri.AeriActivity`). The activity object
/// comes from `ndk-context`, which `android-activity` fills in before the app runs.
mod glue {
    use jni::objects::{JObject, JString, JValue};
    use jni::sys::jlong;
    use jni::{JNIEnv, JavaVM};

    fn with_java<R>(f: impl FnOnce(&mut JNIEnv, &JObject) -> R) -> Option<R> {
        let ctx = ndk_context::android_context();
        let vm = unsafe { JavaVM::from_raw(ctx.vm().cast()) }.ok()?;
        let mut guard = vm.attach_current_thread().ok()?;
        let env: &mut JNIEnv = &mut guard;
        // ANativeActivity.clazz is a global reference the system owns: borrow only.
        let activity = std::mem::ManuallyDrop::new(unsafe { JObject::from_raw(ctx.context().cast()) });
        Some(f(env, &activity))
    }

    fn call(env: &mut JNIEnv, activity: &JObject, name: &str, sig: &str, args: &[JValue]) {
        if let Ok(class) = env.get_object_class(activity) {
            let _ = env.call_static_method(&class, name, sig, args);
        }
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
    }

    pub fn media_attach() {
        with_java(|env, activity| call(env, activity, "mediaAttach", "()V", &[]));
    }

    pub fn media_detach() {
        with_java(|env, activity| call(env, activity, "mediaDetach", "()V", &[]));
    }

    pub fn media_state(state: i32, pos_ms: jlong) {
        with_java(|env, activity| call(env, activity, "mediaState", "(IJ)V", &[JValue::Int(state), JValue::Long(pos_ms)]));
    }

    pub fn media_metadata(title: &str, artist: &str, album: &str, cover: &str, duration_ms: jlong) {
        with_java(|env, activity| {
            let strings: Vec<Option<JString>> = [title, artist, album, cover]
                .iter()
                .map(|s| env.new_string(s).ok())
                .collect();
            let null = JObject::null();
            let mut vals: Vec<JValue> = Vec::with_capacity(5);
            for s in &strings {
                let obj: &JObject = match s {
                    Some(s) => s,
                    None => &null,
                };
                vals.push(JValue::Object(obj));
            }
            vals.push(JValue::Long(duration_ms));
            call(env, activity, "mediaMetadata", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;J)V", &vals);
        });
    }
}
