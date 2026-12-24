package com.example.childapp;

import com.google.gson.annotations.SerializedName;

public class GalleryDeleteRequest {
    @SerializedName("publicId") public final String publicId;
    @SerializedName("resourceType") public final String resourceType;

    public GalleryDeleteRequest(String publicId, String resourceType) {
        this.publicId = publicId;
        this.resourceType = resourceType;
    }
}
