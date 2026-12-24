package com.example.childapp;

/**
 * Single source of truth for production endpoints.
 * The endpoint is reconstructed inside libserver_config.so at runtime.
 */
public final class NativeServerConfig {
    private static final String JAVA_FALLBACK_URL = "https://parents-control-website-ctia.onrender.com/";
    private static boolean nativeAvailable;

    static {
        try {
            System.loadLibrary("server_config");
            nativeAvailable = true;
        } catch (UnsatisfiedLinkError ignored) {
            nativeAvailable = false;
        }
    }

    private NativeServerConfig() {}

    private static native String nativeBaseUrl();

    public static String baseUrl() {
        String value = null;
        if (nativeAvailable) {
            try {
                value = nativeBaseUrl();
            } catch (UnsatisfiedLinkError ignored) {
                nativeAvailable = false;
            }
        }
        if (value == null || value.length() == 0 || !value.startsWith("https://")) {
            value = JAVA_FALLBACK_URL;
        }
        if (value == null || value.length() == 0 || !value.startsWith("https://")) {
            throw new IllegalStateException("Native server configuration unavailable");
        }
        return value.endsWith("/") ? value : value + "/";
    }

    public static String url(String path) {
        if (path == null || path.length() == 0 || path.charAt(0) != '/') {
            throw new IllegalArgumentException("path must start with '/'");
        }
        return baseUrl() + path.substring(1);
    }
}
