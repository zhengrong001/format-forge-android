package com.workbuddy.formatforge;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.ReturnCode;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Format Forge — 本地万能格式转换器
 * WebView 界面 + ffmpeg-kit 原生引擎，全程离线，文件不离开手机。
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;
    private static final int REQ_EXPORT = 1002;

    private WebView web;
    private boolean pageReady = false;
    private final List<Uri> pendingUris = new ArrayList<>();
    private String pendingExportName = null;

    private static class Job {
        String id, outputName;
        List<String> args;
        double duration;
        File input, output;
    }

    private final List<Job> jobs = new ArrayList<>();
    private int jobIndex = 0;
    private boolean running = false;
    private boolean cancelled = false;
    private long lastProgressAt = 0;
    private final List<String> recentLogs = new ArrayList<>();

    private static final Set<String> VIDEO_EXT = new HashSet<>(Arrays.asList(
            "mp4","m4v","mov","webm","mkv","avi","flv","wmv","mpg","mpeg","ts","mts","m2ts",
            "vob","3gp","ogv","ogm","rmvb","rm","asf","f4v","divx","gif","mxf","hevc","h264"));
    private static final Set<String> AUDIO_EXT = new HashSet<>(Arrays.asList(
            "mp3","wav","flac","aac","m4a","ogg","opus","wma","aiff","aif","ac3","amr",
            "ape","au","caf","m4b","mka","mp2","oga","spx","tta","wv"));
    private static final Set<String> IMAGE_EXT = new HashSet<>(Arrays.asList(
            "png","jpg","jpeg","webp","bmp","tiff","tif","tga","ppm","pgm","pbm","ico",
            "jfif","dds","exr","heic","heif","avif"));

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(0xFFF2F3EB);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getWindow().setNavigationBarColor(0xFFF2F3EB);
        }

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setDefaultTextEncodingName("utf-8");
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setTextZoom(100);

        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                if (!pendingUris.isEmpty()) {
                    List<Uri> copy = new ArrayList<>(pendingUris);
                    pendingUris.clear();
                    importUris(copy);
                }
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        web.loadUrl("file:///android_asset/web/index.html");

        collectIntentUris(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        collectIntentUris(intent);
    }

    private void collectIntentUris(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) enqueueUri(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) for (Uri u : list) enqueueUri(u);
        } else if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            enqueueUri(intent.getData());
        }
    }

    private void enqueueUri(Uri u) {
        try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (Exception ignored) {}
        if (pageReady) importUris(new ArrayList<>(Collections.singletonList(u)));
        else pendingUris.add(u);
    }

    // ------------------------------------------------------------ JS Bridge
    private class Bridge {

        @JavascriptInterface
        public String getEngineInfo() {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("engine", "FFmpeg 6.0 LTS · full-gpl");
                o.put("engineShort", "6.0 LTS");
                o.put("abi", Build.SUPPORTED_ABIS[0]);
                o.put("android", Build.VERSION.RELEASE);
                o.put("outDir", outDir().getAbsolutePath());
                return o.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + JSONObject.quote(e.getMessage()) + "}";
            }
        }

        @JavascriptInterface
        public void pickFiles() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    i.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
                    startActivityForResult(Intent.createChooser(i, "选择要转换的文件"), REQ_PICK);
                } catch (Exception e) {
                    toast("无法打开文件选择器：" + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void convert(String jobsJson) {
            if (running) { callJs("window.onBatchError(" + q("已有任务在运行") + ")"); return; }
            try {
                JSONArray arr = new JSONArray(jobsJson);
                jobs.clear();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject j = arr.getJSONObject(i);
                    Job job = new Job();
                    job.id = j.getString("id");
                    job.outputName = j.getString("outputName");
                    job.duration = j.optDouble("duration", 0);
                    job.args = new ArrayList<>();
                    JSONArray a = j.getJSONArray("args");
                    for (int k = 0; k < a.length(); k++) job.args.add(a.getString(k));
                    job.input = findInput(job.id);
                    if (job.input == null || !job.input.exists()) continue;
                    job.output = uniqueFile(job.outputName);
                    jobs.add(job);
                }
                if (jobs.isEmpty()) { callJs("window.onBatchError(" + q("文件已不存在，请重新添加") + ")"); return; }
                jobIndex = 0;
                running = true;
                cancelled = false;
                callJs("window.onBatchStart(" + jobs.size() + ")");
                runNext();
            } catch (Exception e) {
                callJs("window.onBatchError(" + q("任务解析失败：" + e.getMessage()) + ")");
            }
        }

        @JavascriptInterface
        public void cancel() {
            cancelled = true;
            try { FFmpegKit.cancel(); } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void removeFile(String id) {
            File f = findInput(id);
            if (f != null) try { f.delete(); } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void clearOutputs() {
            File[] fs = outDir().listFiles();
            if (fs != null) for (File f : fs) try { f.delete(); } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void exportFile(String name) {
            runOnUiThread(() -> {
                File f = new File(outDir(), safeName(name));
                if (!f.exists()) { toast("文件不存在"); return; }
                pendingExportName = f.getName();
                try {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType(mimeFor(f.getName()));
                    i.putExtra(Intent.EXTRA_TITLE, f.getName());
                    startActivityForResult(i, REQ_EXPORT);
                } catch (Exception e) {
                    toast("无法打开保存界面：" + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void toast(String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }
    }

    // ------------------------------------------------------------ 转换队列
    private void runNext() {
        if (cancelled || jobIndex >= jobs.size()) {
            boolean wasCancelled = cancelled;
            running = false;
            callJs("window.onBatchDone(" + wasCancelled + ")");
            return;
        }
        final Job job = jobs.get(jobIndex++);
        recentLogs.clear();
        lastProgressAt = 0;
        callJs("window.onJobStart(" + q(job.id) + "," + q(job.output.getName()) + ")");

        final List<String> full = new ArrayList<>();
        for (String a : job.args) {
            if ("@INPUT@".equals(a)) full.add(job.input.getAbsolutePath());
            else if ("@OUTPUT@".equals(a)) full.add(job.output.getAbsolutePath());
            else full.add(a);
        }

        try {
            FFmpegKit.executeWithArgumentsAsync(full.toArray(new String[0]),
                    session -> {
                        boolean ok = false;
                        try {
                            ok = ReturnCode.isSuccess(session.getReturnCode())
                                    && job.output.exists() && job.output.length() > 0 && !cancelled;
                        } catch (Exception ignored) {}
                        if (ok) {
                            callJs("window.onJobDone(" + q(job.id) + "," + q(job.output.getName())
                                    + "," + job.output.length() + "," + q(humanSize(job.output.length())) + ")");
                        } else {
                            String msg = cancelled ? "已取消" : lastError();
                            callJs("window.onJobError(" + q(job.id) + "," + q(msg) + ")");
                            if (job.output.exists() && job.output.length() == 0) {
                                try { job.output.delete(); } catch (Exception ignored) {}
                            }
                        }
                        runNext();
                    },
                    log -> {
                        try {
                            synchronized (recentLogs) {
                                recentLogs.add(String.valueOf(log));
                                if (recentLogs.size() > 25) recentLogs.remove(0);
                            }
                        } catch (Exception ignored) {}
                    },
                    statistics -> {
                        long now = System.currentTimeMillis();
                        if (now - lastProgressAt < 180) return;
                        lastProgressAt = now;
                        final double sec = statistics.getTime() / 1000.0;
                        final double speed = statistics.getSpeed();
                        callJs("window.onJobProgress(" + q(job.id) + "," + sec + "," + speed + ")");
                    });
        } catch (Exception e) {
            callJs("window.onJobError(" + q(job.id) + "," + q(e.getMessage()) + ")");
            runNext();
        }
    }

    private String lastError() {
        synchronized (recentLogs) {
            StringBuilder sb = new StringBuilder();
            int from = Math.max(0, recentLogs.size() - 4);
            for (int i = from; i < recentLogs.size(); i++) sb.append(recentLogs.get(i)).append(' ');
            String s = sb.toString().trim();
            return s.isEmpty() ? "转换失败（可能是格式或编码器不受支持）" : s.substring(0, Math.min(400, s.length()));
        }
    }

    // ------------------------------------------------------------ 文件导入
    private void importUris(final List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        callJs("window.onImportStart(" + uris.size() + ")");
        new Thread(() -> {
            JSONArray arr = new JSONArray();
            for (Uri u : uris) {
                try { arr.put(importOne(u)); }
                catch (Exception e) {
                    try {
                        JSONObject err = new JSONObject();
                        err.put("error", e.getMessage() == null ? "导入失败" : e.getMessage());
                        arr.put(err);
                    } catch (Exception ignored) {}
                }
            }
            callJs("window.onFilesPicked(" + arr.toString() + ")");
        }, "ff-import").start();
    }

    private JSONObject importOne(Uri uri) throws Exception {
        String name = safeName(queryDisplayName(uri));
        String id = UUID.randomUUID().toString().substring(0, 12);
        File dir = new File(getFilesDir(), "inbox");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建导入目录");
        File dest = new File(dir, id + "_" + name);

        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(dest)) {
            if (in == null) throw new Exception("无法读取所选文件");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }

        JSONObject meta = probe(dest, name);
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("size", dest.length());
        o.put("sizeText", humanSize(dest.length()));
        o.put("meta", meta);
        o.put("recommend", recommend(ext(name)));
        return o;
    }

    private String queryDisplayName(Uri uri) {
        String name = null;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Exception ignored) {}
        finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
        if (name == null || name.trim().isEmpty()) {
            String seg = uri.getLastPathSegment();
            name = (seg == null || !seg.contains(".")) ? ("media_" + System.currentTimeMillis() + ".mp4") : seg;
        }
        return name;
    }

    /** 用 Android 系统 API 探测，零第三方依赖 */
    private JSONObject probe(File f, String name) {
        JSONObject m = new JSONObject();
        String e = ext(name).toLowerCase(Locale.ROOT);
        String kind = VIDEO_EXT.contains(e) ? "video" : AUDIO_EXT.contains(e) ? "audio"
                : IMAGE_EXT.contains(e) ? "image" : "unknown";
        try {
            m.put("kind", kind);
            m.put("size", f.length());
            m.put("duration", 0);
            m.put("format", e);
        } catch (Exception ignored) {}

        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            String dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (dur != null && !"null".equals(dur)) {
                try { m.put("duration", Double.parseDouble(dur) / 1000.0); } catch (Exception ignored) {}
            }
            String w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String mime = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
            if (w != null && h != null && !"null".equals(w) && !"null".equals(h)) {
                JSONObject v = new JSONObject();
                v.put("width", Integer.parseInt(w));
                v.put("height", Integer.parseInt(h));
                v.put("codec", mime != null && mime.contains("/") ? mime.split("/")[1].toUpperCase(Locale.ROOT) : e.toUpperCase(Locale.ROOT));
                m.put("video", v);
                m.put("kind", "video");
            } else if (dur != null && !"null".equals(dur) && !"image".equals(kind)) {
                JSONObject a = new JSONObject();
                a.put("codec", mime != null && mime.contains("/") ? mime.split("/")[1].toUpperCase(Locale.ROOT) : e.toUpperCase(Locale.ROOT));
                m.put("audio", a);
                m.put("kind", "audio");
            }
        } catch (Exception ignored) {
            if ("image".equals(kind)) {
                try {
                    BitmapFactory.Options op = new BitmapFactory.Options();
                    op.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(f.getAbsolutePath(), op);
                    if (op.outWidth > 0) {
                        JSONObject v = new JSONObject();
                        v.put("width", op.outWidth);
                        v.put("height", op.outHeight);
                        v.put("codec", e.toUpperCase(Locale.ROOT));
                        m.put("video", v);
                    }
                } catch (Exception ignored2) {}
            }
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
        return m;
    }

    // ------------------------------------------------------------ 工具
    private File outDir() {
        File base = getExternalFilesDir(null);
        if (base == null) base = getFilesDir();
        File d = new File(base, "outputs");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private File findInput(String id) {
        File dir = new File(getFilesDir(), "inbox");
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) if (f.getName().startsWith(id + "_")) return f;
        return null;
    }

    private File uniqueFile(String name) {
        File dir = outDir();
        String n = safeName(name);
        int dot = n.lastIndexOf('.');
        String base = dot > 0 ? n.substring(0, dot) : n;
        String ex = dot > 0 ? n.substring(dot) : "";
        File f = new File(dir, n);
        int i = 1;
        while (f.exists()) f = new File(dir, base + "_" + (i++) + ex);
        return f;
    }

    private static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 && i < name.length() - 1 ? name.substring(i + 1) : "";
    }

    private static String safeName(String n) {
        if (n == null) return "file";
        String s = n.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        s = s.replaceAll("[\\\\/:*?\"<>|'\\x00-\\x1f]", "_").trim();
        if (s.length() > 120) {
            int dot = s.lastIndexOf('.');
            String tail = dot > 0 ? s.substring(dot) : "";
            s = s.substring(0, 116) + tail;
        }
        return s.isEmpty() ? "file" : s;
    }

    private static String recommend(String e) {
        e = e.toLowerCase(Locale.ROOT);
        if ("webm".equals(e) || "mkv".equals(e) || "avi".equals(e) || "mov".equals(e)
                || "flv".equals(e) || "wmv".equals(e) || "gif".equals(e)) return "mp4";
        if ("m4a".equals(e) || "wav".equals(e) || "flac".equals(e) || "aac".equals(e)) return "mp3";
        if ("webp".equals(e) || "tiff".equals(e) || "bmp".equals(e) || "tga".equals(e) || "heic".equals(e)) return "png";
        return "mp4";
    }

    private static String mimeFor(String name) {
        String e = ext(name).toLowerCase(Locale.ROOT);
        if (VIDEO_EXT.contains(e)) return "video/*";
        if (AUDIO_EXT.contains(e)) return "audio/*";
        if (IMAGE_EXT.contains(e)) return "image/*";
        return "application/octet-stream";
    }

    private static String humanSize(long b) {
        String[] u = {"B", "KB", "MB", "GB"};
        int i = 0; double n = b;
        while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; }
        return (i == 0 ? String.valueOf((long) n) : String.format(Locale.ROOT, "%.1f", n)) + " " + u[i];
    }

    private static String q(String s) { return JSONObject.quote(s == null ? "" : s); }

    private void callJs(String script) {
        runOnUiThread(() -> {
            try { if (web != null) web.evaluateJavascript(script, null); }
            catch (Exception ignored) {}
        });
    }

    private void toast(String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
    }

    // ------------------------------------------------------------ 结果回调
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;

        if (requestCode == REQ_PICK) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            importUris(uris);
        } else if (requestCode == REQ_EXPORT && pendingExportName != null) {
            final String name = pendingExportName;
            pendingExportName = null;
            final Uri target = data.getData();
            new Thread(() -> {
                boolean ok = false;
                String msg = "";
                try (InputStream in = new java.io.FileInputStream(new File(outDir(), name));
                     OutputStream out = getContentResolver().openOutputStream(target)) {
                    if (out == null) throw new Exception("无法写入目标位置");
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.flush();
                    ok = true;
                } catch (Exception e) {
                    msg = e.getMessage() == null ? "保存失败" : e.getMessage();
                }
                final boolean success = ok;
                final String text = ok ? "已保存到手机" : msg;
                callJs("window.onExportDone(" + success + "," + q(name) + "," + q(text) + ")");
                toast(text);
            }, "ff-export").start();
        }
    }
}
