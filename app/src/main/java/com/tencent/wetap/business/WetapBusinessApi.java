package com.tencent.wetap.business;

import android.util.Pair;

/**
 * Hand-written JNI ABI declarations for the native wetap business library.
 *
 * The library itself is extracted from the user-imported official WeType APK
 * into the Gboard-private guest directory and is not part of this repository.
 * Class, field and callback names below must match what the native library
 * expects via JNI.
 */
public final class WetapBusinessApi {
    public interface HostMapScope {
        int kDefault = 1;
        int kSocketBind = 2;
        int kAll = 3;
    }

    public interface NetworkTaskListener {
        void onGetServerTimeStampEnd(long timestamp);

        void onInitEnd(int code, boolean changed, long uin);

        void onReceiveNotify(int type, byte[] data);

        void onReportDBBrokenCheckTriggered();

        SocketReadyResult onSocketReady(int scene, String url);

        void onSwitchServerEnd(boolean ok);

        void onTaskEnd(int code, int subCode, byte[] request, byte[] response,
                       String host, String path);

        void onUploadLogCallBack();

        void onWsConnectionStatusUpdate(boolean connected);
    }

    public interface NetworkType {
        int NET_UNKNOWN = 0;
        int NET_WIFI = 1;
        int NET_CELLULAR = 2;
        int NET_ETHERNET = 3;
    }

    public interface ProcessStatus {
        int UnSet = 0;
        int Foreground = 1;
        int Background = 2;
    }

    public interface ScreenStatus {
        int UnSet = 0;
        int ON = 1;
        int OFF = 2;
    }

    private static final WetapBusinessApi INSTANCE = new WetapBusinessApi();
    private NetworkTaskListener listener;

    static {
        // Libraries are extracted from the imported WeType APK into the guest
        // directory; load them by absolute path in dependency order.
        String dir = io.github.yifeplayte.weboard.engine.WetapLibs.INSTANCE.getDirectory();
        String[] libs = {
            "c++_shared", "cryptopp", "owl", "protobuf-lite", "wcwss",
            "andromeda", "ime_net", "wetap_business", "wetap_business_jni"
        };
        for (String name : libs) {
            if (dir != null) {
                java.io.File f = new java.io.File(dir, "lib" + name + ".so");
                if (f.isFile()) {
                    System.load(f.getAbsolutePath());
                    continue;
                }
            }
            System.loadLibrary(name);
        }
    }

    private WetapBusinessApi() {
    }

    public static WetapBusinessApi getInstance() {
        return INSTANCE;
    }

    public void setNetworkTaskListener(NetworkTaskListener listener) {
        this.listener = listener;
    }

    private static void onGetSvrTimeStampEnd(long timestamp) {
        NetworkTaskListener current = INSTANCE.listener;
        if (current != null) current.onGetServerTimeStampEnd(timestamp);
    }

    private static void onInitEvent(int code, boolean changed, long uin) {
        NetworkTaskListener current = INSTANCE.listener;
        if (current != null) current.onInitEnd(code, changed, uin);
    }

    private static void onReceiveNotify(int type, byte[] data) {
        NetworkTaskListener current = INSTANCE.listener;
        if (current != null) current.onReceiveNotify(type, data);
    }

    private static void onReportDBBrokenCheckTriggered() {
        NetworkTaskListener current = INSTANCE.listener;
        if (current != null) current.onReportDBBrokenCheckTriggered();
    }

    private static SocketReadyResult onSocketReady(int scene, String url) {
        NetworkTaskListener current = INSTANCE.listener;
        return current != null ? current.onSocketReady(scene, url) : new SocketReadyResult("", 0);
    }

    private static void onSwitchSvrEnd(boolean ok) {
        NetworkTaskListener current = INSTANCE.listener;
        if (current != null) current.onSwitchServerEnd(ok);
    }

    private static void onTaskEvent(int code, int subCode, byte[] request, byte[] response,
                                    String host, String path) {
        NetworkTaskListener current = INSTANCE.listener;
        if (current != null) current.onTaskEnd(code, subCode, request, response, host, path);
    }

    private static void onUploadLogCallBack() {
        NetworkTaskListener current = INSTANCE.listener;
        if (current != null) current.onUploadLogCallBack();
    }

    private static void onWsConnectionStatusUpdate(boolean connected) {
        NetworkTaskListener current = INSTANCE.listener;
        if (current != null) current.onWsConnectionStatusUpdate(connected);
    }

    public static native void add_host_map_with_scope(String host, String map, int value, int scope);

    public static native void finalize1();

    public static native String generate_device_code_v2(String info);

    public static native long get_commit_time();

    public static native String get_version();

    public static native int handwriting_seg_add_stroke(Pair[] points);

    public static native void handwriting_seg_create(int width, int height);

    public static native void handwriting_seg_flush();

    public static native void initialize(BusinessInitInfo info);

    public static native void net_cancel_task(int taskId);

    public static native void net_get_server_timestamp();

    public static native boolean net_handshake_if_needed();

    public static native void net_mark_db_broken();

    public static native void net_report_flush_to_db();

    public static native void net_reset_uin(String uin);

    public static native void net_set_socket_ready_callback(boolean enabled);

    public static native void net_start_auto_report_cache();

    public static native boolean net_start_receive_notify();

    public static native int net_start_task(int taskId, int type, byte[] request);

    public static native int net_start_task(int taskId, int type, byte[] request,
                                            BusinessTaskOption option);

    public static native void net_stop_auto_report_cache();

    public static native boolean net_stop_receive_notify();

    public static native void net_switch_server(boolean debug);

    public static native boolean net_update_process_status(int status);

    public static native boolean net_update_screen_status(int status);

    public static native void report_batch(String[] reports);

    public static native void report_instant(String report, String extra);

    public static native void report_single(String report, String extra);
}
