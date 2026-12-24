package com.example.childapp;

import android.content.Context;
import android.util.Log;
import org.webrtc.Camera1Enumerator;
import org.webrtc.Camera2Enumerator;
import org.webrtc.CameraEnumerator;
import org.webrtc.CameraVideoCapturer;
import org.webrtc.SurfaceTextureHelper;

public class MyCameraManager {

    private static final String TAG = "MyCameraManager";
    private final Context context;
    private CameraVideoCapturer videoCapturer;
    private String preSelectedDeviceName = null;
    private boolean isFrontFacingSelected = true;

    public MyCameraManager(Context context) {
        this.context = context;
    }

    /**
     * Pre-enumerate camera devices and select the best one.
     * Call this during service startup so createCameraCapturer() is instant.
     * Does NOT open the camera hardware — just lists devices.
     */
    public void preEnumerateCameras() {
        try {
            CameraEnumerator enumerator;
            if (Camera2Enumerator.isSupported(context)) {
                enumerator = new Camera2Enumerator(context);
            } else {
                enumerator = new Camera1Enumerator(true);
            }
            final String[] deviceNames = enumerator.getDeviceNames();
            if (deviceNames == null || deviceNames.length == 0) {
                Log.w(TAG, "No camera devices found");
                return;
            }

            // Prefer front camera
            for (String deviceName : deviceNames) {
                if (enumerator.isFrontFacing(deviceName)) {
                    preSelectedDeviceName = deviceName;
                    isFrontFacingSelected = true;
                    Log.d(TAG, "Pre-selected front camera: " + deviceName);
                    return;
                }
            }
            // Fallback to back camera
            for (String deviceName : deviceNames) {
                if (!enumerator.isFrontFacing(deviceName)) {
                    preSelectedDeviceName = deviceName;
                    isFrontFacingSelected = false;
                    Log.d(TAG, "Pre-selected back camera: " + deviceName);
                    return;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "preEnumerateCameras failed: " + e.getMessage());
        }
    }

    // Camera dhundo aur start karo
    public CameraVideoCapturer createCameraCapturer(SurfaceTextureHelper surfaceTextureHelper) {
        // If we already pre-selected a device, use it directly (skip enumeration)
        if (preSelectedDeviceName != null) {
            try {
                CameraEnumerator enumerator;
                if (Camera2Enumerator.isSupported(context)) {
                    enumerator = new Camera2Enumerator(context);
                } else {
                    enumerator = new Camera1Enumerator(true);
                }
                videoCapturer = enumerator.createCapturer(preSelectedDeviceName, null);
                if (videoCapturer != null) {
                    Log.d(TAG, "Using pre-selected camera: " + preSelectedDeviceName);
                    return videoCapturer;
                }
            } catch (Exception e) {
                Log.w(TAG, "Pre-selected camera failed, falling back to enumeration: " + e.getMessage());
                preSelectedDeviceName = null;
            }
        }

        CameraEnumerator enumerator;

        if (Camera2Enumerator.isSupported(context)) {
            enumerator = new Camera2Enumerator(context);
        } else {
            enumerator = new Camera1Enumerator(true);
        }

        final String[] deviceNames = enumerator.getDeviceNames();

        // Pehle Front Camera try karo
        for (String deviceName : deviceNames) {
            if (enumerator.isFrontFacing(deviceName)) {
                videoCapturer = enumerator.createCapturer(deviceName, null);
                if (videoCapturer != null) {
                    preSelectedDeviceName = deviceName;
                    isFrontFacingSelected = true;
                    return videoCapturer;
                }
            }
        }

        // Agar Front nahi mila to Back Camera try karo
        for (String deviceName : deviceNames) {
            if (!enumerator.isFrontFacing(deviceName)) {
                videoCapturer = enumerator.createCapturer(deviceName, null);
                if (videoCapturer != null) {
                    preSelectedDeviceName = deviceName;
                    isFrontFacingSelected = false;
                    return videoCapturer;
                }
            }
        }

        return null;
    }

    // Camera Switch (Front <-> Back) karne ka function
    public void switchCamera() {
        if (videoCapturer != null) {
            if (videoCapturer instanceof CameraVideoCapturer) {
                ((CameraVideoCapturer) videoCapturer).switchCamera(null);
                isFrontFacingSelected = !isFrontFacingSelected;
            }
        }
    }

    public void stop() {
        if (videoCapturer != null) {
            try {
                videoCapturer.stopCapture();
                videoCapturer.dispose();
                videoCapturer = null;
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
    }
}