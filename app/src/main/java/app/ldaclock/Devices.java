package app.ldaclock;

import android.bluetooth.BluetoothDevice;
import android.companion.AssociationInfo;
import android.companion.CompanionDeviceManager;
import android.content.Context;
import android.net.MacAddress;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Devices the user registered with this app through the Companion Device Manager. */
final class Devices {
    private Devices() {
    }

    /** Upper-case MAC address → association id. */
    static Map<String, Integer> registered(Context context) {
        Map<String, Integer> out = new HashMap<>();
        CompanionDeviceManager cdm = context.getSystemService(CompanionDeviceManager.class);
        if (cdm == null) {
            return out;
        }
        try {
            for (AssociationInfo info : cdm.getMyAssociations()) {
                MacAddress mac = info.getDeviceMacAddress();
                if (mac != null) {
                    out.put(mac.toString().toUpperCase(Locale.US), info.getId());
                }
            }
        } catch (RuntimeException e) {
            // No companion support on this device: treat as nothing registered.
        }
        return out;
    }

    static boolean isRegistered(Context context, String address) {
        return address != null && registered(context).containsKey(address.toUpperCase(Locale.US));
    }

    static String name(BluetoothDevice device) {
        try {
            String alias = device.getAlias();
            if (alias != null && !alias.isEmpty()) {
                return alias;
            }
            String name = device.getName();
            if (name != null && !name.isEmpty()) {
                return name;
            }
        } catch (SecurityException e) {
            // BLUETOOTH_CONNECT not granted: fall back to the address.
        }
        return device.getAddress();
    }
}
