package app.ldaclock;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntConsumer;

public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_ASSOCIATE = 2;
    /** Boolean launch extra: apply to connected devices as soon as the app opens. */
    private static final String EXTRA_APPLY = "apply";

    private static final String[] RATE_LABELS = {"44.1kHz", "48kHz", "88.2kHz", "96kHz"};
    private static final int[] RATE_VALUES = {
            BluetoothCodecConfig.SAMPLE_RATE_44100, BluetoothCodecConfig.SAMPLE_RATE_48000,
            BluetoothCodecConfig.SAMPLE_RATE_88200, BluetoothCodecConfig.SAMPLE_RATE_96000};
    private static final String[] BITS_LABELS = {"16bit", "24bit", "32bit"};
    private static final int[] BITS_VALUES = {
            BluetoothCodecConfig.BITS_PER_SAMPLE_16, BluetoothCodecConfig.BITS_PER_SAMPLE_24,
            BluetoothCodecConfig.BITS_PER_SAMPLE_32};
    private static final String[] QUALITY_LABELS = {
            "990kbps (음질 우선)", "660kbps (표준)", "330kbps (연결 우선)", "ABR (자동 가변)"};
    private static final int[] QUALITY_VALUES = {Codec.Q_990, Codec.Q_660, Codec.Q_330, Codec.Q_ABR};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = this::refresh;

    private Prefs prefs;
    private BluetoothAdapter adapter;
    private CompanionDeviceManager cdm;
    private BluetoothA2dp a2dp;
    private boolean receiverRegistered;
    /** Set when launched with the "apply" extra, e.g. from an automation app or adb. */
    private boolean applyWhenReady;

    private LinearLayout deviceList;
    private TextView hint;
    private TextView logView;

    private final BluetoothProfile.ServiceListener proxyListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            a2dp = (BluetoothA2dp) proxy;
            refresh();
            if (applyWhenReady) {
                applyWhenReady = false;
                applyNow();
            }
        }

        @Override
        public void onServiceDisconnected(int profile) {
            a2dp = null;
            refresh();
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshSoon(500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main);

        prefs = new Prefs(this);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
        cdm = getSystemService(CompanionDeviceManager.class);

        deviceList = findViewById(R.id.devices);
        hint = findViewById(R.id.hint);
        logView = findViewById(R.id.log);

        Switch enabled = findViewById(R.id.enabled);
        enabled.setChecked(prefs.enabled());
        enabled.setOnCheckedChangeListener((view, on) -> prefs.setEnabled(on));

        CheckBox keep = findViewById(R.id.keep);
        keep.setChecked(prefs.keepWatching());
        keep.setOnCheckedChangeListener((view, on) -> prefs.setKeepWatching(on));

        bindSpinner(R.id.rate, RATE_LABELS, RATE_VALUES, prefs.sampleRate(), prefs::setSampleRate);
        bindSpinner(R.id.bits, BITS_LABELS, BITS_VALUES, prefs.bits(), prefs::setBits);
        bindSpinner(R.id.quality, QUALITY_LABELS, QUALITY_VALUES, prefs.quality(), prefs::setQuality);

        findViewById(R.id.apply).setOnClickListener(view -> applyNow());
        findViewById(R.id.clear_log).setOnClickListener(view -> {
            prefs.clearLog();
            refresh();
        });

        requestMissingPermissions();
        applyWhenReady = getIntent().getBooleanExtra(EXTRA_APPLY, false);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra(EXTRA_APPLY, false)) {
            if (a2dp != null) {
                applyNow();
            } else {
                applyWhenReady = true;
            }
        }
    }

    private void bindSpinner(int id, String[] labels, int[] values, int current, IntConsumer onChange) {
        Spinner spinner = findViewById(id);
        ArrayAdapter<String> items = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        items.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(items);
        for (int i = 0; i < values.length; i++) {
            if (values[i] == current) {
                spinner.setSelection(i, false);
            }
        }
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long rowId) {
                onChange.accept(values[position]);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestMissingPermissions() {
        List<String> missing = new ArrayList<>();
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            missing.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (!granted(Manifest.permission.POST_NOTIFICATIONS)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        openProxy();
        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter();
        filter.addAction(LockService.ACTION_CODEC_CONFIG_CHANGED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        receiverRegistered = true;
        openProxy();
        refresh();
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(refreshRunnable);
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            receiverRegistered = false;
        }
        if (adapter != null && a2dp != null) {
            adapter.closeProfileProxy(BluetoothProfile.A2DP, a2dp);
            a2dp = null;
        }
        super.onStop();
    }

    private void openProxy() {
        if (adapter != null && a2dp == null && granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            adapter.getProfileProxy(this, proxyListener, BluetoothProfile.A2DP);
        }
    }

    private void refreshSoon(long delayMs) {
        handler.removeCallbacks(refreshRunnable);
        handler.postDelayed(refreshRunnable, delayMs);
    }

    private void refresh() {
        deviceList.removeAllViews();
        logView.setText(prefs.logText().isEmpty() ? "아직 기록이 없어요." : prefs.logText());

        if (adapter == null) {
            hint.setText("이 기기는 블루투스를 지원하지 않아요.");
            return;
        }
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            hint.setText("'근처 기기' 권한을 허용해야 기기 목록을 볼 수 있어요.");
            return;
        }
        if (!adapter.isEnabled()) {
            hint.setText("블루투스가 꺼져 있어요.");
            return;
        }

        Map<String, Integer> registered = Devices.registered(this);
        List<BluetoothDevice> connected = a2dp == null
                ? Collections.<BluetoothDevice>emptyList() : a2dp.getConnectedDevices();

        List<BluetoothDevice> shown = new ArrayList<>();
        for (BluetoothDevice device : adapter.getBondedDevices()) {
            if (connected.contains(device) || registered.containsKey(key(device)) || isAudio(device)) {
                shown.add(device);
            }
        }
        shown.sort((a, b) -> {
            int byConnected = Boolean.compare(connected.contains(b), connected.contains(a));
            if (byConnected != 0) {
                return byConnected;
            }
            int byRegistered = Boolean.compare(
                    registered.containsKey(key(b)), registered.containsKey(key(a)));
            if (byRegistered != 0) {
                return byRegistered;
            }
            return Devices.name(a).compareToIgnoreCase(Devices.name(b));
        });

        for (BluetoothDevice device : shown) {
            addRow(device, connected.contains(device), registered.get(key(device)));
        }
        hint.setText(shown.isEmpty()
                ? "페어링된 오디오 기기가 없어요."
                : "등록한 기기가 LDAC으로 연결되면 위 설정으로 고정해요.");
    }

    private static String key(BluetoothDevice device) {
        return device.getAddress().toUpperCase(Locale.US);
    }

    private static boolean isAudio(BluetoothDevice device) {
        BluetoothClass btClass = device.getBluetoothClass();
        return btClass != null
                && btClass.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO;
    }

    private void addRow(BluetoothDevice device, boolean isConnected, Integer associationId) {
        boolean isRegistered = associationId != null;
        String status;
        if (isConnected && isRegistered) {
            String codec = a2dp == null ? null : Codec.describeCurrent(a2dp, device);
            status = "연결됨 · " + (codec == null ? "코덱 확인 불가" : codec);
        } else if (isConnected) {
            status = "연결됨 · 등록 필요";
        } else {
            status = isRegistered ? "등록됨 · 연결 안 됨" : "연결 안 됨";
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        TextView text = new TextView(this);
        text.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        text.setText(Devices.name(device) + "\n" + status + "\n" + device.getAddress());
        row.addView(text);

        Button button = new Button(this);
        button.setText(isRegistered ? "해제" : "등록");
        button.setOnClickListener(view -> {
            if (isRegistered) {
                unregister(associationId);
            } else {
                register(device);
            }
        });
        row.addView(button);

        deviceList.addView(row);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** Asks the system to associate the device with this app; the user confirms in a system dialog. */
    private void register(BluetoothDevice device) {
        if (cdm == null) {
            toast("이 기기는 기기 등록(컴패니언)을 지원하지 않아요.");
            return;
        }
        BluetoothDeviceFilter filter = new BluetoothDeviceFilter.Builder()
                .setAddress(device.getAddress())
                .build();
        AssociationRequest request = new AssociationRequest.Builder()
                .addDeviceFilter(filter)
                .setSingleDevice(true)
                .build();
        cdm.associate(request, getMainExecutor(), new CompanionDeviceManager.Callback() {
            @Override
            public void onAssociationPending(IntentSender chooser) {
                try {
                    startIntentSenderForResult(chooser, REQ_ASSOCIATE, null, 0, 0, 0);
                } catch (IntentSender.SendIntentException e) {
                    toast("등록 창을 열지 못했어요.");
                }
            }

            @Override
            public void onAssociationCreated(AssociationInfo info) {
                prefs.log(Devices.name(device) + ": 기기 등록됨");
                refresh();
                // Give the Bluetooth stack a moment to see the new association.
                handler.postDelayed(MainActivity.this::applyNow, 800);
            }

            @Override
            public void onFailure(CharSequence error) {
                toast("등록 실패: " + error);
            }
        });
    }

    private void unregister(int associationId) {
        try {
            cdm.disassociate(associationId);
        } catch (RuntimeException e) {
            toast("해제 실패: " + e.getMessage());
        }
        refresh();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ASSOCIATE) {
            refreshSoon(300);
        }
    }

    /** Applies the target settings to every connected, registered device right now. */
    private void applyNow() {
        if (a2dp == null || !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            toast("블루투스 오디오에 아직 연결하지 못했어요.");
            return;
        }
        Map<String, Integer> registered = Devices.registered(this);
        int handled = 0;
        for (BluetoothDevice device : a2dp.getConnectedDevices()) {
            if (!registered.containsKey(key(device))) {
                continue;
            }
            // The service does the work: a change can take several steps and retries.
            Intent service = new Intent(this, LockService.class)
                    .setAction(LockService.ACTION_APPLY)
                    .putExtra(LockService.EXTRA_ADDRESS, device.getAddress());
            try {
                startForegroundService(service);
                handled++;
            } catch (RuntimeException e) {
                prefs.log("서비스 시작 실패: " + e);
            }
        }
        if (handled == 0) {
            toast("연결된 등록 기기가 없어요.");
        }
        refreshSoon(2000);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
