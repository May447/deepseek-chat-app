package io.github.may447.chatdemo;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Message;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * chat-demo 的 Android 外壳。
 *
 * <p>APK 内置构建好的静态站点（assets/www），由 {@link AssetServer} 通过
 * http://127.0.0.1:PORT 提供，WebView 只加载这个本地地址；外部链接交给系统浏览器。
 * JS 桥接负责与页面同步状态栏颜色、把 blob 下载写进系统「下载」目录。
 */
public class MainActivity extends Activity {

    private static final String TAG = "ChatDemo";
    private static final String BRIDGE_NAME = "AndroidApp";

    private static final int REQ_RECORD_AUDIO = 21;
    private static final int REQ_PICK_FILE = 22;
    private static final int REQ_WRITE_STORAGE = 23;

    /**
     * 固定的本地服务端口。WebView 的存储按 origin 隔离，而 origin 含端口；
     * 端口一变，上次的会话和 API Key 就都看不见了。
     */
    private static final int LOCAL_PORT = 18610;

    private static final int COLOR_DARK_BACKGROUND = 0xFF111317;
    private static final int COLOR_LIGHT_BACKGROUND = 0xFFFFFFFF;

    /** 页面加载后注入：同步 status bar 颜色，并把 blob: 下载转给原生保存。 */
    private static final String PAGE_SCRIPT = "(function(){"
            + "if(window.__chatDemoAndroid)return;window.__chatDemoAndroid=true;"
            + "var lastBar=null;"
            + "function readBarColor(){try{"
            + "var meta=document.querySelector('meta[name=\"theme-color\"]');"
            + "var color=meta&&meta.content;"
            + "if(!color){var bg=getComputedStyle(document.body).backgroundColor;"
            + "if(bg&&bg!=='rgba(0, 0, 0, 0)'&&bg!=='transparent')color=bg;}"
            + "return color;}catch(e){return null;}}"
            + "function syncBars(){try{var color=readBarColor();"
            + "if(color&&color!==lastBar){lastBar=color;AndroidApp.setBars(color);}}catch(e){}}"
            + "syncBars();setInterval(syncBars,1000);"
            + "window.addEventListener('error',function(event){try{"
            + "AndroidApp.reportError((event.message||'error')+' @ '"
            + "+(event.filename||'')+':'+(event.lineno||0));"
            + "}catch(e){}},false);"
            + "window.addEventListener('unhandledrejection',function(event){try{"
            + "var reason=event.reason;"
            + "var text=(reason&&(reason.stack||reason.message))||String(reason);"
            + "AndroidApp.reportError('promise: '+text);"
            + "}catch(e){}},false);"
            + "window.__chatDemoArchiveSink=(function(){"
            + "var buf=[],bufLen=0,LIMIT=262144;"
            + "function flush(){if(bufLen===0)return;"
            + "var bytes=new Uint8Array(bufLen),offset=0;"
            + "for(var i=0;i<buf.length;i++){bytes.set(buf[i],offset);offset+=buf[i].length;}"
            + "buf=[];bufLen=0;"
            + "var binary='',PIECE=8192;"
            + "for(var j=0;j<bytes.length;j+=PIECE){"
            + "binary+=String.fromCharCode.apply(null,bytes.subarray(j,j+PIECE));}"
            + "AndroidApp.archiveChunk(btoa(binary));}"
            + "return{"
            + "begin:function(){var d=new Date();"
            + "var name='deepseek_data-'+d.getFullYear()+'-'+('0'+(d.getMonth()+1)).slice(-2)"
            + "+'-'+('0'+d.getDate()).slice(-2)+'.zip';"
            + "AndroidApp.archiveBegin(name);},"
            + "push:function(chunk){buf.push(chunk);bufLen+=chunk.length;"
            + "if(bufLen>=LIMIT)flush();},"
            + "end:function(){flush();AndroidApp.archiveEnd();},"
            + "abort:function(){try{AndroidApp.archiveAbort();}catch(e){}}"
            + "};})();"
            + "document.addEventListener('click',function(event){try{"
            + "var node=event.target;"
            + "if(node&&node.nodeType===3)node=node.parentNode;"
            + "var link=node&&node.closest?node.closest('a[download]'):null;"
            + "if(!link)return;"
            + "var href=link.href||'';"
            + "if(!/^(blob:|data:)/i.test(href))return;"
            + "event.preventDefault();event.stopPropagation();"
            + "var name=link.download||'download';"
            + "fetch(href).then(function(response){return response.blob();}).then(function(blob){"
            + "var query='?name='+encodeURIComponent(name)+'&type='+encodeURIComponent(blob.type||'');"
            + "try{AndroidApp.reportInfo('导出已打包：'+blob.size+' 字节，开始保存');}catch(e){}"
            + "return fetch('/__download'+query,{method:'POST',body:blob}).then(function(response){"
            + "if(!response.ok)throw new Error('save failed: '+response.status);"
            + "try{AndroidApp.reportInfo('保存请求完成：HTTP '+response.status);}catch(e){}});}).catch(function(error){"
            + "console.warn('download failed',error);"
            + "try{AndroidApp.reportInfo('保存失败：'+(error&&error.message||error));}catch(e2){}});"
            + "}catch(error){}},true);})();";

