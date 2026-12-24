package com.example.childapp;

import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import retrofit2.Call;
import retrofit2.http.Body;
import retrofit2.http.Field;
import retrofit2.http.FormUrlEncoded;
import retrofit2.http.POST;
import retrofit2.http.Header;

public interface ApiService {

    // 1. STATUS PING
    @FormUrlEncoded
    @POST("api/status")
    Call<ResponseBody> updateStatus(
            @Field("device_id") String deviceId,
            @Field("model") String model,
            @Field("version") String version,
            @Field("battery") int battery,
            @Field("charging") boolean charging,
            @Field("lat") double lat,
            @Field("lon") double lon
    );

    // 2. DATA UPLOAD (Contacts, SMS, Call Logs)
    @FormUrlEncoded
    @POST("api/upload_data")
    Call<ResponseBody> uploadData(
            @Field("device_id") String deviceId,
            @Field("type") String type,
            @Field("data") String data
    );

    // 3. LIVE STREAM FRAME (Agar use kar rahe ho to rakho)
    @FormUrlEncoded
    @POST("api/upload_frame")
    Call<ResponseBody> uploadFrame(
            @Field("device_id") String deviceId,
            @Field("image_data") String base64Image
    );

    // 4. UNIVERSAL IMAGE UPLOAD (Gallery + Camera + Screen)
    @POST("api/upload-image")
    Call<ResponseBody> uploadImage(@Body ImageRequest request);

        // Gallery fallback only: used after a failed WebRTC DataChannel transfer.
    @POST("api/upload-gallery-fallback")
    Call<ResponseBody> uploadGalleryFallback(@Body GalleryFallbackRequest request);

    @POST("api/delete-gallery-fallback")
    Call<ResponseBody> deleteGalleryFallback(@Body GalleryDeleteRequest request);

    @POST("api/upload-gallery-fallback-binary")
    Call<ResponseBody> uploadGalleryFallbackBinary(
            @Header("X-Device-Id") String deviceId,
            @Header("X-Media-Id") String mediaId,
            @Header("X-File-Name") String fileName,
            @Header("X-Mime") String mime,
            @Header("X-Size") long size,
            @Header("X-Modified-At") long modifiedAt,
            @Body RequestBody body);

    // ✅✅ 5. NEW: AUDIO UPLOAD ADDED HERE ✅✅

    // Ye tumhare AudioRequest.java class ko use karega
    @POST("api/upload-audio")
    Call<ResponseBody> uploadAudio(@Body AudioRequest request);

    // 6. DIRECT JSON UPLOAD (Agar zaroorat ho)
    @POST("api/upload_data")
    Call<ResponseBody> uploadJsonData(@Body RequestBody body);
}