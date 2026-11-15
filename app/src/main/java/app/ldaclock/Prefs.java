package app.ldaclock;

import android.bluetooth.BluetoothCodecConfig;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** User settings plus a short on-device log shown in the app. */
final class Prefs {
    static final String TAG = "LdacLock";
    private static final int MAX_LOG_LINES = 40;

    private final SharedPreferences sp;

    Prefs(Context context) {
        sp = context.getApplicationContext().getSharedPreferences("ldaclock", Context.MODE_PRIVATE);
    }

    boolean enabled() {
        return sp.getBoolean("enabled", true);
    }

    void setEnabled(boolean value) {
        sp.edit().putBoolean("enabled", value).apply();
    }

    /** One of BluetoothCodecConfig.SAMPLE_RATE_*. */
    int sampleRate() {
        return sp.getInt("rate", BluetoothCodecConfig.SAMPLE_RATE_96000);
    }

    void setSampleRate(int value) {
        sp.edit().putInt("rate", value).apply();
    }

    /** One of BluetoothCodecConfig.BITS_PER_SAMPLE_*. */
    int bits() {
        return sp.getInt("bits", BluetoothCodecConfig.BITS_PER_SAMPLE_32);
    }

    void setBits(int value) {
        sp.edit().putInt("bits", value).apply();
    }

    /** One of Codec.Q_*. */
    int quality() {
        return sp.getInt("quality", Codec.Q_990);
    }

    void setQuality(int value) {
        sp.edit().putInt("quality", value).apply();
    }

    /** Keep re-applying for the whole connection instead of only right after connecting. */
    boolean keepWatching() {
        return sp.getBoolean("keep", false);
    }

    void setKeepWatching(boolean value) {
        sp.edit().putBoolean("keep", value).apply();
    }

    synchronized void log(String message) {
        Log.i(TAG, message);
        String time = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
        String[] old = sp.getString("log", "").split("\n");
        StringBuilder sb = new StringBuilder(time).append("  ").append(message);
        for (int i = 0; i < old.length && i < MAX_LOG_LINES - 1; i++) {
            if (!old[i].isEmpty()) {
                sb.append('\n').append(old[i]);
            }
        }
        sp.edit().putString("log", sb.toString()).apply();
    }

    String logText() {
        return sp.getString("log", "");
    }

    void clearLog() {
        sp.edit().remove("log").apply();
    }
}
