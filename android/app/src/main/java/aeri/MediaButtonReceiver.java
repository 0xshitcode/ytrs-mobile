package aeri;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * The notification's media buttons. Each action carries the `nativeEvent` code for it
 * (see {@link AeriActivity}); the app's Rust side does the rest.
 */
public class MediaButtonReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        int code = intent.getIntExtra("code", 0);
        if (code != 0) {
            AeriActivity.nativeEvent(code, 0, 0);
        }
    }
}
