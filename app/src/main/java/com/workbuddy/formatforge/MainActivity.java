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

        getWindow().setStatusBarColor(0xFFFBF7F2);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getWindow().setNavigationBarColor(0xFFFBF7F2);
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
            if (running) return;   // 正在转换时删除输入会让后续任务读取失败
            File f = findInput(id);
            if (f != null) try { f.delete(); } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void clearOutputs() {
            if (running) return;   // 正在转换时清空会删掉正在写入的结果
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

        if (job.input == null || !job.input.exists() || job.input.length() == 0) {
            callJs("window.onJobError(" + q(job.id) + ","
                    + q("读取到 0 字节或源文件已丢失，请重新添加文件") + ")");
            runNext();
            return;
        }

        final List<String> full = new ArrayList<>();
        for (String a : job.args) {
            if ("@INPUT@".equals(a)) full.add(job.input.getAbsolutePath());
            else if ("@OUTPUT@".equals(a)) full.add(job.output.getAbsolutePath());
            else full.add(a);
        }

        // 回传完整命令与输入信息，失败时用户可直接看到诊断依据
        StringBuilder cmd = new StringBuilder("ffmpeg");
        for (String p : full) {
            cmd.append(' ');
            if (p.indexOf(' ') >= 0) cmd.append('"').append(p).append('"');
            else cmd.append(p);
        }
        callJs("window.onJobCommand(" + q(job.id) + "," + q(cmd.toString()) + ")");
        callJs("window.onJobInput(" + q(job.id) + "," + job.input.length() + ","
                + q(job.input.getName()) + ")");

        try {
            FFmpegKit.executeWithArgumentsAsync(full.toArray(new String[0]),
                    session -> {
                        boolean ok = false;
                        String rcText = "unknown";
                        try {
                            rcText = String.valueOf(session.getReturnCode());
                            ok = ReturnCode.isSuccess(session.getReturnCode())
                                    && job.output.exists() && job.output.length() > 0 && !cancelled;
                        } catch (Exception ignored) {}
                        if (ok) {
                            callJs("window.onJobDone(" + q(job.id) + "," + q(job.output.getName())
                                    + "," + job.output.length() + "," + q(humanSize(job.output.length())) + ")");
                        } else {
                            String msg = cancelled ? "已取消" : lastError(rcText);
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
                                if (recentLogs.size() > 200) recentLogs.remove(0);
                            }
                        } catch (Exception ignored) {}
                    },
                    statistics -> {
                        long now = System.currentTimeMillis();
                        if (now - lastProgressAt < 180) return;
                        lastProgressAt = now;
                        double t = statistics.getTime() / 1000.0;
                        double speed = statistics.getSpeed();
                        if (!Double.isFinite(t)) t = 0;
                        if (!Double.isFinite(speed) || speed < 0) speed = 0;
                        final double sec = t;
                        final double spd = speed;
                        callJs("window.onJobProgress(" + q(job.id) + "," + sec + "," + spd + ")");
                    });
        } catch (Exception e) {
            callJs("window.onJobError(" + q(job.id) + "," + q(e.getMessage()) + ")");
            runNext();
        }
    }

    /** 把 ffmpeg-kit 的 Log{...} 对象转成可读文本，并补上中文诊断 */
    private String lastError(String rcText) {
        synchronized (recentLogs) {
            List<String> picked = new ArrayList<>();
            for (String raw : recentLogs) {
                String m = extractMessage(raw);
                if (m.isEmpty() || picked.contains(m)) continue;
                picked.add(m);
            }
            StringBuilder sb = new StringBuilder();
            int from = Math.max(0, picked.size() - 6);
            for (int i = from; i < picked.size(); i++) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(picked.get(i));
            }
            String core = sb.toString().trim();
            if (core.isEmpty()) core = "FFmpeg 未产生有效输出（返回码 " + rcText + "）";
            String hint = translate(core);
            return hint.isEmpty() ? core : core + "\n" + hint;
        }
    }

    private static String extractMessage(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int i = s.indexOf("message='");
        if (i >= 0) {
            int start = i + "message='".length();
            int end = s.lastIndexOf('\'');
            if (end > start) return s.substring(start, end).trim();
        }
        return s.startsWith("Log{") ? "" : s;
    }

    private static String translate(String core) {
        String s = core.toLowerCase(Locale.ROOT);
        if (s.contains("does not contain any stream") || s.contains("matches no streams"))
            return "诊断：源文件里没有目标格式所需的流（例如把纯音频转成视频、把无音轨的视频提取成 MP3）。";
        if (s.contains("cannot determine format of input stream") || s.contains("error marking filters"))
            return "诊断：输入流到结束都没解出任何帧，多为内嵌封面被当成视频流或源文件损坏。新版已加显式流映射，请重试。";
        if (s.contains("invalid data found") || s.contains("moov atom not found") || s.contains("ebml header"))
            return "诊断：文件头不是可识别的媒体格式，常见于加密格式（ncm / qmc / kgm）、未下载完整或已损坏。";
        if (s.contains("unknown encoder") || s.contains("encoder not found"))
            return "诊断：该编码器在当前构建里不可用，请改用 MP4 / MP3 / PNG。";
        return "";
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

        // 内部文件用纯 ASCII 无空格名，规避路径边界情况；显示名仍保留用户原名
        String ex = ext(name).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (ex.isEmpty()) ex = "bin";
        File dest = new File(dir, "in_" + id + "." + ex);

        long copied = 0;
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(dest)) {
            if (in == null) throw new Exception("无法读取所选文件（可能是权限或云文件未下载）");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); copied += n; }
            out.flush();
        }
        if (copied == 0) {
            try { dest.delete(); } catch (Exception ignored) {}
            throw new Exception("读取到 0 字节：文件可能未下载到本机、无读取权限，或是加密格式");
        }

        String magic = sniff(dest, ex);
        JSONObject meta = probe(dest, name, magic);
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("size", copied);
        o.put("sizeText", humanSize(copied));
        o.put("meta", meta);
        o.put("magic", magic);
        o.put("recommend", recommend(ext(name)));
        String warn = meta.optString("warning", "");
        if (!warn.isEmpty()) o.put("warning", warn);
        return o;
    }

    /** 读文件头识别真实格式，避免「扩展名骗人」和带封面的音频被误判 */
    private static String sniff(File f, String fallback) {
        byte[] b = new byte[16];
        int n = 0;
        try (InputStream in = new java.io.FileInputStream(f)) { n = in.read(b); }
        catch (Exception ignored) {}
        if (n < 4) return "unknown";

        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < Math.min(8, n); i++) hex.append(String.format(Locale.ROOT, "%02X", b[i] & 0xFF));
        String h = hex.toString();
        String head = new String(b, 0, Math.min(n, 12), java.nio.charset.StandardCharsets.ISO_8859_1);

        if (head.startsWith("CTENFDAM") || head.startsWith("QTag")
                || head.startsWith("KGM") || head.startsWith("kgm")) return "encrypted";
        if (head.startsWith("ID3") || h.startsWith("FFFB") || h.startsWith("FFF3") || h.startsWith("FFF2")) return "mp3";
        if (head.startsWith("fLaC")) return "flac";
        if (head.startsWith("RIFF") && n > 11 && "WAVE".equals(head.substring(8, 12))) return "wav";
        if (head.startsWith("RIFF") && n > 11 && "AVI ".equals(head.substring(8, 12))) return "avi";
        if (head.startsWith("OggS")) return "ogg";
        if (n > 8 && "ftyp".equals(head.substring(4, 8))) return "mp4";
        if (h.startsWith("1A45DFA3")) return "webm";
        if (h.startsWith("89504E47")) return "png";
        if (h.startsWith("FFD8FF")) return "jpeg";
        if (head.startsWith("GIF8")) return "gif";
        if (head.startsWith("BM")) return "bmp";
        if (h.startsWith("49492A00") || h.startsWith("4D4D002A")) return "tiff";
        if (h.startsWith("3026B275")) return "asf";
        if (n > 11 && "WEBP".equals(head.substring(8, 12))) return "webp";
        // 无明确 magic（如 WMA/AIFF 变体）时退回扩展名
        return fallback == null || fallback.isEmpty() ? "unknown" : fallback;
    }

    private static String kindOfExt(String e) {
        if (VIDEO_EXT.contains(e)) return "video";
        if (AUDIO_EXT.contains(e)) return "audio";
        if (IMAGE_EXT.contains(e)) return "image";
        return "unknown";
    }

    private static String kindOfMagic(String magic) {
        if (magic == null) return "unknown";
        switch (magic) {
            case "mp3": case "flac": case "wav": case "ogg": case "wma":
            case "m4a": case "aac": case "aiff": case "amr": case "opus":
                return "audio";
            case "png": case "jpeg": case "jpg": case "gif": case "bmp":
            case "tiff": case "tif": case "webp": case "tga": case "ppm":
                return "image";
            case "webm": case "mkv": case "avi": case "asf": case "wmv":
            case "mpg": case "mpeg": case "ts": case "flv": case "mov":
                return "video";
            case "encrypted":
                return "unknown";
            default:
                return "unknown";   // mp4 容器可能是纯音频也可能是视频，交给扩展名/MMR
        }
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

    /** 以「扩展名 + 文件头」判定类型；MMR 只补充时长/分辨率，不再改变 kind。
     *  旧版会把带内嵌封面的 MP3 误判成 video，导致命令走错分支。 */
    private JSONObject probe(File f, String name, String magic) {
        JSONObject m = new JSONObject();
        String e = ext(name).toLowerCase(Locale.ROOT);
        String kind = kindOfExt(e);
        String mk = kindOfMagic(magic);
        if (!"unknown".equals(mk)) kind = mk;

        boolean encrypted = "encrypted".equals(magic);
        boolean unrecognized = "unknown".equals(magic) && "unknown".equals(kindOfExt(e));

        try {
            m.put("kind", kind);
            m.put("size", f.length());
            m.put("duration", 0);
            m.put("format", encrypted ? magic : (e.isEmpty() ? magic : e));
            if (encrypted) {
                m.put("blocked", true);
                m.put("warning", "这是加密/专有音乐格式（ncm / qmc / kgm 等），FFmpeg 无法解码，请先在对应 App 里导出为 MP3 或 FLAC");
            } else if (unrecognized) {
                m.put("warning", "文件头无法识别为常见媒体格式，可能未下载完整或已损坏");
            }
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
            String codec = mime != null && mime.contains("/")
                    ? mime.split("/")[1].toUpperCase(Locale.ROOT)
                    : (e.isEmpty() ? String.valueOf(magic).toUpperCase(Locale.ROOT) : e.toUpperCase(Locale.ROOT));
            if (w != null && h != null && !"null".equals(w) && !"null".equals(h) && !"audio".equals(kind)) {
                try {
                    JSONObject v = new JSONObject();
                    v.put("width", Integer.parseInt(w));
                    v.put("height", Integer.parseInt(h));
                    v.put("codec", codec);
                    m.put("video", v);
                } catch (Exception ignored) {}
            }
            boolean audioMime = mime != null && mime.toLowerCase(Locale.ROOT).startsWith("audio/");
            if ("audio".equals(kind) || audioMime) {
                try {
                    JSONObject a = new JSONObject();
                    a.put("codec", codec);
                    m.put("audio", a);
                } catch (Exception ignored) {}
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
        if (fs != null) for (File f : fs)
            if (f.getName().startsWith("in_" + id + ".") || f.getName().startsWith(id + "_")) return f;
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
            if (tail.length() > 20) tail = tail.substring(0, 20);
            s = s.substring(0, Math.max(0, 120 - tail.length())) + tail;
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
        if (requestCode == REQ_EXPORT && resultCode != RESULT_OK) {
            pendingExportName = null;   // 用户取消保存时不要留下悬挂状态
            return;
        }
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
