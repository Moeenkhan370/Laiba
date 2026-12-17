package com.laiba.assistant;

import android.util.Log;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

public final class PersonalMemoryStore {
    private static final String TAG = "LAIBA_PERSONAL";
    private static final int MAX_MESSAGE_CHARS = 1000;

    private final File personalFile;
    private final File locationFile;
    private int lastAssignedMessageNumber;

    public PersonalMemoryStore(File appFilesDirectory) {
        File directory = new File(appFilesDirectory, "memory/personal");
        personalFile = new File(directory, "personal.json");
        locationFile = new File(directory, "location.json");
    }

    public synchronized JSONObject saveMessages(List<String> messages)
            throws Exception {
        if (messages == null || messages.isEmpty()) {
            return result("invalid", "No Personal Folder messages supplied.");
        }

        List<String> cleanMessages = new ArrayList<>();

        for (String message : messages) {
            String clean = message == null ? "" : message.trim();

            if (clean.isEmpty()) {
                return result("invalid", "Personal Folder messages cannot be empty.");
            }

            if (clean.length() > MAX_MESSAGE_CHARS) {
                return result("invalid", "Each Personal Folder message must be 1000 characters or fewer.");
            }

            cleanMessages.add(clean);
        }

        JSONArray entries = readEntries();
        int nextNumber = ensureMessageNumbers(entries) + 1;
        JSONArray savedMessages = new JSONArray();

        SimpleDateFormat formatter = new SimpleDateFormat(
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
            Locale.US
        );
        formatter.setTimeZone(TimeZone.getDefault());

        for (String message : cleanMessages) {
            String timestamp = formatter.format(new Date());

            JSONObject item = new JSONObject();
            item.put("messageNumber", nextNumber);
            item.put("timestamp", timestamp);
            item.put("text", message);
            entries.put(item);

            JSONObject saved = new JSONObject();
            saved.put("messageNumber", nextNumber);
            saved.put("timestamp", timestamp);
            savedMessages.put(saved);

            lastAssignedMessageNumber = nextNumber;
            nextNumber++;
        }

        writeEntries(entries);

        JSONObject response = result("saved", "Personal Folder messages saved.");
        response.put("saved_count", savedMessages.length());
        response.put("saved_messages", savedMessages);
        response.put("total_count", countEntries(entries));
        return response;
    }

    public synchronized JSONObject updateMessage(int messageNumber, String message)
            throws Exception {
        if (messageNumber <= 0) {
            return result("invalid", "A valid Personal Folder message number is required.");
        }

        String clean = message == null ? "" : message.trim();
        if (clean.isEmpty()) {
            return result("invalid", "Personal Folder message cannot be empty.");
        }
        if (clean.length() > MAX_MESSAGE_CHARS) {
            return result("invalid", "Personal Folder messages must be 1000 characters or fewer.");
        }

        JSONArray entries = readEntries();
        ensureMessageNumbers(entries);

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null || item.optInt("messageNumber", 0) != messageNumber) {
                continue;
            }

            item.put("text", clean);
            writeEntries(entries);

