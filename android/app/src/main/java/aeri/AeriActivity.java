package aeri;

import android.Manifest;
import android.app.NativeActivity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseArray;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The app's Activity, and every method the Rust side (src/android.rs) calls over JNI.
 * All of it is static on this class so Rust can find it through the activity object,
 * with no FindClass (which a native thread can't do for app classes).
 *
 * The event numbers below must match src/android.rs.
 */
public class AeriActivity extends NativeActivity {
    private static final String TAG = "aeri";

    static {
        System.loadLibrary("ytm_rs");
    }

    // What nativeEvent(IIJ)V's `what` says.
    static final int EVENT_WEBVIEW_CLOSED = 1;
    static final int EVENT_PICK_DONE = 2;
    static final int EVENT_PICK_CANCEL = 3;
    static final int EVENT_NEW_INTENT = 4;

    /** What Java tells Rust. `seq` names a picker; `val` carries a pick's count. */
    public static native void nativeEvent(int what, int seq, long val);

    static volatile AeriActivity current;

    /** Copies of picked documents, by request code, in the app's cache. */
    private static final SparseArray<String[]> pickPaths = new SparseArray<>();
    /** A "create document" or tree pick's answer, by request code. */
    private static final SparseArray<String> pickUri = new SparseArray<>();

    private WebView webview;

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        current = this; // before super, which starts the native side
        super.onCreate(savedInstanceState);
    }

    @Override
    protected void onDestroy() {
        runOnUiThread(() -> closeWebviewNow());
        current = null;
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        nativeEvent(EVENT_NEW_INTENT, 0, 0);
    }

    /** The link the app was (last) opened with, for the native side. */
    public static String intentData() {
        AeriActivity a = current;
        if (a == null) {
            return "";
        }
        Intent i = a.getIntent();
        Uri data = i == null ? null : i.getData();
        return data == null ? "" : data.toString();
    }

    @Override
    public void onBackPressed() {
        if (webview != null) {
            if (webview.canGoBack()) {
                webview.goBack();
            } else {
                runOnUiThread(() -> closeWebviewNow());
                nativeEvent(EVENT_WEBVIEW_CLOSED, 0, 0);
            }
            return;
        }
        super.onBackPressed();
    }

    // ---------------------------------------------------------------- small things

    /** Runs `c` on the UI thread and waits for it briefly; `dflt` when it can't run. */
    private static <T> T onUi(Callable<T> c, T dflt) {
        AeriActivity a = current;
        if (a == null) {
            return dflt;
        }
        final AtomicReference<T> out = new AtomicReference<>(dflt);
        final CountDownLatch latch = new CountDownLatch(1);
        a.runOnUiThread(() -> {
            try {
                out.set(c.call());
            } catch (Exception e) {
                Log.w(TAG, "onUi", e);
            }
            latch.countDown();
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return out.get();
    }

    private static void onUi(Runnable r) {
        onUi(() -> {
            r.run();
            return null;
        }, null);
    }

    public static void toast(String message) {
        AeriActivity a = current;
        if (a == null) {
            return;
        }
        onUi(() -> Toast.makeText(a, message, Toast.LENGTH_LONG).show());
    }

    /** Opens a link (or reveals a file) with the system's app for it. */
    public static void openInBrowser(String url) {
        AeriActivity a = current;
        if (a == null) {
            return;
        }
        try {
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            Intent i;
            if ("http".equals(scheme) || "https".equals(scheme)) {
                i = new Intent(Intent.ACTION_VIEW, uri);
            } else if ("file".equals(scheme)) {
                i = externalDoc(uri.getPath());
            } else {
                i = new Intent(Intent.ACTION_VIEW, uri);
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "openInBrowser failed: " + url, e);
            toast(url);
        }
    }

    /**
     * A DocumentsUI address for a plain path on shared storage, which opens the Files
     * app at it (revealing the file, or its folder).
     */
    private static Intent externalDoc(String path) {
        String rel = path == null ? "" : path;
        String base = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (rel.startsWith(base)) {
            rel = rel.substring(base.length());
        }
        rel = rel.replaceFirst("^/+", "");
        Uri doc = Uri.parse("content://com.android.externalstorage.documents/document/primary%3A" + rel.replace("/", "%2F"));
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(doc, "vnd.android.document/directory");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    // ---------------------------------------------------------------- wake locks

    private static PowerManager.WakeLock wakeLock;

    /** Holds a partial wake lock while music plays: the CPU stays awake, screen off. */
    public static void wakeLock(boolean hold) {
        AeriActivity a = current;
        if (a == null) {
            return;
        }
        onUi(() -> {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) a.getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aeri:playback");
                wakeLock.setReferenceCounted(false);
            }
            if (hold) {
                if (!wakeLock.isHeld()) {
                    wakeLock.acquire();
                }
            } else if (wakeLock.isHeld()) {
                wakeLock.release();
            }
        });
    }

    /** Keeps the screen on and unlocked: a video on show, or the setting. */
    public static void keepScreenOn(boolean on) {
        AeriActivity a = current;
        if (a == null) {
            return;
        }
        onUi(() -> {
            if (on) {
                a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        });
    }

    private static WifiManager.MulticastLock multicastLock;

    /** Holds Wi-Fi multicast while looking for AirPlay and Cast speakers. */
    public static void multicastLock(boolean hold) {
        AeriActivity a = current;
        if (a == null) {
            return;
        }
        onUi(() -> {
            if (multicastLock == null) {
                WifiManager wm = (WifiManager) a.getApplicationContext().getSystemService(WIFI_SERVICE);
                multicastLock = wm.createMulticastLock("aeri:scan");
                multicastLock.setReferenceCounted(false);
            }
            if (hold) {
                if (!multicastLock.isHeld()) {
                    multicastLock.acquire();
                }
            } else if (multicastLock.isHeld()) {
                multicastLock.release();
            }
        });
    }

    // ---------------------------------------------------------------- storage

    /** Whether shared storage (`/sdcard`) may be read and written. */
    public static boolean storageGranted() {
        AeriActivity a = current;
        if (a == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return a.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    /** Sends the user to grant All files access (or asks on older Android). */
    public static void storageRequest() {
        AeriActivity a = current;
        if (a == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + a.getPackageName()));
                a.startActivity(i);
            } else {
                a.requestPermissions(new String[] {
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                }, 42);
            }
        } catch (Exception e) {
            Log.w(TAG, "storageRequest", e);
        }
    }

    // ---------------------------------------------------------------- document pickers

    /** The system's document picker: copies of the picked files land in the cache. */
    public static void pickOpen(int seq, String[] mimes, boolean multiple) {
        AeriActivity a = current;
        if (a == null) {
            nativeEvent(EVENT_PICK_CANCEL, seq, 0);
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            if (mimes == null || mimes.length == 0) {
                i.setType("*/*");
            } else if (mimes.length == 1) {
                i.setType(mimes[0]);
            } else {
                // Several kinds offered: the type stays open and the extras carry them.
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
            }
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
            a.startActivityForResult(i, seq);
        } catch (Exception e) {
            Log.w(TAG, "pickOpen", e);
            nativeEvent(EVENT_PICK_CANCEL, seq, 0);
        }
    }

    /** The system's "create a document" picker; the app writes out to it afterwards. */
    public static void pickSave(int seq, String name, String mime) {
        AeriActivity a = current;
        if (a == null) {
            nativeEvent(EVENT_PICK_CANCEL, seq, 0);
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mime == null || mime.isEmpty() ? "*/*" : mime);
            i.putExtra(Intent.EXTRA_TITLE, name);
            a.startActivityForResult(i, seq);
        } catch (Exception e) {
            Log.w(TAG, "pickSave", e);
            nativeEvent(EVENT_PICK_CANCEL, seq, 0);
        }
    }

    /** The system's folder picker, mapped back to a plain path where it can be. */
    public static void pickTree(int seq) {
        AeriActivity a = current;
        if (a == null) {
            nativeEvent(EVENT_PICK_CANCEL, seq, 0);
            return;
        }
        try {
            a.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), seq);
        } catch (Exception e) {
            Log.w(TAG, "pickTree", e);
            nativeEvent(EVENT_PICK_CANCEL, seq, 0);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) {
            nativeEvent(EVENT_PICK_CANCEL, requestCode, 0);
            return;
        }
        Uri uri = data.getData();
        if (uri == null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
            uri = data.getClipData().getItemAt(0).getUri();
        }
        if (uri == null) {
            nativeEvent(EVENT_PICK_CANCEL, requestCode, 0);
            return;
        }

        String action = data.getAction();
        if (Intent.ACTION_CREATE_DOCUMENT.equals(action)) {
            synchronized (pickUri) {
                pickUri.put(requestCode, uri.toString());
            }
            nativeEvent(EVENT_PICK_DONE, requestCode, 1);
            return;
        }
        if (Intent.ACTION_OPEN_DOCUMENT_TREE.equals(action)) {
            String path = treeToPath(uri);
            synchronized (pickUri) {
                pickUri.put(requestCode, path);
            }
            nativeEvent(EVENT_PICK_DONE, requestCode, path.isEmpty() ? 0 : 1);
            return;
        }

        // ACTION_OPEN_DOCUMENT: copy each picked document into the cache, off the UI thread.
        final ArrayList<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                uris.add(data.getClipData().getItemAt(i).getUri());
            }
        } else {
            uris.add(uri);
        }
        final int seq = requestCode;
        final File cache = getCacheDir();
        new Thread(() -> {
            String[] paths = new String[uris.size()];
            for (int i = 0; i < uris.size(); i++) {
                try {
                    String name = nameOf(uris.get(i));
                    File dest = new File(cache, "pick/" + seq + "-" + i + "-" + name);
                    dest.getParentFile().mkdirs();
                    copyUriToFile(uris.get(i), dest);
                    paths[i] = dest.getAbsolutePath();
                } catch (Exception e) {
                    Log.w(TAG, "copying a picked document", e);
                }
            }
            synchronized (pickUri) {
                pickPaths.put(seq, paths);
            }
            nativeEvent(EVENT_PICK_DONE, seq, paths.length);
        }, "aeri-pick").start();
    }

    /** The picked documents' copies in the cache (empty strings for any that failed). */
    public static String[] pickResultPaths(int seq) {
        synchronized (pickUri) {
            String[] paths = pickPaths.get(seq);
            pickPaths.remove(seq);
            return paths == null ? new String[0] : paths;
        }
    }

    /** A "create document" or tree pick's answer: a URI, or a plain path for a tree. */
    public static String pickResultUri(int seq) {
        synchronized (pickUri) {
            String uri = pickUri.get(seq);
            pickUri.remove(seq);
            return uri == null ? "" : uri;
        }
    }

    /** Copies the app's own `srcPath` out to a picked `content://` address. */
    public static boolean copyToUri(String uri, String srcPath) {
        AeriActivity a = current;
        if (a == null) {
            return false;
        }
        try (InputStream in = new FileInputStream(srcPath)) {
            OutputStream out = a.getContentResolver().openOutputStream(Uri.parse(uri));
            if (out == null) {
                return false;
            }
            try (OutputStream o = out) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    o.write(buf, 0, n);
                }
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "copyToUri", e);
            return false;
        }
    }

    /** Where a picked document is (or should be copied to) in the cache. */
    private static void copyUriToFile(Uri uri, File dest) throws Exception {
        AeriActivity a = current;
        try (InputStream in = a.getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    /** A document picker's name for `uri`, made safe for a file name. */
    private static String nameOf(Uri uri) {
        String last = uri.getLastPathSegment();
        if (last == null) {
            return "picked";
        }
        int colon = last.lastIndexOf(':');
        if (colon >= 0) {
            last = last.substring(colon + 1);
        }
        int slash = last.lastIndexOf('/');
        if (slash >= 0) {
            last = last.substring(slash + 1);
        }
        if (last.isEmpty()) {
            return "picked";
        }
        return last.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /**
     * The plain path a picked tree stands for, where it stands for one (primary shared
     * storage): the app's downloads and folder settings are plain paths. "" otherwise.
     */
    private static String treeToPath(Uri tree) {
        try {
            String id = DocumentsContract.getTreeDocumentId(tree);
            String base = Environment.getExternalStorageDirectory().getAbsolutePath();
            if ("primary".equals(id)) {
                return base;
            }
            if (id.startsWith("primary:")) {
                File dir = new File(base, id.substring("primary:".length()));
                if (dir.isDirectory() && dir.canWrite()) {
                    return dir.getAbsolutePath();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "treeToPath", e);
        }
        return "";
    }

    // ---------------------------------------------------------------- media session

    /**
     * Starts the playback's foreground service (its MediaSession and notification);
     * the Rust side's media controls call these four.
     */
    public static void mediaAttach() {
        AeriActivity a = current;
        if (a != null) {
            MediaService.ensure(a);
        }
    }

    /** Stops the playback's service and its notification. */
    public static void mediaDetach() {
        AeriActivity a = current;
        if (a != null) {
            MediaService.stop(a);
        }
    }

    /** The playback state: 0 stopped, 1 paused, 2 playing; `posMs` where it is. */
    public static void mediaState(int state, long posMs) {
        MediaService.state(state, posMs);
    }

    /** What's playing; a blank title means nothing is. */
    public static void mediaMetadata(String title, String artist, String album, String coverPath, long durationMs) {
        MediaService.metadata(title, artist, album, coverPath, durationMs);
    }

    // ---------------------------------------------------------------- the sign-in webview

    /** Opens the webview overlay on `url` with `ua` as its user agent ("" keeps it). */
    public static boolean webviewOpen(String url, String ua) {
        return onUi(() -> {
            AeriActivity a = current;
            if (a == null) {
                return false;
            }
            try {
                if (a.webview == null) {
                    WebView w = new WebView(a);
                    WebSettings s = w.getSettings();
                    s.setJavaScriptEnabled(true);
                    s.setDomStorageEnabled(true);
                    s.setDatabaseEnabled(true);
                    s.setJavaScriptCanOpenWindowsAutomatically(true);
                    s.setSupportMultipleWindows(false);
                    s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
                    CookieManager cm = CookieManager.getInstance();
                    cm.setAcceptCookie(true);
                    cm.setAcceptThirdPartyCookies(w, true);
                    w.setWebViewClient(new WebViewClient() {
                        @Override
                        public boolean shouldOverrideUrlLoading(WebView view, String url) {
                            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                                return false; // stays in the webview
                            }
                            try {
                                a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                            } catch (Exception ignored) {
                            }
                            return true;
                        }
                    });
                    w.setWebChromeClient(new WebChromeClient());
                    a.addContentView(w, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    a.webview = w;
                }
                if (ua != null && !ua.isEmpty()) {
                    a.webview.getSettings().setUserAgentString(ua);
                }
                a.webview.loadUrl(url);
                return true;
            } catch (Exception e) {
                Log.w(TAG, "webviewOpen", e);
                return false;
            }
        }, false);
    }

    /** The webview's current address ("" when there is no webview). */
    public static String webviewUrl() {
        return onUi(() -> {
            AeriActivity a = current;
            return a == null || a.webview == null ? "" : a.webview.getUrl();
        }, "");
    }

    /** The cookies the webview would send to `url`, in `Cookie` header form. */
    public static String webviewCookies(String url) {
        return onUi(() -> {
            String cookies = CookieManager.getInstance().getCookie(url);
            return cookies == null ? "" : cookies;
        }, "");
    }

    /** Closes the webview overlay. */
    public static void webviewClose() {
        AeriActivity a = current;
        if (a != null) {
            a.runOnUiThread(() -> a.closeWebviewNow());
        }
    }

    private void closeWebviewNow() {
        if (webview == null) {
            return;
        }
        ViewGroup parent = (ViewGroup) webview.getParent();
        if (parent != null) {
            parent.removeView(webview);
        }
        webview.destroy();
        webview = null;
    }

    /** Forgets every cookie the webview holds, so the next sign-in starts fresh. */
    public static void webviewClearCookies() {
        onUi(() -> {
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(null);
            cm.flush();
        });
    }
}
