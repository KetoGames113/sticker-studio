package com.ketogames.stickerstudio;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Stores sticker packs in internal storage, in the layout WhatsApp's ContentProvider contract needs. */
public final class PackStore {
    public static final int MAX_STATIC = 100 * 1024;
    public static final int MAX_ANIMATED = 500 * 1024;
    public static final int MAX_TRAY = 50 * 1024;
    private static final Object LOCK = new Object();

    public static final class Sticker {
        public String file;
        public List<String> emojis = new ArrayList<>();
        public String accessibility = "";
    }

    public static final class Pack {
        public String id, name, publisher, tray, source = "user";
        public int version = 1;
        public boolean animated;
        public long updated;
        public List<Sticker> stickers = new ArrayList<>();

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("identifier", id).put("name", name).put("publisher", publisher)
             .put("tray_image_file", tray).put("image_data_version", version)
             .put("animated_sticker_pack", animated).put("source", source).put("updated", updated);
            JSONArray a = new JSONArray();
            for (Sticker s : stickers) {
                JSONObject j = new JSONObject();
                j.put("image_file", s.file).put("emojis", new JSONArray(s.emojis)).put("accessibility_text", s.accessibility);
                a.put(j);
            }
            o.put("stickers", a);
            return o;
        }

        static Pack fromJson(JSONObject o) {
            Pack p = new Pack();
            p.id = o.optString("identifier");
            p.name = o.optString("name");
            p.publisher = o.optString("publisher");
            p.tray = o.optString("tray_image_file", "tray.png");
            p.version = o.optInt("image_data_version", 1);
            p.animated = o.optBoolean("animated_sticker_pack");
            p.source = o.optString("source", "user");
            p.updated = o.optLong("updated");
            JSONArray a = o.optJSONArray("stickers");
            if (a != null) for (int i = 0; i < a.length(); i++) {
                JSONObject j = a.optJSONObject(i);
                if (j == null) continue;
                Sticker s = new Sticker();
                s.file = j.optString("image_file");
                s.accessibility = j.optString("accessibility_text", "");
                JSONArray e = j.optJSONArray("emojis");
                if (e != null) for (int k = 0; k < e.length(); k++) s.emojis.add(e.optString(k));
                if (s.emojis.isEmpty()) s.emojis.add("😀");
                p.stickers.add(s);
            }
            return p;
        }
    }

    private PackStore() {}

    public static File root(Context c) {
        File d = new File(c.getFilesDir(), "packs");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File dir(Context c, String id) { return new File(root(c), id); }

    public static List<Pack> list(Context c) {
        List<Pack> out = new ArrayList<>();
        File[] ds = root(c).listFiles();
        if (ds == null) return out;
        for (File d : ds) {
            Pack p = read(d);
            if (p != null) out.add(p);
        }
        Collections.sort(out, (a, b) -> Long.compare(b.updated, a.updated));
        return out;
    }

    public static Pack get(Context c, String id) {
        if (id == null || !safeId(id)) return null;
        return read(dir(c, id));
    }

    private static Pack read(File d) {
        File f = new File(d, "pack.json");
        if (!f.isFile()) return null;
        try { return Pack.fromJson(new JSONObject(new String(readAll(new FileInputStream(f)), StandardCharsets.UTF_8))); }
        catch (Exception e) { return null; }
    }

    public static boolean delete(Context c, String id) {
        if (!safeId(id)) return false;
        synchronized (LOCK) { return rm(dir(c, id)); }
    }

    static boolean safeId(String id) { return id != null && id.matches("[A-Za-z0-9_.\\- ]{1,128}"); }

    /** Imports a .wastickers / .zip file. Returns the created or updated packs (more than 30 stickers are split). */
    public static List<Pack> importZip(Context c, InputStream in, String fallbackId, String source) throws Exception {
        Map<String, byte[]> files = new HashMap<>();
        try (ZipInputStream zin = new ZipInputStream(in)) {
            ZipEntry e;
            long total = 0;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String n = e.getName();
                int slash = n.lastIndexOf('/');
                String base = slash >= 0 ? n.substring(slash + 1) : n;
                if (base.isEmpty() || base.startsWith(".") || n.contains("__MACOSX")) continue;
                byte[] b = readAll(zin, 12 * 1024 * 1024);
                total += b.length;
                if (total > 200L * 1024 * 1024) throw new Exception("الملف كبير جدًا");
                files.put(base, b);
            }
        }
        if (files.isEmpty()) throw new Exception("الملف فارغ أو ليس ZIP صالحًا");

        JSONObject meta = null;
        if (files.containsKey("pack.json")) {
            try { meta = new JSONObject(new String(files.get("pack.json"), StandardCharsets.UTF_8)); } catch (Exception ignored) {}
        }
        String title = text(files.get("title.txt"));
        String author = text(files.get("author.txt"));
        if (meta != null) {
            if (title.isEmpty()) title = meta.optString("name");
            if (author.isEmpty()) author = meta.optString("publisher");
        }
        if (title.isEmpty()) title = "ملصقاتي";
        if (author.isEmpty()) author = "Sticker Studio";

        Map<String, JSONObject> stickerMeta = new HashMap<>();
        if (meta != null && meta.optJSONArray("stickers") != null) {
            JSONArray a = meta.optJSONArray("stickers");
            for (int i = 0; i < a.length(); i++) {
                JSONObject j = a.optJSONObject(i);
                if (j != null) stickerMeta.put(j.optString("image_file"), j);
            }
        }

        String trayName = null;
        List<String> names = new ArrayList<>();
        for (String n : files.keySet()) {
            String l = n.toLowerCase(Locale.ROOT);
            if (!(l.endsWith(".webp") || l.endsWith(".png") || l.endsWith(".jpg") || l.endsWith(".jpeg"))) continue;
            if (l.startsWith("tray.") || l.startsWith("tray_") || l.startsWith("icon.")) { trayName = n; continue; }
            names.add(n);
        }
        Collections.sort(names);
        if (names.isEmpty()) throw new Exception("لا توجد ملصقات داخل الملف");

        // Prepare stickers
        List<byte[]> anim = new ArrayList<>(), stat = new ArrayList<>();
        List<String> animN = new ArrayList<>(), statN = new ArrayList<>();
        for (String n : names) {
            byte[] b = files.get(n);
            if (isAnimatedWebp(b)) {
                if (b.length > MAX_ANIMATED) continue;
                anim.add(b); animN.add(n);
            } else {
                byte[] s = normalizeStatic(b);
                if (s != null) { stat.add(s); statN.add(n); }
            }
        }

        String baseId = meta != null && safeId(meta.optString("identifier")) ? meta.optString("identifier") : (fallbackId != null ? fallbackId : "pack_" + shortHash(title + author + names));
        baseId = baseId.replaceAll("[^A-Za-z0-9_.\\-]", "_");
        if (baseId.length() > 100) baseId = baseId.substring(0, 100);

        List<Pack> out = new ArrayList<>();
        byte[] trayBytes = trayName != null ? files.get(trayName) : null;
        boolean both = !anim.isEmpty() && !stat.isEmpty();
        if (!stat.isEmpty()) out.addAll(save(c, baseId + (both ? "_s" : ""), title, author, false, stat, statN, stickerMeta, trayBytes, source));
        if (!anim.isEmpty()) out.addAll(save(c, baseId + (both ? "_a" : ""), title + (both ? " متحركة" : ""), author, true, anim, animN, stickerMeta, trayBytes, source));
        if (out.isEmpty()) throw new Exception("لم تمر أي ملصقات من فحص واتساب (الحجم أو الصيغة)");
        return out;
    }

    private static List<Pack> save(Context c, String id, String title, String author, boolean animated,
                                   List<byte[]> data, List<String> origNames, Map<String, JSONObject> meta,
                                   byte[] trayBytes, String source) throws Exception {
        List<Pack> out = new ArrayList<>();
        int total = data.size();
        int parts = (total + 29) / 30;
        int per = (int) Math.ceil(total / (double) parts);
        if (total < 3) throw new Exception("واتساب يحتاج 3 ملصقات على الأقل في الحزمة (يوجد " + total + ")");
        for (int p = 0; p < parts; p++) {
            int from = p * per, to = Math.min(total, from + per);
            String pid = parts > 1 ? id + "_" + (p + 1) : id;
            String pname = parts > 1 ? title + " " + (p + 1) : title;
            synchronized (LOCK) {
                File d = dir(c, pid);
                Pack old = read(d);
                File tmp = new File(root(c), "." + pid + ".tmp");
                rm(tmp);
                tmp.mkdirs();
                Pack pk = new Pack();
                pk.id = pid; pk.name = trim(pname, 128); pk.publisher = trim(author, 128);
                pk.animated = animated; pk.source = source; pk.updated = System.currentTimeMillis();
                pk.version = old != null ? old.version + 1 : 1;
                for (int i = from; i < to; i++) {
                    String fn = String.format(Locale.ROOT, "%02d.webp", i - from + 1);
                    write(new File(tmp, fn), data.get(i));
                    Sticker s = new Sticker();
                    s.file = fn;
                    JSONObject m = meta.get(origNames.get(i));
                    if (m != null) {
                        JSONArray e = m.optJSONArray("emojis");
                        if (e != null) for (int k = 0; k < e.length() && k < 3; k++) if (!e.optString(k).isEmpty()) s.emojis.add(e.optString(k));
                        s.accessibility = trim(m.optString("accessibility_text", ""), animated ? 255 : 125);
                    }
                    if (s.emojis.isEmpty()) s.emojis.add("😀");
                    pk.stickers.add(s);
                }
                byte[] tray = makeTray(trayBytes != null && p == 0 ? trayBytes : data.get(from));
                if (tray == null && trayBytes != null) tray = makeTray(data.get(from));
                if (tray == null) throw new Exception("تعذّر إنشاء أيقونة الحزمة");
                pk.tray = "tray.png";
                write(new File(tmp, pk.tray), tray);
                write(new File(tmp, "pack.json"), pk.toJson().toString(2).getBytes(StandardCharsets.UTF_8));
                rm(d);
                if (!tmp.renameTo(d)) throw new IOException("تعذّر حفظ الحزمة");
                out.add(pk);
            }
        }
        return out;
    }

    // ---------- Image helpers ----------
    public static boolean isAnimatedWebp(byte[] b) {
        return b != null && b.length > 21 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P'
                && b[12] == 'V' && b[13] == 'P' && b[14] == '8' && b[15] == 'X' && (b[20] & 0x02) != 0;
    }

    private static boolean isWebp(byte[] b) {
        return b != null && b.length > 12 && b[0] == 'R' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P';
    }

    /** Returns a 512x512 WebP <= 100KB, re-encoding when needed. */
    private static byte[] normalizeStatic(byte[] b) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(b, 0, b.length, o);
        if (o.outWidth <= 0) return null;
        if (isWebp(b) && o.outWidth == 512 && o.outHeight == 512 && b.length <= MAX_STATIC) return b;
        Bitmap src = decodeScaled(b, 1024);
        if (src == null) return null;
        Bitmap out = fit(src, 512);
        src.recycle();
        try {
            for (int q = 92; q >= 10; q -= 8) {
                byte[] r = compress(out, webpFormat(), q);
                if (r.length <= MAX_STATIC || q <= 10) return r.length <= MAX_STATIC ? r : null;
            }
            return null;
        } finally { out.recycle(); }
    }

    private static byte[] makeTray(byte[] b) {
        Bitmap src = decodeScaled(b, 512);
        if (src == null) return null;
        Bitmap t = fit(src, 96);
        src.recycle();
        try {
            byte[] png = compress(t, Bitmap.CompressFormat.PNG, 100);
            if (png.length <= MAX_TRAY) return png;
            for (int q = 90; q >= 20; q -= 10) {
                byte[] w = compress(t, webpFormat(), q);
                if (w.length <= MAX_TRAY) return w;
            }
            return null;
        } finally { t.recycle(); }
    }

    private static Bitmap decodeScaled(byte[] b, int max) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(b, 0, b.length, o);
        int s = 1;
        while (o.outWidth / (s * 2) >= max && o.outHeight / (s * 2) >= max) s *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = s;
        o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(b, 0, b.length, o2);
    }

    private static Bitmap fit(Bitmap src, int size) {
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        float sc = Math.min(size / (float) src.getWidth(), size / (float) src.getHeight());
        int w = Math.max(1, Math.round(src.getWidth() * sc)), h = Math.max(1, Math.round(src.getHeight() * sc));
        int x = (size - w) / 2, y = (size - h) / 2;
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        cv.drawBitmap(src, null, new Rect(x, y, x + w, y + h), p);
        return out;
    }

    @SuppressWarnings("deprecation")
    private static Bitmap.CompressFormat webpFormat() {
        return Build.VERSION.SDK_INT >= 30 ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
    }

    private static byte[] compress(Bitmap b, Bitmap.CompressFormat f, int q) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        b.compress(f, q, bo);
        return bo.toByteArray();
    }

    // ---------- IO helpers ----------
    static byte[] readAll(InputStream in) throws IOException { return readAll(in, Integer.MAX_VALUE); }

    static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
            bo.write(buf, 0, n);
            if (bo.size() > max) throw new IOException("ملف داخلي كبير جدًا");
        }
        return bo.toByteArray();
    }

    static void write(File f, byte[] b) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); }
    }

    static boolean rm(File f) {
        if (!f.exists()) return true;
        File[] ch = f.listFiles();
        if (ch != null) for (File x : ch) rm(x);
        return f.delete();
    }

    private static String text(byte[] b) {
        if (b == null) return "";
        String s = new String(b, StandardCharsets.UTF_8).trim();
        if (s.startsWith("﻿")) s = s.substring(1);
        return s.split("\n")[0].trim();
    }

    private static String trim(String s, int n) { return s == null ? "" : (s.length() > n ? s.substring(0, n) : s); }

    static String shortHash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 5; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) { return Long.toHexString(System.nanoTime()); }
    }
}
