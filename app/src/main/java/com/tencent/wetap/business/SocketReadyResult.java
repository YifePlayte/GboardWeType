package com.tencent.wetap.business;

/** Hand-written JNI ABI data class for the wetap business library. */
public class SocketReadyResult {
    private final String host;
    private final int port;

    public SocketReadyResult(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    @Override
    public String toString() {
        return "SocketReadyResult{host='" + host + "', port=" + port + '}';
    }
}
