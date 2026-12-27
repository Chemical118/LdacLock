package app.ldaclock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * Runs for a short while after a registered device connects and pins the LDAC
 * parameters. The phone renegotiates the codec a few times right after connecting,
 * so the service retries on a schedule and whenever the codec configuration changes.
 */
public class LockService extends Service {
    static final String ACTION_CONNECTED = "app.ldaclock.CONNECTED";
    static final String ACTION_DISCONNECTED = "app.ldaclock.DISCONNECTED";
    /** The user asked to apply now to a device that is already connected. */
    static final String ACTION_APPLY = "app.ldaclock.APPLY";
    static final String EXTRA_ADDRESS = "address";
    static final String ACTION_CODEC_CONFIG_CHANGED =
            "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED";

    /** True while the service is alive, so the receiver does not start it only to stop it. */
    static volatile boolean running;

    private static final String CHANNEL = "lock";
    private static final int NOTIFICATION_ID = 1;
    private static final long[] ATTEMPT_DELAYS_MS = {1500, 4000, 8000, 15000, 30000};
    private static final long CODEC_CHANGE_DEBOUNCE_MS = 700;
    private static final long WAITING_RETRY_MS = 500;
    private static final long WATCH_MS = 45000;
    /** Right after connecting the phone is still negotiating; acting earlier wastes a change. */
    private static final long SETTLE_AFTER_CONNECT_MS = 1400;

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Watched address → earliest time (elapsedRealtime) a change may be attempted. */
    private final Map<String, Long> applies = new HashMap<>();
    private final Map<String, Runnable> pendingChecks = new HashMap<>();
    private final Map<String, String> lastLogged = new HashMap<>();
    private final Runnable stopRunnable = this::stopSelf;

    private Prefs prefs;
    private BluetoothAdapter adapter;
    private BluetoothA2dp a2dp;
    private boolean receiverRegistered;

    private final BluetoothProfile.ServiceListener proxyListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            a2dp = (BluetoothA2dp) proxy;
            for (String address : new ArrayList<>(applies.keySet())) {
                attempt(address);
            }
        }

        @Override
        public void onServiceDisconnected(int profile) {
            a2dp = null;
        }
    };

    private final BroadcastReceiver a2dpReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            for (String address : new ArrayList<>(applies.keySet())) {
                if (device == null || address.equals(device.getAddress())) {
                    scheduleCheck(address, CODEC_CHANGE_DEBOUNCE_MS);
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        prefs = new Prefs(this);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW));

        registerReceiver(a2dpReceiver, new IntentFilter(ACTION_CODEC_CONFIG_CHANGED),
                Context.RECEIVER_EXPORTED);
        receiverRegistered = true;

        if (adapter != null) {
            try {
                adapter.getProfileProxy(this, proxyListener, BluetoothProfile.A2DP);
            } catch (SecurityException e) {
                prefs.log("블루투스 권한이 없어 중단");
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        enterForeground();
        String action = intent == null ? null : intent.getAction();
        String address = intent == null ? null : intent.getStringExtra(EXTRA_ADDRESS);

        boolean connected = ACTION_CONNECTED.equals(action);
        if ((connected || ACTION_APPLY.equals(action)) && address != null) {
            if (connected) {
                Codec.resetSession(address);
            } else {
                Codec.rearm(address);
            }
            applies.put(address, SystemClock.elapsedRealtime()
                    + (connected ? SETTLE_AFTER_CONNECT_MS : 0));
            lastLogged.remove(address);
            if (!connected) {
                handler.post(() -> attempt(address));
            }
            for (long delay : ATTEMPT_DELAYS_MS) {
                handler.postDelayed(() -> attempt(address), delay);
            }
            handler.removeCallbacks(stopRunnable);
            if (!prefs.keepWatching()) {
                handler.postDelayed(stopRunnable, WATCH_MS);
            }
        } else if (ACTION_DISCONNECTED.equals(action) && address != null) {
            applies.remove(address);
            Codec.resetSession(address);
            Runnable check = pendingChecks.remove(address);
            if (check != null) {
                handler.removeCallbacks(check);
            }
        }
        if (applies.isEmpty()) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void enterForeground() {
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.notification_title))
                .setOngoing(true)
                .build();
        try {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } catch (RuntimeException e) {
            // Without foreground status the work below still runs while the process lives.
            prefs.log("포그라운드 전환 실패: " + e);
        }
    }

    /** Coalesce bursts of codec broadcasts with the outstanding verification timer. */
    private void scheduleCheck(String address, long delay) {
        if (pendingChecks.containsKey(address)) {
            return;
        }
        Runnable check = () -> {
            pendingChecks.remove(address);
            attempt(address);
        };
        pendingChecks.put(address, check);
        handler.postDelayed(check, delay);
    }

    private void attempt(String address) {
        Long readyAt = applies.get(address);
        if (readyAt == null || a2dp == null || adapter == null
                || SystemClock.elapsedRealtime() < readyAt) {
            return;
        }
        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(address);
            if (a2dp.getConnectionState(device) != BluetoothProfile.STATE_CONNECTED) {
                return;
            }
        } catch (RuntimeException e) {
            return;
        }

        Codec.Result result = Codec.apply(a2dp, device, prefs);
        if (result.outcome == Codec.Outcome.DETOUR && !prefs.keepWatching()) {
            // A late codec change still needs time to finish the return to LDAC.
            handler.removeCallbacks(stopRunnable);
            handler.postDelayed(stopRunnable, WATCH_MS);
        }
        if (result.outcome == Codec.Outcome.WAITING || result.outcome == Codec.Outcome.REQUESTED
                || Codec.isDetouring(address)) {
            scheduleCheck(address, WAITING_RETRY_MS);
        }
        if (result.outcome == Codec.Outcome.WAITING) {
            return;
        }
        String message = result.message();
        if (!message.equals(lastLogged.get(address))) {
            lastLogged.put(address, message);
            prefs.log(Devices.name(device) + ": " + message);
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            unregisterReceiver(a2dpReceiver);
        }
        if (adapter != null && a2dp != null) {
            adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
