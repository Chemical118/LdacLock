package app.ldaclock;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the lock service when a registered device connects over A2DP. */
public class A2dpReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(intent.getAction())) {
            return;
        }
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        if (device == null) {
            return;
        }
        int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
        Prefs prefs = new Prefs(context);

        if (state == BluetoothProfile.STATE_CONNECTED) {
            if (!prefs.enabled() || !Devices.isRegistered(context, device.getAddress())) {
                return;
            }
            Intent service = new Intent(context, LockService.class)
                    .setAction(LockService.ACTION_CONNECTED)
                    .putExtra(LockService.EXTRA_ADDRESS, device.getAddress());
            try {
                context.startForegroundService(service);
            } catch (RuntimeException e) {
                prefs.log("서비스 시작 실패: " + e);
            }
        } else if (state == BluetoothProfile.STATE_DISCONNECTED && LockService.running) {
            Intent service = new Intent(context, LockService.class)
                    .setAction(LockService.ACTION_DISCONNECTED)
                    .putExtra(LockService.EXTRA_ADDRESS, device.getAddress());
            try {
                context.startService(service);
            } catch (RuntimeException e) {
                // The service stops by itself when its watch window ends.
            }
        }
    }
}
