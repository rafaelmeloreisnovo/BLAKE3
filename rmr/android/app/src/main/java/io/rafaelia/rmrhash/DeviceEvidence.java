/* Copyright (c) 2026 Rafael Melo Reis. Licensed under rmr/LICENSE_RMR. */
package io.rafaelia.rmrhash;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;

/** Hosted Android custody adapter; observations are not hardware attestation. */
final class DeviceEvidence {
    private DeviceEvidence() {}
    private static final String[] LIBS = {"libofficialhash.so", "libforkhash.so", "librmrhash.so"};

    static String sha256(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (n > 0) md.update(buffer, 0, n);
        }
        return hex(md.digest());
    }

    private static String hex(byte[] bytes) {
        final char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            out[2*i] = digits[(bytes[i] & 255) >>> 4];
            out[2*i+1] = digits[bytes[i] & 15];
        }
        return new String(out);
    }

    // Validates the packaged ELF header, not the mapped in-memory image.
    static boolean elfMatches(byte[] h, int elfClass, int machine) {
        return h.length >= 20 && h[0] == 0x7f && h[1] == 'E'
            && h[2] == 'L' && h[3] == 'F' && h[4] == elfClass
            && h[5] == 1 && h[6] == 1
            && (h[16] & 255) == 3 && h[17] == 0
            && ((h[18] & 255) | ((h[19] & 255) << 8)) == machine;
    }

    static String capture(Context ctx, String rawReceipt, boolean kat) throws Exception {
        String id = UUID.randomUUID().toString();
        JSONObject j = new JSONObject();
        j.put("schema", "rmr.android.device-evidence/v1");
        j.put("id", id);
        j.put("wall_time_ms_untrusted", System.currentTimeMillis());
        j.put("elapsed_realtime_ns", android.os.SystemClock.elapsedRealtimeNanos());
        j.put("sdk", Build.VERSION.SDK_INT);
        j.put("android_release", Build.VERSION.RELEASE);
        j.put("manufacturer", Build.MANUFACTURER);
        j.put("model", Build.MODEL);
        j.put("soc_manufacturer", Build.VERSION.SDK_INT >= 31 ? Build.SOC_MANUFACTURER : "TOKEN_VAZIO");
        j.put("soc_model", Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : "TOKEN_VAZIO");
        j.put("process_bits", Process.is64Bit() ? 64 : 32);
        j.put("supported_abis", new JSONArray(java.util.Arrays.asList(Build.SUPPORTED_ABIS)));
        j.put("cpu_count_available", Runtime.getRuntime().availableProcessors());
        j.put("kernel", System.getProperty("os.version", "TOKEN_VAZIO"));
        try {
            long page = Os.sysconf(OsConstants._SC_PAGESIZE);
            j.put("page_size_bytes", page > 0 ? Long.valueOf(page) : JSONObject.NULL);
        } catch (Exception e) { j.put("page_size_bytes", JSONObject.NULL); }
        j.put("source_sha_declared", BuildConfig.SOURCE_SHA);
        j.put("official_sha_declared", BuildConfig.OFFICIAL_SHA);
        j.put("kat_at_activity_start", kat);
        j.put("raw_receipt", rawReceipt);
        j.put("raw_receipt_sha256", hex(MessageDigest.getInstance("SHA-256")
            .digest(rawReceipt.getBytes(StandardCharsets.UTF_8))));
        j.put("claim_allowed", false);
        j.put("scope", "LOCAL_OBSERVATION_NOT_ATTESTATION");
        boolean abiOk = true;
        String[] candidates = Process.is64Bit() ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
        String abi = candidates.length == 0 ? "TOKEN_VAZIO" : candidates[0];
        j.put("process_abi_candidate", abi);
        File apk = new File(ctx.getApplicationInfo().sourceDir);
        try (InputStream in = new FileInputStream(apk)) {
            j.put("base_apk_sha256", sha256(in));
        }
        j.put("base_apk_bytes", apk.length());
        String[] splits = ctx.getApplicationInfo().splitSourceDirs;
        j.put("split_apks_present", splits != null && splits.length != 0);
        JSONArray nativeEntries = new JSONArray();
        int machine = "arm64-v8a".equals(abi) ? 183 : "armeabi-v7a".equals(abi) ? 40 : -1;
        try (ZipFile zip = new ZipFile(apk)) {
            for (String lib : LIBS) {
                JSONObject item = new JSONObject();
                String path = "lib/" + abi + "/" + lib;
                item.put("entry", path);
                ZipEntry entry = zip.getEntry(path);
                boolean match = false;
                if (entry != null) {
                    byte[] h = new byte[20];
                    int offset = 0;
                    try (InputStream in = zip.getInputStream(entry)) {
                        while (offset < h.length) {
                            int n = in.read(h, offset, h.length - offset);
                            if (n <= 0) break;
                            offset += n;
                        }
                    }
                    match = offset == h.length && machine > 0
                        && elfMatches(h, Process.is64Bit() ? 2 : 1, machine);
                    try (InputStream in = zip.getInputStream(entry)) {
                        item.put("sha256", sha256(in));
                    }
                    item.put("bytes", entry.getSize());
                } else {
                    item.put("sha256", JSONObject.NULL);
                }
                item.put("elf_header_matches", match);
                abiOk &= match;
                nativeEntries.put(item);
            }
        }
        j.put("packaged_native_entries", nativeEntries);
        j.put("packaged_elf_header_gate", abiOk ? "PASS_SCOPED" : "FAIL_OR_MISSING");
        j.put("loaded_memory_image_sha256", JSONObject.NULL);
        j.put("target_arm64_android15", Process.is64Bit() && "arm64-v8a".equals(abi)
            && Build.VERSION.SDK_INT == 35 && abiOk);
        j.put("independent_artifact_match", "NOT_PERFORMED");
        j.put("device_attestation", "NOT_PERFORMED");
        byte[] bytes = j.toString(2).getBytes(StandardCharsets.UTF_8);
        String name = "rmr-proof-" + id + ".json";
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RMR_PROVAS");
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IllegalStateException("MEDIASTORE_INSERT");
        try (OutputStream out = ctx.getContentResolver().openOutputStream(uri, "w")) {
            if (out == null) throw new IllegalStateException("MEDIASTORE_OPEN");
            out.write(bytes);
        }
        String expected = hex(MessageDigest.getInstance("SHA-256").digest(bytes));
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null || !expected.equals(sha256(in)))
                throw new IllegalStateException("RECEIPT_READBACK_MISMATCH");
        }
        ContentValues complete = new ContentValues();
        complete.put(MediaStore.Downloads.IS_PENDING, 0);
        if (ctx.getContentResolver().update(uri, complete, null, null) != 1)
            throw new IllegalStateException("MEDIASTORE_FINALIZE");
        return "PROVA_LOCAL_SALVA=Download/RMR_PROVAS/" + name
            + "\nRECEIPT_SHA256=" + expected
            + "\nELF_GATE=" + (abiOk ? "PASS_SCOPED" : "FAIL_OR_MISSING")
            + "\nCLAIM_ALLOWED=false";
    }
}
