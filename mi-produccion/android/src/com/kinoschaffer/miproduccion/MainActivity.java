package com.kinoschaffer.miproduccion;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.Address;
import android.location.Geocoder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {
    /** Fixed origin: IndexedDB data lives under it, so it must never change between versions. */
    static final String HOST = "appassets.androidplatform.net";
    static final String START_URL = "https://" + HOST + "/index.html";
    static final String BRIDGE_PATH = "/__android_bridge.js";

    private static final int REQ_PERMS = 1;
    private static final int REQ_FILE = 2;
    private static final int REQ_PERMS_GEO = 3;
    private static final int REQ_PERMS_CAM = 4;
    private static final int REQ_PERMS_STORAGE = 5;

    private WebView web;
    private FrameLayout root;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;
    private File cameraFile;

    private String pendingGeoOrigin;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private PermissionRequest pendingMediaRequest;
    private Runnable pendingAfterCameraPerm;
    private Runnable pendingAfterStorage;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor(BuildConfigColors.BAR));
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        setupInsets();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "AndroidApp");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        web.setDownloadListener((url, ua, contentDisposition, mime, len) -> {
            String name = guessName(contentDisposition, url, mime);
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                web.evaluateJavascript("window.__androidSave&&window.__androidSave(" + jsStr(url) + "," + jsStr(name) + ")", null);
            } else {
                openExternal(Uri.parse(url));
            }
        });

        if (Build.VERSION.SDK_INT >= 24) {
            ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient() {
                @Override
                public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                    return serveLocal(request.getUrl());
                }
            });
        }

        requestStartupPermissions();
        cleanTemp();

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(START_URL);
    }

    /** Borra fotos y descargas temporales de más de un día (ya quedaron guardadas en la app). */
    private void cleanTemp() {
        long limit = System.currentTimeMillis() - 24L * 3600 * 1000;
        for (File d : new File[]{PhotoProvider.dir(this), new File(getCacheDir(), "downloads")}) {
            File[] fs = d.listFiles();
            if (fs == null) continue;
            for (File f : fs) if (f.lastModified() < limit) f.delete();
        }
    }

    // ---------- window insets (Android 15 draws edge to edge) ----------
    private void setupInsets() {
        getWindow().setStatusBarColor(Color.parseColor(BuildConfigColors.BAR));
        getWindow().setNavigationBarColor(Color.parseColor(BuildConfigColors.BAR));
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            if (getWindow().getInsetsController() != null) {
                int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                getWindow().getInsetsController().setSystemBarsAppearance(BuildConfigColors.LIGHT_BARS ? light : 0, light);
            }
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            });
        }
    }

    // ---------- serving the bundled web app ----------
    WebResourceResponse serveLocal(Uri uri) {
        if (uri == null || !HOST.equals(uri.getHost())) return null;
        String path = uri.getPath();
        if (path == null || path.equals("/") || path.isEmpty()) path = "/index.html";
        try {
            if (path.equals(BRIDGE_PATH)) {
                return response("application/javascript", new ByteArrayInputStream(readAsset("android_bridge.js")));
            }
            String rel = "www" + URLDecoder.decode(path, "UTF-8");
            if (rel.contains("..")) return notFound();
            String mime = mimeFor(rel);
            if (rel.endsWith(".html")) {
                String html = new String(readAsset(rel), "UTF-8");
                String tag = "<script src=\"" + BRIDGE_PATH + "\"></script>";
                int head = html.toLowerCase().indexOf("<head");
                if (head >= 0) {
                    int end = html.indexOf('>', head);
                    html = html.substring(0, end + 1) + tag + html.substring(end + 1);
                } else {
                    html = tag + html;
                }
                return response(mime, new ByteArrayInputStream(html.getBytes("UTF-8")));
            }
            return response(mime, getAssets().open(rel));
        } catch (IOException e) {
            return notFound();
        }
    }

    private WebResourceResponse response(String mime, InputStream in) {
        String enc = mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") ? "UTF-8" : null;
        WebResourceResponse r = new WebResourceResponse(mime, enc, in);
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-cache");
        h.put("Access-Control-Allow-Origin", "*");
        r.setResponseHeaders(h);
        return r;
    }

    private WebResourceResponse notFound() {
        WebResourceResponse r = new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
        r.setStatusCodeAndReasonPhrase(404, "Not Found");
        return r;
    }

    private byte[] readAsset(String name) throws IOException {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toByteArray();
        }
    }

    static String mimeFor(String p) {
        String l = p.toLowerCase();
        if (l.endsWith(".html") || l.endsWith(".htm")) return "text/html";
        if (l.endsWith(".js") || l.endsWith(".mjs")) return "application/javascript";
        if (l.endsWith(".css")) return "text/css";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".webmanifest")) return "application/manifest+json";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".ico")) return "image/x-icon";
        if (l.endsWith(".woff2")) return "font/woff2";
        if (l.endsWith(".woff")) return "font/woff";
        if (l.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    private class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            return serveLocal(request.getUrl());
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            if (HOST.equals(u.getHost())) return false;
            openExternal(u);
            return true;
        }
    }

    // ---------- links to WhatsApp, Google Maps, etc. ----------
    void openExternal(Uri u) {
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase();
        try {
            if (scheme.equals("intent")) {
                Intent i = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME);
                i.addCategory(Intent.CATEGORY_BROWSABLE);
                i.setComponent(null);
                i.setSelector(null);
                try {
                    startActivity(i);
                } catch (ActivityNotFoundException e) {
                    String fb = i.getStringExtra("browser_fallback_url");
                    if (fb != null) openExternal(Uri.parse(fb));
                }
                return;
            }
            Intent i = new Intent(Intent.ACTION_VIEW, u);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            String pkg = null;
            if (host.equals("wa.me") || host.endsWith("whatsapp.com") || scheme.equals("whatsapp")) {
                pkg = firstInstalled("com.whatsapp", "com.whatsapp.w4b");
            } else if (scheme.equals("geo") || host.equals("maps.google.com") || host.equals("maps.app.goo.gl")
                    || (host.endsWith("google.com") && u.getPath() != null && u.getPath().startsWith("/maps"))) {
                pkg = firstInstalled("com.google.android.apps.maps");
            }
            if (pkg != null) {
                Intent p = new Intent(i).setPackage(pkg);
                try {
                    startActivity(p);
                    return;
                } catch (ActivityNotFoundException ignored) { }
            }
            startActivity(i);
        } catch (Exception e) {
            toast("No hay una app para abrir este enlace");
        }
    }

    private String firstInstalled(String... pkgs) {
        PackageManager pm = getPackageManager();
        for (String p : pkgs) {
            try {
                pm.getPackageInfo(p, 0);
                return p;
            } catch (PackageManager.NameNotFoundException ignored) { }
        }
        return null;
    }

    // ---------- chrome client: GPS, camera, file pickers, popups ----------
    private class Chrome extends WebChromeClient {
        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            if (hasLocation()) {
                callback.invoke(origin, true, true);
            } else {
                pendingGeoOrigin = origin;
                pendingGeoCallback = callback;
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_PERMS_GEO);
            }
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            runOnUiThread(() -> {
                boolean wantsCam = false;
                for (String r : request.getResources()) if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsCam = true;
                if (!wantsCam) { request.deny(); return; }
                if (granted(Manifest.permission.CAMERA)) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                } else {
                    pendingMediaRequest = request;
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERMS_CAM);
                }
            });
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            boolean images = false;
            boolean onlyImages = true;
            String[] accept = params.getAcceptTypes();
            boolean any = false;
            if (accept != null) {
                for (String a : accept) {
                    for (String t : a.split(",")) {
                        t = t.trim().toLowerCase();
                        if (t.isEmpty()) continue;
                        any = true;
                        if (t.startsWith("image/") || t.equals(".jpg") || t.equals(".jpeg") || t.equals(".png")) images = true;
                        else onlyImages = false;
                    }
                }
            }
            if (!any) onlyImages = false;
            final boolean wantCamera = images;
            final boolean capture = params.isCaptureEnabled() && images;
            final boolean imgOnly = onlyImages;
            final boolean multiple = params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
            Runnable launch = () -> launchChooser(wantCamera, capture, imgOnly, multiple);
            if (wantCamera && !granted(Manifest.permission.CAMERA)) {
                pendingAfterCameraPerm = launch;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERMS_CAM);
            } else {
                launch.run();
            }
            return true;
        }

        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, android.os.Message resultMsg) {
            // window.open(url) / target=_blank: open the link outside (WhatsApp, Maps, browser).
            WebView tmp = new WebView(MainActivity.this);
            tmp.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                    Uri u = r.getUrl();
                    if (HOST.equals(u.getHost())) web.loadUrl(u.toString());
                    else openExternal(u);
                    v.destroy();
                    return true;
                }
            });
            WebView.WebViewTransport t = (WebView.WebViewTransport) resultMsg.obj;
            t.setWebView(tmp);
            resultMsg.sendToTarget();
            return true;
        }
    }

    private void launchChooser(boolean wantCamera, boolean capture, boolean imgOnly, boolean multiple) {
        Intent camera = null;
        cameraUri = null;
        cameraFile = null;
        if (wantCamera && granted(Manifest.permission.CAMERA)) {
            cameraFile = new File(PhotoProvider.dir(this), "foto_" + System.currentTimeMillis() + ".jpg");
            cameraUri = Uri.parse("content://" + PhotoProvider.AUTH + "/" + cameraFile.getName());
            camera = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            camera.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
            camera.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            camera.setClipData(ClipData.newRawUri("", cameraUri));
        }
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType(imgOnly ? "image/*" : "*/*");
        if (multiple) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);

        Intent toLaunch;
        if (capture && camera != null) {
            toLaunch = camera;
        } else if (camera != null) {
            toLaunch = Intent.createChooser(pick, "Elegí una foto");
            toLaunch.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{camera});
        } else {
            toLaunch = Intent.createChooser(pick, "Elegí un archivo");
        }
        try {
            startActivityForResult(toLaunch, REQ_FILE);
        } catch (ActivityNotFoundException e) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = null;
            toast("No se encontró una app de cámara o archivos");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_FILE) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (fileCallback == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK) {
            ArrayList<Uri> list = new ArrayList<>();
            if (data != null && data.getClipData() != null) {
                ClipData cd = data.getClipData();
                for (int i = 0; i < cd.getItemCount(); i++) {
                    Uri u = cd.getItemAt(i).getUri();
                    if (u != null && !u.equals(cameraUri)) list.add(u);
                }
            }
            if (list.isEmpty() && data != null && data.getData() != null) list.add(data.getData());
            if (list.isEmpty() && cameraFile != null && cameraFile.exists() && cameraFile.length() > 0) list.add(cameraUri);
            if (!list.isEmpty()) result = list.toArray(new Uri[0]);
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    // ---------- permissions ----------
    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasLocation() {
        return granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION);
    }

    private void requestStartupPermissions() {
        ArrayList<String> need = new ArrayList<>();
        if (!granted(Manifest.permission.CAMERA)) need.add(Manifest.permission.CAMERA);
        if (!hasLocation()) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_PERMS_GEO && pendingGeoCallback != null) {
            boolean ok = hasLocation();
            pendingGeoCallback.invoke(pendingGeoOrigin, ok, ok);
            if (!ok) toast("Sin permiso de ubicación: las fotos no tendrán coordenadas");
            pendingGeoCallback = null;
        }
        if (requestCode == REQ_PERMS_CAM) {
            boolean ok = granted(Manifest.permission.CAMERA);
            if (pendingMediaRequest != null) {
                if (ok) pendingMediaRequest.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                else pendingMediaRequest.deny();
                pendingMediaRequest = null;
            }
            if (pendingAfterCameraPerm != null) {
                Runnable r = pendingAfterCameraPerm;
                pendingAfterCameraPerm = null;
                r.run();
            }
            if (!ok) toast("Sin permiso de cámara: podés elegir fotos de la galería");
        }
        if (requestCode == REQ_PERMS_STORAGE && pendingAfterStorage != null) {
            Runnable r = pendingAfterStorage;
            pendingAfterStorage = null;
            r.run();
        }
    }

    // ---------- JavaScript bridge: save files, print, share, copy ----------
    private final Map<String, File> pendingFiles = new HashMap<>();

    private class Bridge {
        @JavascriptInterface
        public String beginFile(String name) {
            try {
                File d = new File(getCacheDir(), "downloads");
                d.mkdirs();
                File f = File.createTempFile("dl", ".part", d);
                String id = f.getName();
                synchronized (pendingFiles) { pendingFiles.put(id, f); }
                return id;
            } catch (IOException e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean appendChunk(String id, String b64) {
            File f;
            synchronized (pendingFiles) { f = pendingFiles.get(id); }
            if (f == null) return false;
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(Base64.decode(b64, Base64.DEFAULT));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void endFile(String id, String name, String mime) {
            File f;
            synchronized (pendingFiles) { f = pendingFiles.remove(id); }
            if (f == null) return;
            runOnUiThread(() -> saveToDownloads(f, sanitize(name), mime == null || mime.isEmpty() ? "application/octet-stream" : mime));
        }

        @JavascriptInterface
        public void print(String title) {
            runOnUiThread(() -> doPrint(title));
        }

        @JavascriptInterface
        public void shareText(String title, String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                if (title != null && !title.isEmpty()) i.putExtra(Intent.EXTRA_SUBJECT, title);
                startActivity(Intent.createChooser(i, "Compartir"));
            });
        }

        @JavascriptInterface
        public void copy(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("Mi Producción", text));
                if (Build.VERSION.SDK_INT < 33) toast("Copiado");
            });
        }

        @JavascriptInterface
        public void openUrl(String url) {
            runOnUiThread(() -> openExternal(Uri.parse(url)));
        }

        /** Calle y altura con el geocodificador de Android; responde a window.__geoResult(id, texto). */
        @JavascriptInterface
        public void geocode(final String id, final double lat, final double lng) {
            new Thread(() -> {
                String r = "";
                try {
                    if (Geocoder.isPresent()) {
                        List<Address> l = new Geocoder(MainActivity.this, Locale.getDefault()).getFromLocation(lat, lng, 1);
                        if (l != null && !l.isEmpty()) {
                            Address a = l.get(0);
                            String calle = a.getThoroughfare();
                            String loc = a.getLocality() != null ? a.getLocality()
                                    : a.getSubLocality() != null ? a.getSubLocality() : a.getSubAdminArea();
                            if (calle != null) {
                                r = calle + (a.getSubThoroughfare() != null ? " " + a.getSubThoroughfare() : "")
                                        + (loc != null ? ", " + loc : "");
                            } else if (a.getAddressLine(0) != null) {
                                String[] parts = a.getAddressLine(0).split(",");
                                r = parts.length > 2 ? (parts[0] + "," + parts[1]).trim() : a.getAddressLine(0);
                            }
                        }
                    }
                } catch (Exception ignored) { }
                final String js = "window.__geoResult&&window.__geoResult(" + jsStr(id) + "," + jsStr(r) + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            }).start();
        }

        @JavascriptInterface
        public void toast(String msg) {
            runOnUiThread(() -> MainActivity.this.toast(msg));
        }
    }

    void doPrint(String title) {
        PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
        String job = (title == null || title.isEmpty()) ? "Mi Producción" : title;
        PrintAttributes attrs = new PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                .build();
        pm.print(job, web.createPrintDocumentAdapter(job), attrs);
    }

    private void saveToDownloads(File src, String name, String mime) {
        if (Build.VERSION.SDK_INT < 29 && !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            pendingAfterStorage = () -> saveToDownloads(src, name, mime);
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERMS_STORAGE);
            return;
        }
        Uri saved = null;
        String finalName = name;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                v.put(MediaStore.Downloads.MIME_TYPE, mime);
                v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                saved = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (saved == null) throw new IOException("insert");
                try (OutputStream out = getContentResolver().openOutputStream(saved); InputStream in = new FileInputStream(src)) {
                    copy(in, out);
                }
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                dir.mkdirs();
                File dst = new File(dir, name);
                int n = 1;
                while (dst.exists()) dst = new File(dir, insertSuffix(name, n++));
                finalName = dst.getName();
                try (OutputStream out = new FileOutputStream(dst); InputStream in = new FileInputStream(src)) {
                    copy(in, out);
                }
            }
        } catch (Exception e) {
            toast("No se pudo guardar el archivo: " + e.getMessage());
            src.delete();
            return;
        }
        src.delete();
        final Uri shareUri = saved;
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Archivo guardado")
                .setMessage("Se guardó en Descargas:\n" + finalName)
                .setPositiveButton("OK", null);
        if (shareUri != null) {
            b.setNeutralButton("Compartir", (d, w) -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType(mime);
                i.putExtra(Intent.EXTRA_STREAM, shareUri);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(i, "Compartir"));
            });
            b.setNegativeButton("Abrir", (d, w) -> {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(shareUri, mime);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(i);
                } catch (ActivityNotFoundException e) {
                    toast("No hay una app para abrir este archivo");
                }
            });
        }
        b.show();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static String insertSuffix(String name, int n) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) + " (" + n + ")" + name.substring(dot) : name + " (" + n + ")";
    }

    static String sanitize(String n) {
        if (n == null || n.trim().isEmpty()) n = "archivo";
        n = n.replaceAll("[\\\\/:*?\"<>|\\n\\r]", "_").trim();
        return n.length() > 120 ? n.substring(0, 120) : n;
    }

    static String guessName(String cd, String url, String mime) {
        if (cd != null) {
            int i = cd.toLowerCase().indexOf("filename=");
            if (i >= 0) return sanitize(cd.substring(i + 9).replace("\"", "").split(";")[0]);
        }
        String ext = "";
        if (mime != null) {
            if (mime.contains("json")) ext = ".json";
            else if (mime.contains("pdf")) ext = ".pdf";
            else if (mime.contains("csv")) ext = ".csv";
            else if (mime.startsWith("text/")) ext = ".txt";
        }
        return "archivo" + ext;
    }

    static String jsStr(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'";
    }

    void toast(String m) {
        Toast.makeText(this, m, Toast.LENGTH_LONG).show();
    }

    @Override
    public void onBackPressed() {
        // Primero cierra la cámara o la ventana abierta en la app; si no hay ninguna, sale.
        web.evaluateJavascript("(window.__androidBack&&window.__androidBack())?1:0", v -> {
            if ("1".equals(v)) return;
            if (web.canGoBack()) web.goBack();
            else finish();
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    // No pausamos el WebView al salir a la cámara: así el GPS sigue buscando la ubicación
    // mientras se saca la foto.
}
