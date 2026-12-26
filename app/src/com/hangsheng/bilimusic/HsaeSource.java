package com.hangsheng.bilimusic;

import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * 航盛 HSAE 音源桥接。
 *
 * 车机的音频通路由硬件矩阵控制，Android 侧必须先向系统申请「音源焦点」，
 * 功放才会把通路切到媒体通道，否则播放不报错但没有声音。
 *
 * 系统服务名：com.hsae.auto.IBINDER_SOURCE
 * AIDL 描述符：com.hsae.autosdk.source.ISource
 *
 * 协议参数由 QQ音乐（航盛定制版）dex 反汇编得到：
 *   事务码  方法                      参数
 *   ------  ------------------------  ------------------------
 *   1       getCurrentSource()        返回 int（App 序号）
 *   6       tryToSwitchSource(int)    申请切到某音源
 *   11      mainAudioChanged(int,boolean)  通知主音源变化
 *   24      requestSourceFocus(String,int,boolean)
 *   25      abandonSourceFocus(String,int,boolean)
 *   32      hasFocus(int)             返回 boolean
 *
 * SourceConst$App 枚举序号（部分）：
 *   0 EMPTY, 1 RADIO, 2 USB_MUSIC, 4 MY_MUSIC, 6 BT_MUSIC,
 *   17 KUWO_MUSIC, 18 QQ_MUSIC, 20 ONLINE_MUSIC, 29 NAVI
 *
 * 这里不依赖 hsae SDK 的 class，全部用裸 Binder 事务调用，
 * 因此车机上不需要预装任何 SDK，也不会因为 SDK 版本差异而失败。
 */
public final class HsaeSource {

    private static final String TAG = "HsaeSource";

    private static final String SERVICE_NAME = "com.hsae.auto.IBINDER_SOURCE";
    private static final String DESCRIPTOR = "com.hsae.autosdk.source.ISource";

    // ---- 事务码（来自 dex 反汇编）----
    private static final int TX_GET_CURRENT_SOURCE = 1;
    private static final int TX_TRY_TO_SWITCH_SOURCE = 6;
    private static final int TX_MAIN_AUDIO_CHANGED = 11;
    private static final int TX_REQUEST_SOURCE_FOCUS = 24;
    private static final int TX_ABANDON_SOURCE_FOCUS = 25;
    private static final int TX_HAS_FOCUS = 32;

    // ---- 音源枚举序号 ----
    /** 在线音乐通用槽位；车机上没有对应 APP，可安全占用。 */
    public static final int APP_ONLINE_MUSIC = 20;
    /** 酷我音乐槽位。本 APP 同时以 KUWO_MUSIC_SERVICE 暴露按键 Binder，故用此槽位。 */
    public static final int APP_KUWO_MUSIC = 17;

    private static IBinder binder;
    private static boolean probed;
    private static boolean available;

    private HsaeSource() {
    }

