package com.ketogames.stickerstudio;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Over-the-air updates without reinstalling the APK:
 *  - studio/studio.html (the whole sticker-making tool) is downloaded when it changes on GitHub
 *  - every packs/*.wastickers in the repo is downloaded and installed when new or changed
 * Only changed files are downloaded (compared by SHA-256 listed in manifest.json).
 */
public final class UpdateManager {
    private static final String PREFS = "updates";
    private static final Object LOCK = new Object();

    private UpdateManager() {}

    public static String rawBase() { return "https://raw.githubusercontent.com/" + BuildConfig.REPO + "/main/"; }

    public static File studioFile(Context c) { return new File(new File(c.getFilesDir(), "studio"), "studio.html"); }

    /** Called on start: if the APK itself changed, forget the downloaded studio so the bundled (newer) one is used. */
    public static void onAppStart(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (p.getInt("apk_vc", -1) != BuildConfig.VERSION_CODE) {
            studioFile(c).delete();
            String bundled = "";
            try (InputStream in = c.getAssets().open("studio.html")) { bundled = sha256(PackStore.readAll(in)); } catch (Exception ignored) {}
            p.edit().putInt("apk_vc", BuildConfig.VERSION_CODE).putString("studio_sha", bundled).apply();
        }
    }

    public static InputStream openStudio(Context c) throws IOException {
        File f = studioFile(c);
        if (f.isFile() && f.length() > 1000) return new FileInputStream(f);
        return c.getAssets().open("studio.html");
    }

    public static JSONObject check(Context c) {
        synchronized (LOCK) {
            JSONObject r = new JSONObject();
            try {
                r.put("type", "update");
                SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                JSONObject m = new JSONObject(new String(get(rawBase() + "manifest.json?t=" + System.currentTimeMillis(), 2_000_000), StandardCharsets.UTF_8));
                SharedPreferences.Editor ed = p.edit();

                // 1) Studio (the tool itself)
                JSONObject st = m.optJSONObject("studio");
                if (st != null) {
                    String sha = st.optString("sha");
                    int minApk = st.optInt("minApk", 1);
                    if (!sha.isEmpty() && !sha.equals(p.getString("studio_sha", "")) && minApk <= BuildConfig.VERSION_CODE) {
                        byte[] b = get(rawBase() + st.optString("file", "studio/studio.html") + "?v=" + sha, 20_000_000);
                        if (sha256(b).equals(sha)) {
                            File f = studioFile(c);
                            f.getParentFile().mkdirs();
                            File tmp = new File(f.getPath() + ".tmp");
                            PackStore.write(tmp, b);
                            if (tmp.renameTo(f)) { ed.putString("studio_sha", sha); r.put("studioUpdated", true); }
                        }
                    }
                    if (minApk > BuildConfig.VERSION_CODE) r.put("studioNeedsApk", true);
                }

                // 2) Packs published in the repo
                JSONArray added = new JSONArray(), errors = new JSONArray();
                JSONArray packs = m.optJSONArray("packs");
                if (packs != null) for (int i = 0; i < packs.length(); i++) {
                    JSONObject pk = packs.optJSONObject(i);
                    if (pk == null) continue;
                    String file = pk.optString("file"), sha = pk.optString("sha");
                    if (file.isEmpty() || sha.isEmpty() || sha.equals(p.getString("pack:" + file, ""))) continue;
                    try {
                        byte[] b = get(rawBase() + encodePath(file) + "?v=" + sha, 60_000_000);
                        String base = file.substring(file.lastIndexOf('/') + 1).replaceAll("\\.[^.]+$", "");
                        String id = "repo_" + base.replaceAll("[^A-Za-z0-9_.\\-]", "_");
                        if (id.equals("repo_") || id.replace("_", "").length() < 5) id = "repo_" + PackStore.shortHash(file);
                        for (PackStore.Pack x : PackStore.importZip(c, new java.io.ByteArrayInputStream(b), id, "repo"))
                            added.put(new JSONObject().put("id", x.id).put("name", x.name));
                        ed.putString("pack:" + file, sha);
                    } catch (Exception e) {
                        errors.put(file + ": " + e.getMessage());
                    }
                }
                r.put("packsAdded", added);
                if (errors.length() > 0) r.put("errors", errors);

                // 3) Is a newer APK released? (only needed for native changes; just a notice)
                try {
                    JSONObject rel = new JSONObject(new String(get("https://api.github.com/repos/" + BuildConfig.REPO + "/releases/latest", 500_000), StandardCharsets.UTF_8));
                    int vc = Integer.parseInt(rel.optString("tag_name", "v0").replaceAll("[^0-9]", ""));
                    if (vc > BuildConfig.VERSION_CODE) r.put("apk", new JSONObject().put("version", vc).put("url", rel.optString("html_url")));
                } catch (Exception ignored) {}

                ed.putLong("last_check", System.currentTimeMillis()).apply();
                r.put("ok", true);
            } catch (Exception e) {
                try { r.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
            }
            return r;
        }
    }

    private static String encodePath(String path) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String s : path.split("/")) {
            if (sb.length() > 0) sb.append('/');
            sb.append(java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20"));
        }
        return sb.toString();
    }

    static byte[] get(String url, int max) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(15000);
        h.setReadTimeout(30000);
        h.setRequestProperty("User-Agent", "StickerStudio/" + BuildConfig.VERSION_NAME);
        h.setRequestProperty("Cache-Control", "no-cache");
        try {
            int code = h.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = h.getInputStream()) { return PackStore.readAll(in, max); }
        } finally { h.disconnect(); }
    }

    static String sha256(byte[] b) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    @SuppressWarnings("unused")
    static void copy(InputStream in, File f) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        }
    }
}
