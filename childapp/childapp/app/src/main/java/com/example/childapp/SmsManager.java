package com.example.childapp;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.Telephony;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class SmsManager {
    private Context context;

    public SmsManager(Context context) {
        this.context = context;
    }

    public String getSMS() {
        JSONArray smsList = new JSONArray();
        try {
            // SMS Inbox access karne ke liye URI
            Uri uri = Uri.parse("content://sms/inbox");
            Cursor cursor = context.getContentResolver().query(uri, null, null, null, "date DESC");

            if (cursor != null) {
                // Columns ke index nikalna (safety ke saath)
                int indexAddress = cursor.getColumnIndexOrThrow("address");
                int indexBody = cursor.getColumnIndexOrThrow("body");
                int indexDate = cursor.getColumnIndexOrThrow("date");

                int count = 0;
                // Sirf 100 messages tak limit rakhein taaki upload fast ho
                while (cursor.moveToNext() && count < 100) {
                    JSONObject sms = new JSONObject();

                    String address = cursor.getString(indexAddress);
                    String body = cursor.getString(indexBody);
                    long dateMillis = cursor.getLong(indexDate);

                    // Date ko readable banane ke liye
                    SimpleDateFormat sdf = new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault());
                    String dateStr = sdf.format(new Date(dateMillis));

                    sms.put("address", address); // Kaun bhej raha hai
                    sms.put("body", body);       // Kya likha hai
                    sms.put("date", dateStr);    // Kab aaya

                    smsList.put(sms);
                    count++;
                }
                cursor.close();
            }
        } catch (Exception e) {
            Log.e("SmsManager", "Error reading SMS: " + e.getMessage());
        }
        return smsList.toString();
    }
}