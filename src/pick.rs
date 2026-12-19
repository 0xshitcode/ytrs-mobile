//! The system's file pickers, wherever they run.
//!
//! Desktop: the `rfd` dialogs (they block, so every caller runs them off the UI
//! thread). Android: the document picker intents (`aeri.AeriActivity`), which hand
//! back copies of picked files in the app's cache and a `content://` address to write
//! a saved file to — [`Save::commit`] carries the app's own copy out there.

use std::path::PathBuf;

/// A place to save a file to, from [`save_file`]. The app writes to [`Save::path`];
/// on Android [`Save::commit`] then copies that out to where it was picked.
pub struct Save {
    pub path: PathBuf,
    #[cfg(target_os = "android")]
    uri: String,
}

impl Save {
    /// A save to a plain path (not through a picker): on Android there is no outside
    /// address to copy out to, so [`Self::commit`] leaves the file where it is.
    pub fn new(path: PathBuf) -> Self {
        Self {
            path,
            #[cfg(target_os = "android")]
            uri: String::new(),
        }
    }

    /// After the file is written: on Android, copy it out to the picked address.
    pub fn commit(self) {
        #[cfg(target_os = "android")]
        if !self.uri.is_empty() && !crate::android::copy_to_uri(&self.uri, &self.path) {
            log::warn!("couldn't copy the saved file out to {}", self.uri);
        }
        #[cfg(not(target_os = "android"))]
        drop(self.path);
    }
}

/// One picker's filters: a name for them and the extensions in them.
type Filter<'a> = (&'a str, &'a [&'a str]);

/// One file, or nothing when the picker is closed.
pub fn pick_file(title: &str, filter: Filter<'_>) -> Option<PathBuf> {
    desktop::pick_file(title, filter)
}

/// Several files, or nothing when the picker is closed.
pub fn pick_files(title: &str, filter: Filter<'_>) -> Option<Vec<PathBuf>> {
    desktop::pick_files(title, filter)
}

/// A folder, or nothing when the picker is closed.
pub fn pick_folder(title: &str) -> Option<PathBuf> {
    desktop::pick_folder(title)
}

/// Where to save, with `file_name` offered as the name (the user may change it).
pub fn save_file(title: &str, file_name: &str, filter: Filter<'_>) -> Option<Save> {
    desktop::save_file(title, file_name, filter)
}

/// The one dialog for when something has gone wrong before there's a window
/// (a failed start).
pub fn error_dialog(title: &str, description: &str) {
    desktop::error_dialog(title, description);
}

/// The pickers of the platform the app was built for. Both look the same from above;
/// this module is where they part.
mod desktop {
    use super::{Filter, Save};

    #[cfg(not(target_os = "android"))]
    mod imp {
        use super::*;
        use std::path::PathBuf;

        fn dialog<'a>(title: &str, filter: Filter<'_>) -> rfd::FileDialog {
            let mut d = rfd::FileDialog::new().set_title(title);
            if !filter.1.is_empty() {
                d = d.add_filter(filter.0, filter.1);
            }
            d
        }

        pub fn pick_file(title: &str, filter: Filter<'_>) -> Option<PathBuf> {
            crate::ui::picking(|| dialog(title, filter).pick_file())
        }

        pub fn pick_files(title: &str, filter: Filter<'_>) -> Option<Vec<PathBuf>> {
            crate::ui::picking(|| dialog(title, filter).pick_files())
        }

        pub fn pick_folder(title: &str) -> Option<PathBuf> {
            crate::ui::picking(|| rfd::FileDialog::new().set_title(title).pick_folder())
        }

        pub fn save_file(title: &str, file_name: &str, filter: Filter<'_>) -> Option<Save> {
            let path = crate::ui::picking(|| dialog(title, filter).set_file_name(file_name).save_file())?;
            Some(Save { path })
        }

        pub fn error_dialog(title: &str, description: &str) {
            rfd::MessageDialog::new()
                .set_level(rfd::MessageLevel::Error)
                .set_title(title)
                .set_description(description)
                .set_buttons(rfd::MessageButtons::Ok)
                .show();
        }
    }

    #[cfg(target_os = "android")]
    mod imp {
        use super::*;
        use crate::android::PickResult;
        use std::path::PathBuf;

        /// What the app offers to the document picker for these extensions.
        fn mimes(filter: Filter<'_>) -> Vec<String> {
            fn add(out: &mut Vec<String>, m: &str) {
                let m = m.to_owned();
                if !out.contains(&m) {
                    out.push(m);
                }
            }
            let mut out = Vec::new();
            for ext in filter.1 {
                match *ext {
                    "jpg" | "jpeg" | "png" | "webp" | "gif" => add(&mut out, "image/*"),
                    "mp3" | "m4a" | "aac" | "opus" | "ogg" | "flac" | "wav" | "alac" | "mp4" | "mkv" | "webm" => add(&mut out, "audio/*"),
                    "json" => add(&mut out, "application/json"),
                    "jsonl" => add(&mut out, "application/x-ndjson"),
                    "lrc" | "txt" => add(&mut out, "text/*"),
                    _ => add(&mut out, "*/*"),
                }
            }
            if out.is_empty() {
                add(&mut out, "*/*");
            }
            out
        }

        /// Where picked and saved files wait in the app's cache.
        fn stage() -> PathBuf {
            let dir = crate::data_dir().join("pick");
            let _ = std::fs::create_dir_all(&dir);
            dir
        }

        pub fn pick_file(title: &str, filter: Filter<'_>) -> Option<PathBuf> {
            let _ = title;
            match crate::android::pick_documents(&mimes(filter), false) {
                PickResult::Paths(mut paths) => paths.pop(),
                _ => None,
            }
        }

        pub fn pick_files(title: &str, filter: Filter<'_>) -> Option<Vec<PathBuf>> {
            let _ = title;
            match crate::android::pick_documents(&mimes(filter), true) {
                PickResult::Paths(paths) if !paths.is_empty() => Some(paths),
                _ => None,
            }
        }

        pub fn pick_folder(title: &str) -> Option<PathBuf> {
            let _ = title;
            match crate::android::pick_folder() {
                PickResult::Folder(p) => Some(p),
                _ => None,
            }
        }

        pub fn save_file(title: &str, file_name: &str, filter: Filter<'_>) -> Option<Save> {
            let _ = title;
            let mime = mimes(filter).into_iter().next().unwrap_or_else(|| "*/*".to_owned());
            match crate::android::create_document(file_name, &mime) {
                PickResult::Uri(uri) => {
                    // The app writes its own copy first; `commit` carries it out.
                    let path = stage().join(file_name.rsplit('/').next().unwrap_or(file_name));
                    Some(Save { path, uri })
                }
                _ => None,
            }
        }

        pub fn error_dialog(title: &str, description: &str) {
            log::error!("{title}: {description}");
            crate::android::toast(&format!("{title}\n{description}"));
        }
    }

    pub use imp::*;
}
