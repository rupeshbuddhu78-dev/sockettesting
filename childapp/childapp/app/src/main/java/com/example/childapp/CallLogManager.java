package com.example.childapp;

import android.content.Context;
import android.database.Cursor;
import android.provider.CallLog;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class CallLogManager {
    private Context context;

    public CallLogManager(Context context) {
        this.context = context;
    }

    public String getCallLogs() {
        JSONArray callLogList = new JSONArray(); // ✅ Safe JSON Array

        try {
            // Permission check (Safety ke liye, halanki MainActivity mein ho chuka hai)
            try {
                Cursor cursor = context.getContentResolver().query(
                        CallLog.Calls.CONTENT_URI,
                        null, null, null,
                        CallLog.Calls.DATE + " DESC"); // Newest call first

                if (cursor != null) {
                    int numberIndex = cursor.getColumnIndex(CallLog.Calls.NUMBER);
                    int typeIndex = cursor.getColumnIndex(CallLog.Calls.TYPE);
                    int dateIndex = cursor.getColumnIndex(CallLog.Calls.DATE);
                    int durationIndex = cursor.getColumnIndex(CallLog.Calls.DURATION);

                    int count = 0;
                    // ✅ Limit: Sirf top 50 calls uthayega (Crash se bachne ke liye)
                    while (cursor.moveToNext() && count < 50) {

                        String phNumber = cursor.getString(numberIndex);
                        String callType = cursor.getString(typeIndex);
                        String callDate = cursor.getString(dateIndex);
                        String callDuration = cursor.getString(durationIndex);
                        String dir = "UNKNOWN";

                        // Type code ko text mein badalna
                        int dircode = Integer.parseInt(callType);
                        switch (dircode) {
                            case CallLog.Calls.OUTGOING_TYPE: dir = "OUTGOING"; break;
                            case CallLog.Calls.INCOMING_TYPE: dir = "INCOMING"; break;
                            case CallLog.Calls.MISSED_TYPE: dir = "MISSED"; break;
                            case CallLog.Calls.REJECTED_TYPE: dir = "REJECTED"; break;
                        }

                        // Date Formatting
                        SimpleDateFormat formatter = new SimpleDateFormat("dd-MM-yyyy HH:mm:ss", Locale.getDefault());
                        String dateString = formatter.format(new Date(Long.parseLong(callDate)));

                        // ✅ Safe JSON Object Creation
                        JSONObject callObj = new JSONObject();
                        callObj.put("number", phNumber);
                        callObj.put("type", dir);
                        callObj.put("date", dateString);
                        callObj.put("duration", callDuration + " sec");

                        callLogList.put(callObj);
                        count++;
                    }
                    cursor.close();
                }
            } catch (SecurityException e) {
                Log.e("CallLogManager", "Permission nahi mili: " + e.getMessage());
            }

        } catch (Exception e) {
            Log.e("CallLogManager", "Error: " + e.getMessage());
        }

        return callLogList.toString(); // ✅ Valid JSON String return karega
    }
}