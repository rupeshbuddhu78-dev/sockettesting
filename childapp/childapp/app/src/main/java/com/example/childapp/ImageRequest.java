package com.example.childapp;

import com.google.gson.annotations.SerializedName;

public class ImageRequest {

    @SerializedName("device_id")
    private String deviceId;

    @SerializedName("image_data")
    private String imageData;

    @SerializedName("type")
    private String type; // Ye null bhi ho sakta hai (Gallery ke liye)

    // Constructor
    public ImageRequest(String deviceId, String imageData, String type) {
        this.deviceId = deviceId;
        this.imageData = imageData;
        this.type = type;
    }
}