    /**
     * 取系统 Binder。反射调用 ServiceManager.getService（隐藏 API）。
     * 拿不到返回 null，调用方需容忍失败——非航盛平台上车机也能正常播放。
     */
    private static synchronized IBinder binder() {
        if (probed) {
            return binder;
        }
        probed = true;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method get = sm.getMethod("getService", String.class);
            Object b = get.invoke(null, SERVICE_NAME);
            if (b instanceof IBinder) {
                binder = (IBinder) b;
                available = true;
                Log.i(TAG, "source service found");
            } else {
                Log.i(TAG, "source service absent (非航盛平台)");
            }
        } catch (Throwable t) {
            Log.w(TAG, "ServiceManager unavailable: " + t);
        }
        return binder;
    }

    /** 车机音源服务是否可用。 */
    public static boolean isAvailable() {
        binder();
        return available;
    }

    /** 当前持有焦点的音源序号；失败返回 -1。 */
    public static int currentSource() {
        IBinder b = binder();
        if (b == null) {
            return -1;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (b.transact(TX_GET_CURRENT_SOURCE, data, reply, 0)) {
                reply.readException();
                return reply.readInt();
            }
        } catch (Throwable t) {
            Log.w(TAG, "getCurrentSource failed: " + t);
        } finally {
            data.recycle();
            reply.recycle();
        }
        return -1;
    }

    /** 指定音源是否持有焦点。 */
    public static boolean hasFocus(int app) {
        IBinder b = binder();
        if (b == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(app);
            if (b.transact(TX_HAS_FOCUS, data, reply, 0)) {
                reply.readException();
                return reply.readInt() != 0;
            }
        } catch (Throwable t) {
            Log.w(TAG, "hasFocus failed: " + t);
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    /** 申请切到指定音源。返回系统是否受理。 */
    public static boolean tryToSwitchSource(int app) {
        IBinder b = binder();
        if (b == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(app);
            if (b.transact(TX_TRY_TO_SWITCH_SOURCE, data, reply, 0)) {
                reply.readException();
                return reply.readInt() != 0;
            }
        } catch (Throwable t) {
            Log.w(TAG, "tryToSwitchSource failed: " + t);
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    /**
     * 通知系统主音源变化 —— QQ音乐 播放前调用的是这个。
     * 功放通路是否切到 Android 媒体通道，取决于此调用。
     */
    public static boolean mainAudioChanged(int app, boolean on) {
        IBinder b = binder();
        if (b == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(app);
            data.writeInt(on ? 1 : 0);
            if (b.transact(TX_MAIN_AUDIO_CHANGED, data, reply, 0)) {
                reply.readException();
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "mainAudioChanged failed: " + t);
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    /**
     * 申请音源焦点。QQ音乐 的 requestSourceFocus(String, int, boolean)。
     * 第一个参数是包名，用于系统识别申请方。
     */
    public static boolean requestSourceFocus(String pkg, int app, boolean force) {
        IBinder b = binder();
        if (b == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(pkg);
            data.writeInt(app);
            data.writeInt(force ? 1 : 0);
            if (b.transact(TX_REQUEST_SOURCE_FOCUS, data, reply, 0)) {
                reply.readException();
                return reply.readInt() != 0;
            }
        } catch (Throwable t) {
            Log.w(TAG, "requestSourceFocus failed: " + t);
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    /** 释放音源焦点。 */
    public static boolean abandonSourceFocus(String pkg, int app, boolean force) {
        IBinder b = binder();
        if (b == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeString(pkg);
            data.writeInt(app);
            data.writeInt(force ? 1 : 0);
            if (b.transact(TX_ABANDON_SOURCE_FOCUS, data, reply, 0)) {
                reply.readException();
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "abandonSourceFocus failed: " + t);
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    /**
     * 播放前申请音频通路。三个动作依次尝试，任一成功即视为已接通。
     *
     * @return 是否成功向车机申请到音源
     */
    public static boolean acquire(String pkg) {
        if (!isAvailable()) {
            return false;
        }
        // 先试「通知主音源变化」，这是 QQ音乐 的主路径
        if (mainAudioChanged(APP_KUWO_MUSIC, true)) {
            Log.i(TAG, "acquire: mainAudioChanged ok");
            return true;
        }
        if (tryToSwitchSource(APP_KUWO_MUSIC)) {
            Log.i(TAG, "acquire: tryToSwitchSource ok");
            return true;
        }
        if (requestSourceFocus(pkg, APP_KUWO_MUSIC, true)) {
            Log.i(TAG, "acquire: requestSourceFocus ok");
            return true;
        }
        Log.w(TAG, "acquire: 全部失败，音频通路可能不通");
        return false;
    }

    /** 停止播放时释放音源。 */
    public static void release(String pkg) {
        if (!isAvailable()) {
            return;
        }
        try {
            abandonSourceFocus(pkg, APP_KUWO_MUSIC, false);
        } catch (Throwable t) {
            Log.w(TAG, "release failed: " + t);
        }
    }
}
