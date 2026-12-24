package com.example.childapp;

import android.content.Context;
import android.database.Cursor;
import android.provider.ContactsContract;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet; // Ye naya import hai duplicate rokne ke liye

public class ContactManager {

    private Context context;

    // Constructor
    public ContactManager(Context context) {
        this.context = context;
    }

    // Is function me ab 'HashSet' use hoga taaki duplicate number na aaye
    public String getContactsJSON() {
        JSONArray jsonArray = new JSONArray();

        // 🔥 Ye list yaad rakhegi ki kaunsa number pehle aa chuka hai
        HashSet<String> uniqueNumbers = new HashSet<>();

        try {
            // Contacts database se data maangna
            Cursor cursor = context.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    null,
                    null,
                    null,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC" // Naam A-Z sort bhi kar diya
            );

            if (cursor != null) {
                while (cursor.moveToNext()) {
                    // Naam aur Number nikalna
                    String name = cursor.getString(cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME));
                    String number = cursor.getString(cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER));

                    if (number != null) {
                        // Number ko saaf karo (Space aur - hatao taaki checking sahi ho)
                        String cleanNumber = number.replace(" ", "").replace("-", "").trim();

                        // 🔥 DEDUPLICATION LOGIC 🔥
                        // Agar ye number pehle nahi aaya, tabhi add karo
                        if (!uniqueNumbers.contains(cleanNumber)) {

                            uniqueNumbers.add(cleanNumber); // List me daal do taaki agli baar yaad rahe

                            // JSON Object banana
                            JSONObject contactObj = new JSONObject();
                            contactObj.put("name", name);
                            contactObj.put("phoneNumber", number); // Key ka naam server se match hona chahiye

                            // List mein add karna
                            jsonArray.put(contactObj);
                        }
                    }
                }
                cursor.close();
            }

        } catch (Exception e) {
            Log.e("ContactManager", "Error reading contacts: " + e.getMessage());
        }

        // Pura data String banakar wapas bhejna
        return jsonArray.toString();
    }
}