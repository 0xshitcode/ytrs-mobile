package aeri;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * The playback's foreground service: a MediaSession (lock screen, Quick Settings and
 * Bluetooth controls) and the ongoing notification Android wants with it. The Rust
 * side's media controls (the `souvlaki` Android backend) call {@link #state} and
 * {@link #metadata}; the session's buttons call back through
 * {@link AeriActivity#nativeEvent}. The event numbers are that file's.
 */
public class MediaService extends Service implements AudioManager.OnAudioFocusChangeListener {
    private static final String TAG = "aeri";
    private static final int NOTIFICATION_ID = 1001;
    private static final String CHANNEL_ID = "playback";

    // nativeEvent codes for transport controls (see AeriActivity and src/android.rs).
    static final int MEDIA_PLAY = 10;
    static final int MEDIA_PAUSE = 11;
    static final int MEDIA_NEXT = 12;
    static final int MEDIA_PREV = 13;
    static final int MEDIA_STOP = 14;
    static final int MEDIA_SEEK = 15;

    static volatile MediaService current;

    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focus;
    private boolean focusHeld;

    /** How the notification's buttons show now. */
    private String title = "";
    private String artist = "";
    private Bitmap cover;
    private boolean playing;
    private long durationMs;
    private long positionMs;

    // ---------------------------------------------------------------- service

    @Override
    public void onCreate() {
        super.onCreate();
        current = this;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        session = new MediaSession(this, "Aeri");
        session.setCallback(new TransportCallback());
        session.setActive(true);
    }

    /** The session's buttons (play, pause, skip, stop, seek): each an event to the app. */
    private static class TransportCallback extends MediaSession.Callback {
        @Override
        public void onPlay() {
            AeriActivity.nativeEvent(MEDIA_PLAY, 0, 0);
        }

        @Override
        public void onPause() {
            AeriActivity.nativeEvent(MEDIA_PAUSE, 0, 0);
        }

        @Override
        public void onSkipToNext() {
            AeriActivity.nativeEvent(MEDIA_NEXT, 0, 0);
        }

        @Override
        public void onSkipToPrevious() {
            AeriActivity.nativeEvent(MEDIA_PREV, 0, 0);
        }

        @Override
        public void onStop() {
            AeriActivity.nativeEvent(MEDIA_STOP, 0, 0);
        }

        @Override
        public void onSeekTo(long posMs) {
            AeriActivity.nativeEvent(MEDIA_SEEK, 0, posMs);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION_ID, buildNotification());
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        current = null;
        abandonFocus();
        if (session != null) {
            session.setActive(false);
            session.release();
            session = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- from Rust

    /** Starts the service (and its foreground notification) if it isn't running. */
    static void ensure(Context ctx) {
        Intent i = new Intent(ctx, MediaService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, MediaService.class));
    }

    /**
     * The playback state: 0 stopped, 1 paused, 2 playing; `posMs` where it is.
     * Called from the Rust side's media controls.
     */
    public static void state(int state, long posMs) {
        MediaService s = current;
        if (s == null) {
            return;
        }
        s.playing = state == 2;
        s.positionMs = posMs;
        if (state == 0) {
            s.abandonFocus();
        } else {
            s.requestFocus();
        }
        s.update();
    }

    /**
     * What's playing. A blank title means nothing is. Called from the Rust side's
     * media controls.
     */
    public static void metadata(String title, String artist, String album, String coverPath, long durationMs) {
        MediaService s = current;
        if (s == null) {
            return;
        }
        s.title = title == null ? "" : title;
        s.artist = artist == null ? "" : artist;
        s.durationMs = durationMs;
        s.cover = coverPath == null || coverPath.isEmpty() ? null : BitmapFactory.decodeFile(coverPath);
        s.update();
    }

    // ---------------------------------------------------------------- internals

    private void update() {
        if (session == null) {
            return;
        }
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist);
        if (durationMs > 0) {
            meta.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
        }
        if (cover != null) {
            meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover);
        }
        session.setMetadata(meta.build());

        int st = playing ? PlaybackState.STATE_PLAYING : (title.isEmpty() ? PlaybackState.STATE_STOPPED : PlaybackState.STATE_PAUSED);
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
            | PlaybackState.ACTION_STOP | PlaybackState.ACTION_SEEK_TO
            | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        session.setPlaybackState(new PlaybackState.Builder()
            .setActions(actions)
            .setState(st, positionMs, playing ? 1.0f : 0.0f)
            .build());

        Notification n = buildNotification();
        android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIFICATION_ID, n);
    }

    private Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationChannel channel =
                new android.app.NotificationChannel(CHANNEL_ID, "Playback", android.app.NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(channel);
        }

        Intent open = new Intent(this, AeriActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, flags);

        Notification.Builder b = new Notification.Builder(this)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title.isEmpty() ? getString(android.R.string.untitled) : title)
            .setContentText(artist)
            .setContentIntent(content)
            .setOngoing(playing)
            .setShowWhen(false);

        if (Build.VERSION.SDK_INT >= 26) {
            b.setChannelId(CHANNEL_ID);
        }

        b.addAction(action(MEDIA_PREV, "Previous", android.R.drawable.ic_media_previous));
        b.addAction(action(playing ? MEDIA_PAUSE : MEDIA_PLAY, playing ? "Pause" : "Play",
            playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play));
        b.addAction(action(MEDIA_NEXT, "Next", android.R.drawable.ic_media_next));
        b.addAction(action(MEDIA_STOP, "Stop", android.R.drawable.ic_delete));

        if (session != null && Build.VERSION.SDK_INT >= 21) {
            Notification.MediaStyle style = new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2);
            b.setStyle(style);
        }
        return b.build();
    }

    private Notification.Action action(int code, String title, int icon) {
        Intent i = new Intent(this, MediaButtonReceiver.class);
        i.putExtra("code", code);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getBroadcast(this, code, i, flags);
        return new Notification.Action.Builder(icon, title, pi).build();
    }

    // ---------------------------------------------------------------- audio focus

    private void requestFocus() {
        if (focusHeld || audioManager == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(this)
                .build();
            focusHeld = audioManager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } else {
            focusHeld = audioManager.requestAudioFocus(this,
                AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
    }

    private void abandonFocus() {
        if (!focusHeld || audioManager == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && focus != null) {
            audioManager.abandonAudioFocusRequest(focus);
        } else {
            audioManager.abandonAudioFocus(this);
        }
        focusHeld = false;
    }

    @Override
    public void onAudioFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS
            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            // A call or another player: pause. (Ducking would need the audio side.)
            AeriActivity.nativeEvent(MEDIA_PAUSE, 0, 0);
        }
    }
}
