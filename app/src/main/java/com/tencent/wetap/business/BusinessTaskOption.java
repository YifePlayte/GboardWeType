package com.tencent.wetap.business;

/** Hand-written JNI ABI data class for the wetap business library. */
public class BusinessTaskOption {
    public int timeoutMs = 30000;
    public int retryTimes = 3;
    public boolean enableSocketCb = false;
    public int networkType = 0;
    public boolean needNetworkExtraJson = false;
}