            JSONObject response = result("updated", "Personal Folder message updated.");
            response.put("messageNumber", messageNumber);
            response.put("timestamp", item.optString("timestamp", ""));
            response.put("total_count", countEntries(entries));
            return response;
        }

        JSONObject response = result("not_found", "Personal Folder message number not found; no new entry was created.");
        response.put("messageNumber", messageNumber);
        response.put("total_count", countEntries(entries));
        return response;
    }

    public synchronized JSONObject deleteByMessageNumbers(
            List<Integer> requestedNumbers,
            int rangeStart,
            int rangeEnd) throws Exception {

        HashSet<Integer> requested = new HashSet<>();

        if (requestedNumbers != null) {
            for (Integer number : requestedNumbers) {
                if (number == null || number <= 0) {
                    return result("invalid", "Invalid Personal Folder message number.");
                }
                requested.add(number);
            }
        }

        boolean hasRange = rangeStart != 0 || rangeEnd != 0;

        if (hasRange && (rangeStart <= 0 || rangeEnd < rangeStart)) {
            return result("invalid", "Invalid Personal Folder message number range.");
        }

        if (requested.isEmpty() && !hasRange) {
            return result("invalid", "No Personal Folder message numbers supplied.");
        }

        JSONArray entries = readEntries();
        ensureMessageNumbers(entries);

        JSONArray remaining = new JSONArray();
        JSONArray deletedNumbers = new JSONArray();
        int deletedCount = 0;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            int number = item.optInt("messageNumber", 0);

            boolean explicitlyRequested = requested.contains(number);
            boolean insideRange = hasRange &&
                number >= rangeStart && number <= rangeEnd;

            if (number > 0 && (explicitlyRequested || insideRange)) {
                deletedNumbers.put(number);
                deletedCount++;
            } else {
                remaining.put(item);
            }
        }

        if (deletedCount > 0) {
            writeEntries(remaining);
        }

        JSONObject response = result(
            deletedCount == 0 ? "not_found" : "deleted",
            deletedCount == 0
                ? "No matching Personal Folder messages found."
                : "Requested Personal Folder messages deleted."
        );
        response.put("deleted_count", deletedCount);
        response.put("deleted_message_numbers", deletedNumbers);
        response.put("total_count", countEntries(remaining));
        return response;
    }

    public synchronized JSONObject searchByMessageNumber(int messageNumber)
            throws Exception {
        if (messageNumber <= 0) {
            JSONObject invalid = result(
                "invalid", "A valid Personal Folder message number is required."
            );
            invalid.put("results", new JSONArray());
            return invalid;
        }

        JSONArray entries = readEntries();
        ensureMessageNumbers(entries);

        JSONArray results = new JSONArray();

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null ||
                    item.optInt("messageNumber", 0) != messageNumber) {
                continue;
            }

            JSONObject selected = new JSONObject();
            selected.put("messageNumber", messageNumber);
            selected.put("timestamp", item.optString("timestamp", ""));
            selected.put("text", item.optString("text", ""));
            results.put(selected);
            break;
        }

        JSONObject response = result(
            results.length() == 0 ? "not_found" : "found",
            results.length() == 0
                ? "Personal Folder message not found."
                : "Personal Folder message retrieved."
        );
        response.put("messageNumber", messageNumber);
        response.put("results", results);
        return response;
    }

    public synchronized JSONObject countPersonalMessages()
            throws Exception {
        JSONArray entries = readEntries();
        ensureMessageNumbers(entries);

        int totalCount = 0;
        int highestActiveNumber = 0;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            int number = item.optInt("messageNumber", 0);
            if (number <= 0 || item.optString("text", "").trim().isEmpty()) {
                continue;
            }

            totalCount++;
            highestActiveNumber = Math.max(highestActiveNumber, number);
        }

        JSONObject response = result(
            "ok", "Personal Folder count retrieved."
        );
        response.put("total_count", totalCount);
        response.put("highest_message_number", highestActiveNumber);
        return response;
    }

    public synchronized String getContext() {
        try {
            JSONArray entries = readEntries();
            ensureMessageNumbers(entries);

            StringBuilder context = new StringBuilder();

            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item == null) continue;

                int number = item.optInt("messageNumber", 0);
                String timestamp = item.optString("timestamp", "");
                String text = item.optString("text", "").trim();

                if (number <= 0 || text.isEmpty()) continue;

                if (context.length() > 0) context.append('\n');

                context.append('[')
                    .append(number)
                    .append("] ")
                    .append(timestamp)
                    .append(" — ")
                    .append(text);
            }

            return context.toString();

        } catch (Exception error) {
            Log.e(TAG, "Unable to read Personal Folder", error);
            return "";
        }
    }


    private JSONObject readLocationData() throws Exception {
        AtomicFile atomicFile = new AtomicFile(locationFile);

        try (FileInputStream input = atomicFile.openRead();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {

            byte[] buffer = new byte[2048];
            int count;

            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }

            return new JSONObject(
                new String(output.toByteArray(), StandardCharsets.UTF_8)
            );
        }
    }

    public synchronized String getSavedLocationContext() {
        try {
            if (!locationFile.exists()) return "";
            return readLocationData().optString("locationContext", "");
        } catch (Exception error) {
            Log.e(TAG, "Unable to read saved device location", error);
            return "";
        }
    }

    public synchronized boolean isInitialLocationAttempted() {
        try {
            if (!locationFile.exists()) return false;
            return readLocationData().optBoolean("initialAttempted", false);
        } catch (Exception error) {
            Log.e(TAG, "Unable to read location attempt status", error);
            return true;
        }
    }

    public synchronized void markInitialLocationAttempted()
            throws Exception {
        writeLocationData(getSavedLocationContext(), true);
    }

    public synchronized void saveLocationContext(String context)
            throws Exception {
        if (context == null || context.trim().isEmpty()) {
            throw new IllegalArgumentException("Location context is empty.");
        }

        writeLocationData(context, true);
    }

    private void writeLocationData(String context, boolean attempted)
            throws Exception {
        File directory = locationFile.getParentFile();

        if (directory == null) {
            throw new IllegalStateException("Personal location directory unavailable.");
        }

        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalStateException("Cannot create Personal location directory.");
        }

        JSONObject root = new JSONObject();
        root.put("locationContext", context == null ? "" : context);
        root.put("initialAttempted", attempted);
        root.put("updatedAt", System.currentTimeMillis());

        AtomicFile atomicFile = new AtomicFile(locationFile);
        FileOutputStream output = null;

        try {
            output = atomicFile.startWrite();
            output.write(
                root.toString(2).getBytes(StandardCharsets.UTF_8)
            );
            atomicFile.finishWrite(output);
            output = null;

        } catch (Exception error) {
            if (output != null) {
                atomicFile.failWrite(output);
            }
            throw error;
        }
    }

    private int ensureMessageNumbers(JSONArray entries) throws Exception {
        int highest = lastAssignedMessageNumber;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;
            highest = Math.max(highest, item.optInt("messageNumber", 0));
        }

        boolean changed = false;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            if (item.optInt("messageNumber", 0) <= 0) {
                item.put("messageNumber", ++highest);
                changed = true;
            }
        }

        lastAssignedMessageNumber = highest;

        if (changed) {
            writeEntries(entries);
        }

        return highest;
    }

    private JSONArray readEntries() throws Exception {
        if (!personalFile.exists()) {
            lastAssignedMessageNumber = 0;
            return new JSONArray();
        }

        try (FileInputStream input = new FileInputStream(personalFile);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {

            byte[] buffer = new byte[4096];
            int count;

            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }

            JSONObject root = new JSONObject(
                new String(output.toByteArray(), StandardCharsets.UTF_8)
            );

            JSONArray entries = root.optJSONArray("entries");
            if (entries == null) entries = new JSONArray();

            int highest = Math.max(0, root.optInt("lastMessageNumber", 0));

            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item != null) {
                    highest = Math.max(
                        highest, item.optInt("messageNumber", 0)
                    );
                }
            }

            lastAssignedMessageNumber = highest;
            return entries;
        }
    }

    private void writeEntries(JSONArray entries) throws Exception {
        File directory = personalFile.getParentFile();

        if (directory == null) {
            throw new IllegalStateException("Personal Folder directory unavailable.");
        }

        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalStateException("Cannot create Personal Folder directory.");
        }

        JSONObject root = new JSONObject();
        root.put("version", 1);
        root.put("lastMessageNumber", lastAssignedMessageNumber);
        root.put("entries", entries);

        File temporary = new File(directory, "personal.json.tmp");

        try (FileOutputStream output = new FileOutputStream(temporary, false)) {
            output.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
            output.flush();
            output.getFD().sync();
        }

        if (!temporary.renameTo(personalFile)) {
            if (personalFile.exists() && !personalFile.delete()) {
                throw new IllegalStateException("Cannot replace Personal Folder file.");
            }

            if (!temporary.renameTo(personalFile)) {
                throw new IllegalStateException("Cannot save Personal Folder file.");
            }
        }
    }

    private static int countEntries(JSONArray entries) {
        int count = 0;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            if (item.optInt("messageNumber", 0) > 0 &&
                    !item.optString("text", "").trim().isEmpty()) {
                count++;
            }
        }

        return count;
    }

    private static JSONObject result(String status, String message)
            throws Exception {
        JSONObject response = new JSONObject();
        response.put("status", status);
        response.put("message", message);
        return response;
    }
}
