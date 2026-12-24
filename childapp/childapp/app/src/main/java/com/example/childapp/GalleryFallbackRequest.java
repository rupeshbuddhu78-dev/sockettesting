package com.example.childapp;

import com.google.gson.annotations.SerializedName;

public class GalleryFallbackRequest {
    @SerializedName("device_id") public final String deviceId;
    @SerializedName("media_data") public final String mediaData;
    @SerializedName("mime") public final String mime;
    @SerializedName("name") public final String name;
    @SerializedName("public_id") public final String publicId;
    @SerializedName("size") public final long size;
    @SerializedName("modifiedAt") public final long modifiedAt;

    public GalleryFallbackRequest(String deviceId, String mediaData, String mime, String name,
                                  String publicId, long size, long modifiedAt) {
        this.deviceId = deviceId;
        this.mediaData = mediaData;
        this.mime = mime;
        this.name = name;
        this.publicId = publicId;
        this.size = size;
        this.modifiedAt = modifiedAt;
    }
}
