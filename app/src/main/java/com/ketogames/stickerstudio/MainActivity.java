package com.ketogames.stickerstudio;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String HOST = "app.stickerstudio.local";
    private static final String ORIGIN = "https://" + HOST;
    private static final int REQ_FILES = 101, REQ_ADD_PACK = 200;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final Map<String, File> transfers = new HashMap<>();
    private final Map<String, Uri> shared = new HashMap<>();
    private final List<String> pending = new ArrayList<>();
    private boolean pageReady = false;
    private String addingPackId = null;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        UpdateManager.onAppStart(this);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0C120E"));
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                return serve(u);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                openExternal(u.toString());
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) { pageReady = false; }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                ArrayList<String> mimes = new ArrayList<>();
                for (String a : params.getAcceptTypes()) for (String t : a.split(",")) {
                    t = t.trim();
                    if (t.contains("/")) mimes.add(t);
                    else if (t.startsWith(".")) {
                        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(t.substring(1));
                        if (m != null) mimes.add(m);
                    }
                }
                if (!mimes.isEmpty()) i.putExtra(Intent.EXTRA_MIME_TYPES, mimes.toArray(new String[0]));
                if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(Intent.createChooser(i, "اختر الملفات"), REQ_FILES); }
                catch (ActivityNotFoundException e) { fileCallback = null; return false; }
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) { request.deny(); }

            @Override
            public boolean onConsoleMessage(ConsoleMessage m) { return super.onConsoleMessage(m); }
        });

        web.loadUrl(ORIGIN + "/studio.html");
        handleIntent(getIntent());

        bg.execute(() -> {
            JSONObject r = UpdateManager.check(this);
            emit(r);
        });
    }

    // ---------- Local web server ----------
    private WebResourceResponse serve(Uri u) {
        try {
            String path = u.getPath() == null ? "/" : u.getPath();
            Map<String, String> h = new HashMap<>();
            h.put("Cache-Control", "no-store");
            h.put("Access-Control-Allow-Origin", "*");
            if (path.equals("/") || path.equals("/studio.html")) {
                return resp("text/html", "utf-8", UpdateManager.openStudio(this), h);
            }
            if (path.startsWith("/pack/")) {
                List<String> seg = u.getPathSegments();
                if (seg.size() == 3 && PackStore.safeId(seg.get(1)) && !seg.get(2).contains("..")) {
                    File f = new File(PackStore.dir(this, seg.get(1)), seg.get(2));
                    if (f.isFile()) return resp(seg.get(2).endsWith(".png") ? "image/png" : "image/webp", null, new FileInputStream(f), h);
                }
            }
            if (path.startsWith("/shared/")) {
                Uri src = shared.get(u.getLastPathSegment());
                if (src != null) {
                    String type = getContentResolver().getType(src);
                    return resp(type == null ? "application/octet-stream" : type, null, getContentResolver().openInputStream(src), h);
                }
            }
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h, new java.io.ByteArrayInputStream(new byte[0]));
        } catch (Exception e) {
            return null;
        }
    }

    private static WebResourceResponse resp(String mime, String enc, InputStream in, Map<String, String> h) {
        return new WebResourceResponse(mime, enc, 200, "OK", h, in);
    }

    // ---------- Events to JS ----------
    private void emit(JSONObject o) {
        final String js = "window.__appEvent&&window.__appEvent(" + JSONObject.quote(o.toString()) + ")";
        ui.post(() -> {
            if (!pageReady) { pending.add(js); return; }
            web.evaluateJavascript(js, null);
        });
    }

    private void toast(String m) { ui.post(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show()); }

    // ---------- Incoming files ----------
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent in) {
        if (in == null) return;
        String act = in.getAction();
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_VIEW.equals(act) && in.getData() != null) uris.add(in.getData());
        else if (Intent.ACTION_SEND.equals(act)) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(act)) {
            ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) uris.addAll(l);
        }
        if (uris.isEmpty()) return;
        in.setAction(null);
        JSONArray media = new JSONArray();
        for (Uri u : uris) {
            String type = String.valueOf(getContentResolver().getType(u));
            String name = displayName(u);
            if (type.startsWith("image/") || type.startsWith("video/")) {
                String key = Long.toHexString(System.nanoTime());
                shared.put(key, u);
                try { media.put(new JSONObject().put("url", ORIGIN + "/shared/" + key).put("name", name).put("type", type)); } catch (Exception ignored) {}
            } else {
                importUri(u, name);
            }
        }
        if (media.length() > 0) {
            try { emit(new JSONObject().put("type", "shared").put("files", media)); } catch (Exception ignored) {}
        }
    }

    private void importUri(Uri u, String name) {
        bg.execute(() -> {
            try (InputStream is = getContentResolver().openInputStream(u)) {
                List<PackStore.Pack> ps = PackStore.importZip(this, is, null, "user");
                JSONArray a = new JSONArray();
                for (PackStore.Pack p : ps) a.put(new JSONObject().put("id", p.id).put("name", p.name));
                emit(new JSONObject().put("type", "imported").put("packs", a));
            } catch (Exception e) {
                try { emit(new JSONObject().put("type", "error").put("message", "تعذّر استيراد " + name + ": " + e.getMessage())); } catch (Exception ignored) {}
            }
        });
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        String l = u.getLastPathSegment();
        return l == null ? "file" : l;
    }

    // ---------- WhatsApp ----------
    private boolean installed(String pkg) {
        try { getPackageManager().getPackageInfo(pkg, 0); return true; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }

    private void addToWhatsApp(String id, String which) {
        PackStore.Pack p = PackStore.get(this, id);
        if (p == null) { toast("الحزمة غير موجودة"); return; }
        String pkg = which != null && !which.isEmpty() ? which : (installed("com.whatsapp") ? "com.whatsapp" : (installed("com.whatsapp.w4b") ? "com.whatsapp.w4b" : null));
        Intent i = new Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK");
        i.putExtra("sticker_pack_id", p.id);
        i.putExtra("sticker_pack_authority", BuildConfig.AUTHORITY);
        i.putExtra("sticker_pack_name", p.name);
        if (pkg != null) i.setPackage(pkg);
        addingPackId = p.id;
        try { startActivityForResult(i, REQ_ADD_PACK); }
        catch (ActivityNotFoundException e) {
            addingPackId = null;
            toast("واتساب غير مثبت على هذا الجهاز");
            try { emit(new JSONObject().put("type", "addResult").put("id", id).put("ok", false).put("error", "واتساب غير مثبت")); } catch (Exception ignored) {}
        }
    }

    private boolean isWhitelisted(String id) {
        for (String pkg : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
            if (!installed(pkg)) continue;
            Uri q = new Uri.Builder().scheme("content").authority(pkg + ".provider.sticker_whitelist_check")
                    .appendPath("is_whitelisted").appendQueryParameter("authority", BuildConfig.AUTHORITY)
                    .appendQueryParameter("identifier", id).build();
            try (Cursor c = getContentResolver().query(q, null, null, null, null)) {
                if (c != null && c.moveToFirst() && c.getInt(c.getColumnIndexOrThrow("result")) == 1) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILES) {
            if (fileCallback == null) return;
            Uri[] out = null;
            if (res == RESULT_OK && data != null) {
                ClipData cd = data.getClipData();
                if (cd != null) {
                    out = new Uri[cd.getItemCount()];
                    for (int i = 0; i < out.length; i++) out[i] = cd.getItemAt(i).getUri();
                } else if (data.getData() != null) out = new Uri[]{data.getData()};
            }
            fileCallback.onReceiveValue(out);
            fileCallback = null;
        } else if (req == REQ_ADD_PACK) {
            String id = addingPackId;
            addingPackId = null;
            try {
                JSONObject o = new JSONObject().put("type", "addResult").put("id", id);
                if (res == RESULT_OK) o.put("ok", true);
                else {
                    String err = data != null ? data.getStringExtra("validation_error") : null;
                    o.put("ok", false).put("cancelled", err == null).put("error", err == null ? "" : err);
                }
                emit(o);
            } catch (Exception ignored) {}
        }
    }

    private void openExternal(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) {}
    }

    // ---------- Save to Downloads ----------
    private String saveToDownloads(File src, String name, String mime) throws Exception {
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/StickerStudio");
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("تعذّر الحفظ");
            try (OutputStream o = getContentResolver().openOutputStream(uri); InputStream in = new FileInputStream(src)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            }
            return "Download/StickerStudio/" + name;
        } else {
            File dir = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "StickerStudio");
            dir.mkdirs();
            File dst = new File(dir, name);
            try (InputStream in = new FileInputStream(src); OutputStream o = new FileOutputStream(dst)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            }
            return dst.getAbsolutePath();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("(function(){var d=document.querySelector('dialog[open]');if(d){d.close();return 1}return 0})()", r -> {
            if (!"1".equals(r)) MainActivity.super.onBackPressed();
        });
    }

    @Override
    protected void onDestroy() {
        bg.shutdownNow();
        io.shutdownNow();
        web.destroy();
        super.onDestroy();
    }

    // ---------- JavaScript bridge ----------
    private final class Bridge {
        @JavascriptInterface
        public void ready() {
            ui.post(() -> {
                pageReady = true;
                for (String js : pending) web.evaluateJavascript(js, null);
                pending.clear();
            });
        }

        @JavascriptInterface
        public String info() {
            try {
                return new JSONObject().put("versionCode", BuildConfig.VERSION_CODE).put("versionName", BuildConfig.VERSION_NAME)
                        .put("whatsapp", installed("com.whatsapp")).put("business", installed("com.whatsapp.w4b"))
                        .put("repo", BuildConfig.REPO).toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public String begin() {
            String t = Long.toHexString(System.nanoTime());
            File f = new File(getCacheDir(), "tx_" + t);
            f.delete();
            synchronized (transfers) { transfers.put(t, f); }
            return t;
        }

        @JavascriptInterface
        public boolean chunk(String token, String b64) {
            File f;
            synchronized (transfers) { f = transfers.get(token); }
            if (f == null) return false;
            try (FileOutputStream o = new FileOutputStream(f, true)) {
                o.write(Base64.decode(b64, Base64.DEFAULT));
                return true;
            } catch (Exception e) { return false; }
        }

        private File take(String token) {
            synchronized (transfers) { return transfers.remove(token); }
        }

        /** Finish a transfer of a .wastickers zip: import into the app. Result arrives as event {type:'cb',cb,...}. */
        @JavascriptInterface
        public void finishPack(String token, String cb) {
            File f = take(token);
            bg.execute(() -> {
                JSONObject r = new JSONObject();
                try {
                    r.put("type", "cb").put("cb", cb);
                    if (f == null) throw new Exception("نقل غير صالح");
                    try (InputStream in = new FileInputStream(f)) {
                        List<PackStore.Pack> ps = PackStore.importZip(MainActivity.this, in, null, "user");
                        JSONArray a = new JSONArray();
                        for (PackStore.Pack p : ps) a.put(new JSONObject().put("id", p.id).put("name", p.name).put("count", p.stickers.size()));
                        r.put("ok", true).put("packs", a);
                    }
                } catch (Exception e) {
                    try { r.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
                } finally { if (f != null) f.delete(); }
                emit(r);
            });
        }

        @JavascriptInterface
        public void finishFile(String token, String name, String mime, String cb) {
            File f = take(token);
            io.execute(() -> {
                JSONObject r = new JSONObject();
                try {
                    r.put("type", "cb").put("cb", cb);
                    if (f == null) throw new Exception("نقل غير صالح");
                    r.put("ok", true).put("path", saveToDownloads(f, name, mime));
                } catch (Exception e) {
                    try { r.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
                } finally { if (f != null) f.delete(); }
                emit(r);
            });
        }

        @JavascriptInterface
        public String listPacks() {
            JSONArray a = new JSONArray();
            try {
                for (PackStore.Pack p : PackStore.list(MainActivity.this)) {
                    JSONArray th = new JSONArray();
                    for (int i = 0; i < Math.min(5, p.stickers.size()); i++)
                        th.put(ORIGIN + "/pack/" + Uri.encode(p.id) + "/" + p.stickers.get(i).file + "?v=" + p.version);
                    a.put(new JSONObject().put("id", p.id).put("name", p.name).put("publisher", p.publisher)
                            .put("count", p.stickers.size()).put("animated", p.animated).put("source", p.source)
                            .put("version", p.version).put("tray", ORIGIN + "/pack/" + Uri.encode(p.id) + "/" + p.tray + "?v=" + p.version)
                            .put("thumbs", th));
                }
            } catch (Exception ignored) {}
            return a.toString();
        }

        @JavascriptInterface
        public void checkAdded(String idsJson) {
            io.execute(() -> {
                try {
                    JSONArray ids = new JSONArray(idsJson);
                    JSONObject res = new JSONObject();
                    for (int i = 0; i < ids.length(); i++) res.put(ids.getString(i), isWhitelisted(ids.getString(i)));
                    emit(new JSONObject().put("type", "added").put("map", res));
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void addToWhatsApp(String id, String pkg) { ui.post(() -> MainActivity.this.addToWhatsApp(id, pkg)); }

        @JavascriptInterface
        public boolean deletePack(String id) { return PackStore.delete(MainActivity.this, id); }

        @JavascriptInterface
        public void checkUpdates() { bg.execute(() -> emit(UpdateManager.check(MainActivity.this))); }

        @JavascriptInterface
        public void reload() { ui.post(() -> web.loadUrl(ORIGIN + "/studio.html?t=" + System.currentTimeMillis())); }

        @JavascriptInterface
        public void openUrl(String url) { ui.post(() -> openExternal(url)); }

        @JavascriptInterface
        public void toast(String msg) { MainActivity.this.toast(msg); }
    }

    @SuppressWarnings("unused")
    private static String lower(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT); }

    @SuppressWarnings("unused")
    private void hideSystemUi() { getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE); }
}
