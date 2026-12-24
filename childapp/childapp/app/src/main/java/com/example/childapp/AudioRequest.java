package com.example.childapp;

import com.google.gson.annotations.SerializedName;

public class AudioRequest {

    @SerializedName("device_id")
    private String deviceId;

    @SerializedName("audio_data")
    private String audioData;

    @SerializedName("filename")
    private String filename;

    public AudioRequest(String deviceId, String audioData, String filename) {
        this.deviceId = deviceId;
        this.audioData = audioData;
        this.filename = filename;
    }
}