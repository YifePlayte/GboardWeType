package com.tencent.wetap.business;

/** Hand-written JNI ABI data class for the wetap business library. */
public class BusinessInitInfo {
    public BusinessBaseMsg platformBaseMsg;
    public int scene;
    public String uin;
    public String uniqueId;
    public String workDir;
    public int logLevel = 2;
    public boolean useDebugNet = false;
    public boolean needGetUin = false;

    public interface LogLevel {
        int DEBUG = 0;
        int INFO = 1;
        int WARN = 2;
        int ERROR = 3;
        int FATAL = 4;
    }

    public interface Scene {
        int SCENE_APP = 1;
        int SCENE_KEYBOARD = 2;
        int SCENE_ENGINE = 3;
    }
}
