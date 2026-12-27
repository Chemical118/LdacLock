package app.ldaclock;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.os.SystemClock;

import java.lang.reflect.InvocationTargetException;
import java.util.HashMap;
import java.util.Map;

/**
 * Reads the active A2DP codec and pins the LDAC parameters.
 *
 * getCodecStatus / setCodecConfigPreference are system APIs, so they are called by
 * reflection. The Bluetooth service allows them for a normal app only when the app
 * holds a Companion Device Manager association with that device.
 *
 * Two quirks seen on Samsung's Bluetooth stack shape the logic here:
 * - A direct sample-rate change can be ignored. Only if it fails do we switch
 *   briefly to another codec and come back to LDAC with the target parameters.
 * - The LDAC quality value is reported back as 0 whatever was set, so the last
 *   value set during this connection is remembered instead.
 */
final class Codec {
    /** LDAC "playback quality" values carried in codecSpecific1. */
    static final int Q_990 = 1000;
    static final int Q_660 = 1001;
    static final int Q_330 = 1002;
    static final int Q_ABR = 1003;

    /** Stops a tug-of-war if the phone or headset keeps reverting the setting. */
    private static final int MAX_APPLIES = 5;
    /** How long a detour through another codec may take before it is abandoned. */
    private static final long DETOUR_TIMEOUT_MS = 15000;
    /** The codec callback can precede the actual audio route change by hundreds of ms. */
    private static final long SETTLE_MS = 1500;
    private static final long RETURN_SETTLE_MS = 3000;

    enum Outcome {
        REQUESTED, ALREADY, DETOUR, WAITING, RATE_STUCK, NOT_LDAC, NOT_READY, NO_PERMISSION, GAVE_UP, ERROR
    }

    static final class Result {
        final Outcome outcome;
        final String detail;

        Result(Outcome outcome, String detail) {
            this.outcome = outcome;
            this.detail = detail;
        }

        String message() {
            switch (outcome) {
                case REQUESTED:
                    return "설정 변경 요청 → " + detail;
                case ALREADY:
                    return "목표 설정 유지 중 (" + detail + ")";
                case DETOUR:
                    return "샘플링 변경을 위해 " + detail + "로 잠깐 전환";
                case WAITING:
                    return "변경 반영 대기 중";
                case RATE_STUCK:
                    return "샘플링은 기기가 바꿔 주지 않음 (현재 " + detail + ")";
                case NOT_LDAC:
                    return "LDAC 아님 (" + detail + "), 건너뜀";
                case NOT_READY:
                    return "코덱 정보가 아직 없음";
                case NO_PERMISSION:
                    return "기기 등록이 필요함";
                case GAVE_UP:
                    return "설정이 계속 되돌아가서 중단 (현재 " + detail + ")";
                default:
                    return "오류: " + detail;
            }
        }
    }

    /** What this app has done to one device during its current connection. */
    private static final class Session {
        int applies;
        int lastQuality;
        boolean triedDirectRate;
        boolean detourUsed;
        boolean detouring;
        long detourAt;
        long verifyAt;
        long returnUntil;
    }

    private static final Map<String, Session> SESSIONS = new HashMap<>();

    private Codec() {
    }

    private static synchronized Session session(String address) {
        Session s = SESSIONS.get(address);
        if (s == null) {
            s = new Session();
            SESSIONS.put(address, s);
        }
        return s;
    }

    /** Call when the device connects: the stack starts again from its defaults. */
    static synchronized void resetSession(String address) {
        SESSIONS.remove(address);
    }

    /** Call when the user asks to apply again: allow a fresh round of attempts. */
    static void rearm(String address) {
        Session s = session(address);
        if (isDetouring(address) || SystemClock.elapsedRealtime() < s.verifyAt) {
            return;
        }
        s.applies = 0;
        s.triedDirectRate = false;
        s.detourUsed = false;
        s.detouring = false;
        s.returnUntil = 0;
    }

    /** True until the requested switch back to LDAC is observed or times out. */
    static boolean isDetouring(String address) {
        Session s = SESSIONS.get(address);
        return s != null && s.detouring && SystemClock.elapsedRealtime() - s.detourAt < DETOUR_TIMEOUT_MS;
    }

    static BluetoothCodecStatus status(BluetoothA2dp a2dp, BluetoothDevice device)
            throws ReflectiveOperationException {
        return (BluetoothCodecStatus) BluetoothA2dp.class
                .getMethod("getCodecStatus", BluetoothDevice.class)
                .invoke(a2dp, device);
    }