    private WebView webView;
    private AssetServer assetServer;
    private DownloadStore downloadStore;
    private ValueCallback<Uri[]> pendingFileCallback;
    private PermissionRequest pendingPermission;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);

        int background = preferredBackgroundColor();
        window.getDecorView().setBackgroundColor(background);

        downloadStore = new DownloadStore(this);
        assetServer = new AssetServer(getAssets(), "www", downloadStore);
        int port;
        try {
            port = assetServer.start(LOCAL_PORT);
        } catch (IOException fixedPortFailure) {
            Log.w(TAG, "固定端口 " + LOCAL_PORT + " 不可用，改用随机端口", fixedPortFailure);
            try {
                port = assetServer.start(0);
                Toast.makeText(this, "本地端口被占用，本次启动的数据与之前不互通",
                        Toast.LENGTH_LONG).show();
            } catch (IOException randomPortFailure) {
                Log.e(TAG, "无法启动内置资源服务", randomPortFailure);
                Toast.makeText(this, "内置资源服务启动失败", Toast.LENGTH_LONG).show();
                finish();
                return;
            }
        }

        // 打开 WebView 远程调试：adb forward 后可在 chrome://inspect 里看页面 console、网络和 JS
        WebView.setWebContentsDebuggingEnabled(true);

        webView = new WebView(this);
        webView.setBackgroundColor(background);
        configureWebView();

        FrameLayout container = new FrameLayout(this);
        container.setBackgroundColor(background);
        container.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(container);

        applySystemBars(background);
        webView.loadUrl("http://127.0.0.1:" + port + "/index.html");
        Log.i(TAG, "本地资源服务端口 " + port);

        // API 26–28 直写公共下载目录需要存储权限；API 29+ 走 MediaStore 不需要
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQ_WRITE_STORAGE);
        }
    }

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        webView.setWebViewClient(new AppWebViewClient());
        webView.setWebChromeClient(new AppWebChromeClient());
        webView.addJavascriptInterface(new Bridge(), BRIDGE_NAME);
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            // blob:/data: 下载由注入脚本经桥接处理；其余链接交给系统浏览器
            if (url == null || url.startsWith("blob:") || url.startsWith("data:")) {
                return;
            }
            openExternal(Uri.parse(url));
        });
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        if (assetServer != null) {
            assetServer.stop();
            assetServer = null;
        }
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK_FILE) {
            ValueCallback<Uri[]> callback = pendingFileCallback;
            pendingFileCallback = null;
            if (callback == null) {
                super.onActivityResult(requestCode, resultCode, data);
                return;
            }
            Uri[] uris = null;
            if (resultCode == RESULT_OK) {
                uris = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            }
            callback.onReceiveValue(uris);
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            PermissionRequest request = pendingPermission;
            pendingPermission = null;
            if (request == null) {
                return;
            }
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                grantAudio(request);
            } else {
                request.deny();
                Toast.makeText(this, "没有麦克风权限，无法语音输入", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (requestCode == REQ_WRITE_STORAGE) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (!granted) {
                Toast.makeText(this, "没有存储权限，导出文件将无法保存", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private int preferredBackgroundColor() {
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        return night ? COLOR_DARK_BACKGROUND : COLOR_LIGHT_BACKGROUND;
    }

    /** 同步状态栏 / 导航栏底色，并按亮度切换图标明暗。 */
    @SuppressWarnings("deprecation")
    private void applySystemBars(int color) {
        Window window = getWindow();
        window.setStatusBarColor(color);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.setNavigationBarColor(color);
        }
        boolean useDarkIcons = isLightColor(color);
        int flags = window.getDecorView().getSystemUiVisibility();
        if (useDarkIcons) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        } else {
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (useDarkIcons) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
        }
        window.getDecorView().setSystemUiVisibility(flags);
    }

    private static boolean isLightColor(int color) {
        double luminance = (0.2126 * Color.red(color) + 0.7152 * Color.green(color)
                + 0.0722 * Color.blue(color)) / 255.0;
        return luminance > 0.6;
    }

    private boolean handleNavigation(Uri uri) {
        if (uri == null) {
            return true;
        }
        String host = uri.getHost();
        if (host != null && (host.equals("127.0.0.1") || host.equals("localhost"))) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            return true;
        }
        if (scheme.equals("http") || scheme.equals("https") || scheme.equals("mailto")
                || scheme.equals("tel") || scheme.equals("sms")) {
            openExternal(uri);
        }
        return true;
    }

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "没有可以打开该链接的应用", Toast.LENGTH_SHORT).show();
        }
    }

    private void injectPageScript(WebView view) {
        view.evaluateJavascript(PAGE_SCRIPT, null);
    }

    private static void grantAudio(PermissionRequest request) {
        List<String> resources = new ArrayList<>();
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) {
                resources.add(resource);
            }
        }
        request.grant(resources.toArray(new String[0]));
    }

    private static Integer parseCssColor(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        try {
            if (value.startsWith("#")) {
                String hex = value.substring(1);
                if (hex.length() == 3) {
                    hex = "" + hex.charAt(0) + hex.charAt(0) + hex.charAt(1) + hex.charAt(1)
                            + hex.charAt(2) + hex.charAt(2);
                }
                if (hex.length() == 6) {
                    return (int) (0xFF000000L | Long.parseLong(hex, 16));
                }
                if (hex.length() == 8) {
                    return (int) Long.parseLong(hex, 16);
                }
                return null;
            }
            if (value.startsWith("rgb")) {
                int open = value.indexOf('(');
                int close = value.indexOf(')');
                if (open < 0 || close <= open) {
                    return null;
                }
                String[] parts = value.substring(open + 1, close).split(",");
                if (parts.length < 3) {
                    return null;
                }
                int red = colorChannel(parts[0]);
                int green = colorChannel(parts[1]);
                int blue = colorChannel(parts[2]);
                int alpha = 255;
                if (parts.length >= 4) {
                    String alphaPart = parts[3].trim();
                    double alphaValue = Double.parseDouble(alphaPart);
                    if (alphaPart.endsWith("%")) {
                        alphaValue = alphaValue / 100.0;
                    }
                    alpha = clamp(((int) Math.round(alphaValue * 255)), 0, 255);
                }
                return Color.argb(alpha, red, green, blue);
            }
        } catch (Exception ignored) {
            // 颜色解析失败时保持现有状态栏
        }
        return null;
    }

    private static int colorChannel(String rawPart) {
        String part = rawPart.trim();
        double value = Double.parseDouble(part);
        if (part.endsWith("%")) {
            value = value * 2.55;
        }
        return clamp(((int) Math.round(value)), 0, 255);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * WebView 的 accept 经常是扩展名列表（如 ".jpg,.png,..."），而 Intent#setType 只认 MIME。
     * 直接塞扩展名会让选择器找不到任何 activity，表现为点了没反应。这里逐项映射成 MIME；
     * 多个 MIME 时使用通配 MIME 类型加 EXTRA_MIME_TYPES（与 Chrome 自带实现的策略一致）。
     */
    private static String applyAcceptTypes(Intent intent, WebChromeClient.FileChooserParams params) {
        String[] acceptTypes = params == null ? null : params.getAcceptTypes();
        if (acceptTypes == null || acceptTypes.length == 0) {
            intent.setType("*/*");
            return "accept=<none> -> type=*/*";
        }
        List<String> mimes = new ArrayList<>();
        boolean anyType = false;
        for (String entry : acceptTypes) {
            if (entry == null) {
                continue;
            }
            for (String token : entry.split(",")) {
                String candidate = token.trim().toLowerCase(Locale.ROOT);
                if (candidate.isEmpty()) {
                    continue;
                }
                if (candidate.equals("*/*")) {
                    anyType = true;
                    continue;
                }
                if (candidate.startsWith(".")) {
                    String mime = MimeTypeMap.getSingleton()
                            .getMimeTypeFromExtension(candidate.substring(1));
                    if (mime != null && !mimes.contains(mime)) {
                        mimes.add(mime);
                    }
                } else if (candidate.contains("/") && !mimes.contains(candidate)) {
                    mimes.add(candidate);
                }
            }
        }

        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < acceptTypes.length; i++) {
            if (i > 0) {
                raw.append('|');
            }
            raw.append(acceptTypes[i]);
        }

        if (anyType || mimes.isEmpty()) {
            intent.setType("*/*");
            return "accept=" + raw + " -> type=*/*";
        }
        if (mimes.size() == 1) {
            intent.setType(mimes.get(0));
            return "accept=" + raw + " -> type=" + mimes.get(0);
        }
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, mimes.toArray(new String[0]));
        return "accept=" + raw + " -> type=*/* with " + mimes.size() + " mime types";
    }

    private final class Bridge {

        private int reportedErrors;

        @JavascriptInterface
        public void setBars(String color) {
            Integer parsed = parseCssColor(color);
            if (parsed == null) {
                return;
            }
            final int value = parsed;
            runOnUiThread(() -> applySystemBars(value));
        }

        /** 页面未捕获异常回传：写日志，并在真机上用 Toast 露出来（没有 adb 也能看见）。 */
        @JavascriptInterface
        public void reportError(final String message) {
            Log.e(TAG, "[page] " + message);
            if (reportedErrors++ >= 5) {
                return;
            }
            final String text = message == null ? "unknown"
                    : (message.length() > 240 ? message.substring(0, 240) : message);
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "页面报错：" + text, Toast.LENGTH_LONG).show());
        }

        /** 导出流程的分段进度，用于判断卡在「页面打包」还是「保存」阶段。 */
        @JavascriptInterface
        public void reportInfo(final String message) {
            Log.i(TAG, "[page] " + message);
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    message == null ? "info" : message, Toast.LENGTH_LONG).show());
        }

        // ===== 流式导出：页面把 ZIP 分块（base64）交过来，这里边收边写 =====

        @JavascriptInterface
        public void archiveBegin(String name) {
            try {
                downloadStore.beginArchive(name, "application/zip");
            } catch (Throwable failure) {
                Log.e(TAG, "archive begin failed", failure);
                throw new RuntimeException("archive begin failed", failure);
            }
        }

        @JavascriptInterface
        public void archiveChunk(String base64) {
            try {
                downloadStore.appendArchiveChunk(Base64.decode(base64, Base64.DEFAULT));
            } catch (Throwable failure) {
                Log.e(TAG, "archive chunk failed", failure);
                downloadStore.abortArchive();
                throw new RuntimeException("archive chunk failed", failure);
            }
        }

        @JavascriptInterface
        public void archiveEnd() {
            try {
                downloadStore.endArchive();
            } catch (Throwable failure) {
                Log.e(TAG, "archive end failed", failure);
                downloadStore.abortArchive();
                throw new RuntimeException("archive end failed", failure);
            }
        }

        @JavascriptInterface
        public void archiveAbort() {
            downloadStore.abortArchive();
        }
    }

    private final class AppWebViewClient extends WebViewClient {

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return handleNavigation(request.getUrl());
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            injectPageScript(view);
        }
    }

    private final class AppWebChromeClient extends WebChromeClient {

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            if (pendingFileCallback != null) {
                pendingFileCallback.onReceiveValue(null);
            }
            pendingFileCallback = callback;

            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            String acceptSummary = applyAcceptTypes(intent, params);
            if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            Log.i(TAG, "file chooser: " + acceptSummary);
            try {
                startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_PICK_FILE);
                return true;
            } catch (ActivityNotFoundException e) {
                Log.e(TAG, "file chooser unavailable", e);
                pendingFileCallback = null;
                callback.onReceiveValue(null);
                Toast.makeText(MainActivity.this, "没有可以打开文件选择器的应用",
                        Toast.LENGTH_SHORT).show();
                return false;
            }
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            boolean wantsAudio = false;
            for (String resource : request.getResources()) {
                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) {
                    wantsAudio = true;
                }
            }
            if (!wantsAudio) {
                request.deny();
                return;
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                grantAudio(request);
                return;
            }
            if (pendingPermission != null) {
                pendingPermission.deny();
            }
            pendingPermission = request;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
        }

        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                                      Message resultMsg) {
            WebView popup = new WebView(MainActivity.this);
            popup.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView ignored, WebResourceRequest request) {
                    openExternal(request.getUrl());
                    return true;
                }
            });
            WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
            transport.setWebView(popup);
            resultMsg.sendToTarget();
            return true;
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage message) {
            Log.d(TAG, "[js] " + message.message() + " ("
                    + message.sourceId() + ":" + message.lineNumber() + ")");
            return true;
        }
    }
}