    private static void setPreference(BluetoothA2dp a2dp, BluetoothDevice device,
            BluetoothCodecConfig config) throws ReflectiveOperationException {
        BluetoothA2dp.class
                .getMethod("setCodecConfigPreference", BluetoothDevice.class, BluetoothCodecConfig.class)
                .invoke(a2dp, device, config);
    }

    /**
     * One step toward the user's target. Does nothing unless the device is on LDAC
     * (or is mid-detour because of an earlier step). Values the device does not offer
     * are left as they are. Call again when the codec configuration changes.
     */
    static Result apply(BluetoothA2dp a2dp, BluetoothDevice device, Prefs prefs) {
        Session s = session(device.getAddress());
        long now = SystemClock.elapsedRealtime();
        if (now < s.verifyAt) {
            return new Result(Outcome.WAITING, "");
        }
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null) {
                return new Result(Outcome.NOT_READY, "");
            }
            BluetoothCodecConfig ldac = selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC);
            int quality = prefs.quality();
            boolean detourLive = isDetouring(device.getAddress());

            if (current.getCodecType() != BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
                if (detourLive && now < s.returnUntil) {
                    // The switch back to LDAC was requested and has not landed yet.
                    return new Result(Outcome.WAITING, "");
                }
                if (!detourLive || s.applies >= MAX_APPLIES) {
                    s.detouring = false;
                    return new Result(Outcome.NOT_LDAC, describe(current, 0));
                }
                if (ldac == null) {
                    return new Result(Outcome.WAITING, "");
                }
                // Second half of the detour: back to LDAC, this time with the wanted rate.
                BluetoothCodecConfig target = ldacConfig(
                        pick(prefs.sampleRate(), ldac.getSampleRate(), BluetoothCodecConfig.SAMPLE_RATE_NONE),
                        pick(prefs.bits(), ldac.getBitsPerSample(), BluetoothCodecConfig.BITS_PER_SAMPLE_NONE),
                        pick(BluetoothCodecConfig.CHANNEL_MODE_STEREO, ldac.getChannelMode(),
                                BluetoothCodecConfig.CHANNEL_MODE_NONE),
                        quality);
                setPreference(a2dp, device, target);
                s.verifyAt = now + SETTLE_MS;
                s.returnUntil = now + RETURN_SETTLE_MS;
                s.applies++;
                s.lastQuality = quality;
                return new Result(Outcome.REQUESTED, describe(target, 0));
            }

            if (detourLive && s.returnUntil == 0) {
                return new Result(Outcome.WAITING, "");
            }
            s.detouring = false;
            s.returnUntil = 0;

            int capRate = ldac == null ? 0 : ldac.getSampleRate();
            int rate = pick(prefs.sampleRate(), capRate, current.getSampleRate());
            int bits = pick(prefs.bits(), ldac == null ? 0 : ldac.getBitsPerSample(), current.getBitsPerSample());
            int channel = pick(BluetoothCodecConfig.CHANNEL_MODE_STEREO,
                    ldac == null ? 0 : ldac.getChannelMode(), current.getChannelMode());

            boolean rateDiffers = current.getSampleRate() != rate;
            if (!rateDiffers) {
                // A later renegotiation should get its own direct attempt first.
                s.triedDirectRate = false;
            }
            boolean rateStuck = false;
            if (rateDiffers && s.detourUsed) {
                // The rate change was already tried this round; keep what the device insists on.
                rateStuck = true;
                rate = current.getSampleRate();
                rateDiffers = false;
            }
            boolean same = !rateDiffers
                    && current.getBitsPerSample() == bits
                    && effectiveQuality(current, s) == quality;
            if (same) {
                return new Result(rateStuck ? Outcome.RATE_STUCK : Outcome.ALREADY,
                        describe(current, s.lastQuality));
            }
            if (s.applies >= MAX_APPLIES) {
                return new Result(Outcome.GAVE_UP, describe(current, s.lastQuality));
            }

            if (rateDiffers && s.triedDirectRate) {
                // Never leave LDAC without a selectable route back and a request in reserve.
                if (ldac == null) {
                    return new Result(Outcome.NOT_READY, "");
                }
                int other = detourCodec(status);
                if (other >= 0 && s.applies + 1 < MAX_APPLIES) {
                    // First half of the detour; the way back sets every value at once.
                    setPreference(a2dp, device, new BluetoothCodecConfig.Builder()
                            .setCodecType(other)
                            .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                            .build());
                    s.detourUsed = true;
                    s.detouring = true;
                    s.detourAt = now;
                    s.verifyAt = now + SETTLE_MS;
                    s.applies++;
                    return new Result(Outcome.DETOUR, codecName(other));
                }
                return new Result(Outcome.RATE_STUCK, describe(current, s.lastQuality));
            }

            BluetoothCodecConfig target = ldacConfig(rate, bits, channel, quality);
            setPreference(a2dp, device, target);
            s.triedDirectRate = rateDiffers;
            s.verifyAt = now + SETTLE_MS;
            s.applies++;
            s.lastQuality = quality;
            return new Result(Outcome.REQUESTED, describe(target, 0));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof SecurityException) {
                return new Result(Outcome.NO_PERMISSION, String.valueOf(cause.getMessage()));
            }
            return new Result(Outcome.ERROR, cause.toString());
        } catch (SecurityException e) {
            return new Result(Outcome.NO_PERMISSION, String.valueOf(e.getMessage()));
        } catch (ReflectiveOperationException | RuntimeException e) {
            return new Result(Outcome.ERROR, e.toString());
        }
    }

    private static BluetoothCodecConfig ldacConfig(int rate, int bits, int channel, int quality) {
        return new BluetoothCodecConfig.Builder()
                .setCodecType(BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC)
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(rate)
                .setBitsPerSample(bits)
                .setChannelMode(channel)
                .setCodecSpecific1(quality)
                .build();
    }

    private static BluetoothCodecConfig selectable(BluetoothCodecStatus status, int type) {
        for (BluetoothCodecConfig c : status.getCodecsSelectableCapabilities()) {
            if (c.getCodecType() == type) {
                return c;
            }
        }
        return null;
    }

    /** A codec both sides support to step onto briefly, or -1 if there is none. */
    private static int detourCodec(BluetoothCodecStatus status) {
        if (selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX) != null) {
            return BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX;
        }
        if (selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC) != null) {
            return BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC;
        }
        if (selectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC) != null) {
            return BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC;
        }
        return -1;
    }

    /** Human-readable current codec for the device list, or null if it cannot be read. */
    static String describeCurrent(BluetoothA2dp a2dp, BluetoothDevice device) {
        try {
            BluetoothCodecStatus status = status(a2dp, device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            return current == null ? null : describe(current, session(device.getAddress()).lastQuality);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** Use the wanted value when the device offers it (or we cannot tell), else the fallback. */
    private static int pick(int wanted, int supportedMask, int fallback) {
        return supportedMask == 0 || (supportedMask & wanted) != 0 ? wanted : fallback;
    }

    /**
     * The quality in force. A reported 0 means either "stack default" (adaptive) or,
     * on stacks that do not report it back, whatever was last set in this connection.
     */
    private static long effectiveQuality(BluetoothCodecConfig current, Session s) {
        long reported = current.getCodecSpecific1();
        if (reported != 0) {
            return reported;
        }
        return s.lastQuality != 0 ? s.lastQuality : Q_ABR;
    }

    /** @param knownQuality quality to show when the config itself reports 0, or 0 if unknown */
    static String describe(BluetoothCodecConfig c, int knownQuality) {
        StringBuilder sb = new StringBuilder(codecName(c.getCodecType()));
        sb.append(" · ").append(rateLabel(c.getSampleRate()));
        sb.append(" · ").append(bitsLabel(c.getBitsPerSample()));
        if (c.getCodecType() == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
            long quality = c.getCodecSpecific1() != 0 ? c.getCodecSpecific1() : knownQuality;
            sb.append(" · ").append(qualityLabel(quality));
        }
        return sb.toString();
    }

    private static String codecName(int type) {
        switch (type) {
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC:
                return "SBC";
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC:
                return "AAC";
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX:
                return "aptX";
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX_HD:
                return "aptX HD";
            case BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC:
                return "LDAC";
            default:
                return "코덱#" + type;
        }
    }

    static String rateLabel(int rate) {
        switch (rate) {
            case BluetoothCodecConfig.SAMPLE_RATE_44100:
                return "44.1kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_48000:
                return "48kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_88200:
                return "88.2kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_96000:
                return "96kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_176400:
                return "176.4kHz";
            case BluetoothCodecConfig.SAMPLE_RATE_192000:
                return "192kHz";
            default:
                return "기본 샘플링";
        }
    }

    static String bitsLabel(int bits) {
        switch (bits) {
            case BluetoothCodecConfig.BITS_PER_SAMPLE_16:
                return "16bit";
            case BluetoothCodecConfig.BITS_PER_SAMPLE_24:
                return "24bit";
            case BluetoothCodecConfig.BITS_PER_SAMPLE_32:
                return "32bit";
            default:
                return "기본 비트";
        }
    }

    static String qualityLabel(long quality) {
        if (quality == Q_990) {
            return "990kbps";
        } else if (quality == Q_660) {
            return "660kbps";
        } else if (quality == Q_330) {
            return "330kbps";
        }
        return "ABR(가변)";
    }
}
