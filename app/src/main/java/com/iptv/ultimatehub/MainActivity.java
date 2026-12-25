package com.iptv.ultimatehub;

import android.annotation.SuppressLint;
import android.Manifest;
import android.content.pm.PackageManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import androidx.core.content.FileProvider;
import android.os.Message;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.ContentValues;
import android.provider.MediaStore;
import java.io.OutputStream;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.Gravity;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.cast.CastPlayer;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.ui.PlayerView;
import androidx.mediarouter.app.MediaRouteChooserDialog;
import androidx.mediarouter.media.MediaRouteSelector;
import com.google.android.gms.cast.CastMediaControlIntent;
import com.google.android.gms.cast.framework.CastContext;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public class MainActivity extends AppCompatActivity {

    private static final String APP_ASSET_URL = "file:///android_asset/index.html";
    private static final int REMOTE_PORT = 8765;

    private static final Pattern STREAM_PATTERN = Pattern.compile(
            "\\.(m3u8|mpd|mp4|mkv|webm|mov)(\\?|$)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SEGMENT_IGNORE_PATTERN = Pattern.compile(
            "\\.(ts|m4s|key|vtt|srt|jpg|jpeg|png|webp|css|js|woff2?)(\\?|$)",
            Pattern.CASE_INSENSITIVE
    );

    private WebView webView;
    private FrameLayout appBrowserLayer;
    private WebView appBrowserWeb;
    private PlayerView nativePlayerView;
    private ExoPlayer exoPlayer;
    private CastPlayer castPlayer;
    private CastContext castContext;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> caughtUrls = Collections.synchronizedSet(new LinkedHashSet<>());
    private long lastBackPressMs = 0L;
    private boolean nativeActive = false;
    private TextView nativeCloseBtn;
    private TextView nativeMenuBtn;
    private boolean isTvDevice = false;

    // ── WebView chrome plumbing (file pickers / fullscreen / popups / permissions)
    private static final int REQ_FILE_CHOOSER = 4242;
    private static final int REQ_NOTIF_PERM  = 4243;
    private ValueCallback<Uri[]> filePathCallback;
    private static final int REQ_PROJ   = 4245;
    private static final int REQ_RECORD = 4246;
    private MediaProjectionManager projectionManager;
    private static final String PREFS = "iptv_hub_prefs";
    private static final String PREF_UPDATE_URL = "update_manifest_url";
    private static final String CH_UPDATE = "iptv_updates";
    private static final int NOTIF_UPDATE = 9101;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;


    // Lightweight built-in Wi-Fi Mobile Remote server (no extra dependencies)
    private ServerSocket remoteServerSocket;
    private Thread remoteServerThread;
    private volatile boolean remoteRunning = false;

    private final AudioManager.OnAudioFocusChangeListener audioFocusChangeListener = focusChange -> {
        if (exoPlayer == null) return;
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS
                || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            exoPlayer.setPlayWhenReady(false);
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            exoPlayer.setVolume(0.25f);
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            exoPlayer.setVolume(1.0f);
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        isTvDevice = getPackageManager().hasSystemFeature("android.software.leanback");
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        nativePlayerView = findViewById(R.id.nativePlayerView);
        webView = findViewById(R.id.hubWebView);

        // Modern lifecycle-aware Back handling (Android 13/14/15 ready)
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                handleSmartBack();
            }
        });

        initExoPlayer();
        initWebView();
        if (isTvDevice) {
            startRemoteServer();
        }
        checkForAppUpdateAsync(false);

        askNotificationPermission();
        webView.loadUrl(APP_ASSET_URL);
    }

    // ────────── Internal audio capture (Android 10+) for AI translation ──────────
    private void beginAudioCapture() {
        if (AudioCaptureService.isRunning()) return;
        if (Build.VERSION.SDK_INT < 29) {
            toastMsg("التقاط الصوت الداخلي يحتاج أندرويد 10 أو أحدث");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD);
            return;
        }
        try {
            if (projectionManager == null) {
                projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            }
            if (projectionManager == null) {
                toastMsg("التقاط الصوت غير متاح على هذا الجهاز");
                return;
            }
            startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_PROJ);
        } catch (Throwable t) {
            toastMsg("تعذر بدء التقاط الصوت: " + t.getMessage());
        }
    }

    private void stopAudioCapture() {
        try {
            Intent i = new Intent(this, AudioCaptureService.class);
            i.setAction(AudioCaptureService.ACTION_STOP);
            startService(i);
        } catch (Throwable ignored) { }
    }

    private void toastMsg(String msg) {
        mainHandler.post(() -> {
            try { Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) { }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        if (requestCode == REQ_RECORD) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                beginAudioCapture();
            } else {
                toastMsg("من غير إذن الميكروفون مفيش التقاط صوت");
            }
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    private void askNotificationPermission() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
            }
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode == REQ_PROJ) {
            if (resultCode == RESULT_OK && data != null) {
                try {
                    Intent svc = new Intent(this, AudioCaptureService.class);
                    svc.setAction(AudioCaptureService.ACTION_START);
                    svc.putExtra(AudioCaptureService.EXTRA_CODE, resultCode);
                    svc.putExtra(AudioCaptureService.EXTRA_DATA, data);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
                    else startService(svc);
                } catch (Throwable t) {
                    toastMsg("تعذر تشغيل التقاط الصوت: " + t.getMessage());
                }
            }
            return;
        }
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback != null) {
                Uri[] results = null;
                if (resultCode == RESULT_OK && data != null) {
                    if (data.getClipData() != null) {
                        int count = data.getClipData().getItemCount();
                        results = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            results[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @OptIn(markerClass = UnstableApi.class)
    private void initExoPlayer() {
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                        12000, // min buffer (light RAM on weak TV boxes)
                        35000, // max buffer
                        1200,  // fast start playback
                        2500   // quick recovery after rebuffer
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();

        DefaultTrackSelector trackSelector = new DefaultTrackSelector(this);
        trackSelector.setParameters(trackSelector.buildUponParameters()
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .setAllowAudioMixedMimeTypeAdaptiveness(true));

        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 IPTVUltimateHub/29.21")
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(9000)
                .setReadTimeoutMs(14000);

        exoPlayer = new ExoPlayer.Builder(this)
                .setTrackSelector(trackSelector)
                .setLoadControl(loadControl)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(httpFactory))
                .build();

        nativePlayerView.setPlayer(exoPlayer);
        try {
            castContext = CastContext.getSharedInstance(this);
            castPlayer = new CastPlayer(castContext);
        } catch (Throwable ignored) {
            castPlayer = null;
        }

        exoPlayer.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_READY && nativeActive) {
                    evalJs("if(window.__nativePlayerReady) window.__nativePlayerReady();");
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                hideNativeOverlay();
                String msg = error.getMessage() != null ? error.getMessage() : "codec_or_network";
                String escaped = JSONObject.quote(msg);
                evalJs("if(window.__nativePlayerError) window.__nativePlayerError(" + escaped + ");");
            }
        });
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void initWebView() {
        webView.setBackgroundColor(Color.TRANSPARENT);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new NativePlayerBridge(), "NativePlayer");
        webView.addJavascriptInterface(new AndroidBridge(), "Android");
        webView.addJavascriptInterface(new NativeCastBridge(), "NativeCast");

        // Native audio capture → يبعت مقاطع WAV لواجهة الويب عبر window.__aiChunk
        AudioCaptureService.setSink(b64 -> mainHandler.post(() -> {
            try {
                webView.evaluateJavascript("window.__aiChunk&&window.__aiChunk('" + b64 + "')", null);
            } catch (Throwable ignored) { }
        }));

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(Intent.createChooser(intent, "اختر ملف"), REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }

            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                mainHandler.post(() -> {
                    try {
                        request.grant(request.getResources());
                    } catch (Throwable ignored) {
                        try { request.deny(); } catch (Throwable ignored2) {}
                    }
                });
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (callback != null) callback.invoke(origin, false, false);
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                WebView tmp = new WebView(MainActivity.this);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                        if (req != null && req.getUrl() != null) {
                            openInside(req.getUrl().toString());
                        }
                        return true;
                    }
                });
                if (resultMsg != null && resultMsg.obj instanceof WebView.WebViewTransport) {
                    WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                    transport.setWebView(tmp);
                    resultMsg.sendToTarget();
                    return true;
                }
                return false;
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                ViewGroup root = findViewById(android.R.id.content);
                if (root != null) {
                    root.addView(view, new ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                }
                webView.setVisibility(View.GONE);
                nativePlayerView.setVisibility(View.GONE);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            }

            @Override
            public void onHideCustomView() {
                ViewGroup root = findViewById(android.R.id.content);
                if (customView != null && root != null) {
                    root.removeView(customView);
                }
                customView = null;
                webView.setVisibility(View.VISIBLE);
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
                if (customViewCallback != null) {
                    customViewCallback.onCustomViewHidden();
                    customViewCallback = null;
                }
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage msg) {
                return true;
            }
        });

        // Any download the page triggers with a plain link (not through window.Android.download)
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            if (url == null) return;
            String low = url.toLowerCase(Locale.US);
            if (low.startsWith("blob:") || low.startsWith("data:")) return;
            String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
            startNativeDownload(url, name);
        });
        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) {
                    maybeSniffVideoUrl(request.getUrl().toString());
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) return false;
                String scheme = request.getUrl().getScheme();
                if (scheme == null) return false;
                if (scheme.equalsIgnoreCase("http")
                        || scheme.equalsIgnoreCase("https")
                        || scheme.equalsIgnoreCase("file")) {
                    return false;
                }
                openExternalUrl(request.getUrl().toString());
                return true;
            }
        });
    }

    private boolean requestAudioFocus() {
        if (audioManager == null) return true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (audioFocusRequest == null) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build();
                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(audioFocusChangeListener)
                        .build();
            }
            return audioManager.requestAudioFocus(audioFocusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        return audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
        ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonAudioFocus() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
        } else {
            audioManager.abandonAudioFocus(audioFocusChangeListener);
        }
    }

    private void maybeSniffVideoUrl(String url) {
        if (url == null || !url.startsWith("http")) return;
        if (SEGMENT_IGNORE_PATTERN.matcher(url).find()) return;
        if (!STREAM_PATTERN.matcher(url).find()) return;

        if (caughtUrls.size() > 150) {
            caughtUrls.clear();
        }
        if (caughtUrls.add(url)) {
            String fmt = detectFormat(url);
            String qUrl = JSONObject.quote(url);
            String qFmt = JSONObject.quote(fmt);
            String js = "(function(){"
                    + "try{"
                    + "window.__IDM_CAUGHT=window.__IDM_CAUGHT||[];"
                    + "if(!window.__IDM_CAUGHT.some(function(x){return (x&&x.url)===" + qUrl + ";})){"
                    + "window.__IDM_CAUGHT.unshift({url:" + qUrl + ",fmt:" + qFmt + ",title:document.title||'Stream',src:'webview'});"
                    + "if(window.__IDM_CAUGHT.length>40) window.__IDM_CAUGHT.length=40;"
                    + "}"
                    + "var _c=document.getElementById('idmFloatCnt');if(_c)_c.textContent=window.__IDM_CAUGHT.length;"
                    + "}catch(e){}"
                    + "})();";
            evalJs(js);
        }
    }

    private String detectFormat(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains(".m3u8")) return "HLS";
        if (lower.contains(".mpd")) return "DASH";
        if (lower.contains(".mkv")) return "MKV";
        if (lower.contains(".webm")) return "WEBM";
        if (lower.contains(".mov")) return "MOV";
        return "MP4";
    }

    private void evalJs(String script) {
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private void closeInside() {
        if (appBrowserLayer != null) appBrowserLayer.setVisibility(View.GONE);
        if (appBrowserWeb != null) appBrowserWeb.loadUrl("about:blank");
    }

    /** Opens any link that would normally pop a new window (target=_blank, YouTube, external sites)
     *  inside the app, with its own back + close bar, instead of jumping to Chrome. */
    @SuppressLint("SetJavaScriptEnabled")
    private void openInside(String url) {
        if (url == null || url.isEmpty()) return;
        if (appBrowserLayer == null) {
            appBrowserLayer = new FrameLayout(this);
            appBrowserLayer.setBackgroundColor(Color.BLACK);

            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setBackgroundColor(Color.parseColor("#111827"));
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(dp(4), dp(4), dp(4), dp(4));

            TextView backBtn = new TextView(this);
            backBtn.setText("\u2039");
            backBtn.setTextSize(26);
            backBtn.setTextColor(Color.WHITE);
            backBtn.setPadding(dp(14), dp(2), dp(14), dp(2));
            backBtn.setOnClickListener(v -> {
                if (appBrowserWeb != null && appBrowserWeb.canGoBack()) appBrowserWeb.goBack();
                else closeInside();
            });

            final TextView title = new TextView(this);
            title.setText("");
            title.setTextColor(Color.WHITE);
            title.setTextSize(13);
            title.setSingleLine(true);
            title.setGravity(Gravity.CENTER_VERTICAL);
            title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView closeBtn = new TextView(this);
            closeBtn.setText("\u2715");
            closeBtn.setTextSize(19);
            closeBtn.setTextColor(Color.WHITE);
            closeBtn.setPadding(dp(16), dp(2), dp(16), dp(2));
            closeBtn.setOnClickListener(v -> closeInside());

            bar.addView(backBtn);
            bar.addView(title);
            bar.addView(closeBtn);

            appBrowserWeb = new WebView(this);
            WebSettings s2 = appBrowserWeb.getSettings();
            s2.setJavaScriptEnabled(true);
            s2.setDomStorageEnabled(true);
            s2.setDatabaseEnabled(true);
            s2.setMediaPlaybackRequiresUserGesture(false);
            s2.setJavaScriptCanOpenWindowsAutomatically(true);
            s2.setSupportMultipleWindows(false);
            s2.setLoadWithOverviewMode(true);
            s2.setUseWideViewPort(true);
            s2.setAllowFileAccess(true);
            s2.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            if (webView != null) s2.setUserAgentString(webView.getSettings().getUserAgentString());
            CookieManager.getInstance().setAcceptThirdPartyCookies(appBrowserWeb, true);
            appBrowserWeb.setBackgroundColor(Color.BLACK);
            appBrowserWeb.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                    if (req == null || req.getUrl() == null) return false;
                    String sc = req.getUrl().getScheme();
                    if (sc == null) return false;
                    if (sc.equalsIgnoreCase("http") || sc.equalsIgnoreCase("https") || sc.equalsIgnoreCase("file")) return false;
                    openExternalUrl(req.getUrl().toString());
                    return true;
                }
                @Override
                public void onPageFinished(WebView v, String u) {
                    try { title.setText(v.getTitle() == null ? "" : v.getTitle()); } catch (Exception ignored) {}
                }
            });
            appBrowserWeb.setWebChromeClient(new WebChromeClient());

            FrameLayout.LayoutParams webLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            webLp.topMargin = dp(46);
            FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);

            appBrowserLayer.addView(appBrowserWeb, webLp);
            appBrowserLayer.addView(bar, barLp);
            ((ViewGroup) findViewById(android.R.id.content)).addView(appBrowserLayer,
                    new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        appBrowserLayer.setVisibility(View.VISIBLE);
        appBrowserWeb.loadUrl(url);
    }

    /** Native ExoPlayer takes the screen: the web layer steps aside so the video is never
     *  hidden behind the HTML page (that is why audio played with a black picture). */
    private void showNativeOverlay() {
        nativeActive = true;
        nativePlayerView.setVisibility(View.VISIBLE);
        try { nativePlayerView.bringToFront(); } catch (Throwable ignored) {}
        if (webView != null) webView.setVisibility(View.INVISIBLE);
        if (nativeCloseBtn == null) {
            nativeCloseBtn = new TextView(this);
            nativeCloseBtn.setText("\u2715");
            nativeCloseBtn.setTextSize(20);
            nativeCloseBtn.setTextColor(Color.WHITE);
            nativeCloseBtn.setBackgroundColor(0x99000000);
            nativeCloseBtn.setPadding(dp(16), dp(6), dp(16), dp(6));
            nativeCloseBtn.setFocusable(true);
            nativeCloseBtn.setFocusableInTouchMode(true);
            nativeCloseBtn.setOnClickListener(v -> {
                if (webView != null) webView.setVisibility(View.VISIBLE);
                evalJs("try{if(typeof closePlayer==='function')closePlayer();}catch(e){}");
            });
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.topMargin = dp(14);
            lp.rightMargin = dp(14);
            ((ViewGroup) findViewById(android.R.id.content)).addView(nativeCloseBtn, lp);
        }
        nativeCloseBtn.setVisibility(View.VISIBLE);
        try { nativeCloseBtn.bringToFront(); } catch (Throwable ignored) {}
        if (nativeMenuBtn == null) {
            nativeMenuBtn = new TextView(this);
            nativeMenuBtn.setText("\u2630");
            nativeMenuBtn.setTextSize(22);
            nativeMenuBtn.setTextColor(Color.WHITE);
            nativeMenuBtn.setBackgroundColor(0x99000000);
            nativeMenuBtn.setPadding(dp(16), dp(6), dp(16), dp(6));
            nativeMenuBtn.setFocusable(true);
            nativeMenuBtn.setFocusableInTouchMode(true);
            nativeMenuBtn.setOnClickListener(v -> {
                if (webView == null) return;
                if (webView.getVisibility() == View.VISIBLE) {
                    webView.setVisibility(View.INVISIBLE);
                    try { nativePlayerView.bringToFront(); } catch (Throwable ignored) {}
                    nativeMenuBtn.bringToFront();
                    nativeCloseBtn.bringToFront();
                } else {
                    webView.setVisibility(View.VISIBLE);
                    webView.bringToFront();
                    nativeMenuBtn.bringToFront();
                    nativeCloseBtn.bringToFront();
                }
            });
            FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.gravity = Gravity.TOP | Gravity.START;
            mlp.topMargin = dp(14);
            mlp.leftMargin = dp(14);
            ((ViewGroup) findViewById(android.R.id.content)).addView(nativeMenuBtn, mlp);
        }
        nativeMenuBtn.setVisibility(View.VISIBLE);
        try { nativeMenuBtn.bringToFront(); } catch (Throwable ignored) {}
        try { nativeMenuBtn.requestFocus(); } catch (Throwable ignored) {}
    }

    private void hideNativeOverlay() {
        nativeActive = false;
        if (nativePlayerView != null) nativePlayerView.setVisibility(View.GONE);
        if (nativeCloseBtn != null) nativeCloseBtn.setVisibility(View.GONE);
        if (nativeMenuBtn != null) nativeMenuBtn.setVisibility(View.GONE);
        if (webView != null) {
            webView.setVisibility(View.VISIBLE);
            webView.setBackgroundColor(Color.BLACK);
        }
    }

    private void openExternalUrl(String url) {
        if (url == null || url.trim().isEmpty()) return;
        final String u = url.trim();
        try {
            if (u.startsWith("intent://")) {
                Intent parsed = Intent.parseUri(u, Intent.URI_INTENT_SCHEME);
                parsed.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    startActivity(parsed);
                    return;
                } catch (Exception noApp) {
                    String fallback = parsed.getStringExtra("browser_fallback_url");
                    if (fallback != null && !fallback.isEmpty()) { openExternalUrl(fallback); return; }
                    throw noApp;
                }
            }
            if (u.startsWith("http://") || u.startsWith("https://")) {
                // Streams must go to a real video player. A plain ACTION_VIEW with no MIME type
                // hands the URL to the browser, which just hangs on an m3u8 - that was the bug.
                String[] players = {"org.videolan.vlc", "com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro"};
                for (String pkg : players) {
                    try {
                        Intent vi = new Intent(Intent.ACTION_VIEW);
                        vi.setDataAndType(Uri.parse(u), "video/*");
                        vi.setPackage(pkg);
                        vi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(vi);
                        return;
                    } catch (Exception notInstalled) { /* try the next player */ }
                }
                try {
                    Intent any = new Intent(Intent.ACTION_VIEW);
                    any.setDataAndType(Uri.parse(u), "video/*");
                    any.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(Intent.createChooser(any, "افتح القناة بـ"));
                    return;
                } catch (Exception none) {
                    mainHandler.post(() -> Toast.makeText(MainActivity.this,
                            "مفيش مشغّل خارجي مثبّت — نزّل VLC أو MX Player", Toast.LENGTH_LONG).show());
                    return;
                }
            }
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            mainHandler.post(() -> Toast.makeText(
                    MainActivity.this,
                    "لا يوجد تطبيق خارجي مناسب لفتح هذا الرابط",
                    Toast.LENGTH_SHORT
            ).show());
        }
    }

    private void startNativeDownload(String url, String filename) {
        try {
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            String safeName = (filename != null && !filename.trim().isEmpty())
                    ? filename.replaceAll("[\\\\/:*?\"<>|]", "_")
                    : "iptv-video-" + System.currentTimeMillis() + ".mp4";
            req.setTitle(safeName);
            req.setDescription("جارٍ التحميل عبر IPTV Ultimate Hub");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeName);
            req.setAllowedOverMetered(true);
            req.setAllowedOverRoaming(true);

            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(req);
                mainHandler.post(() -> Toast.makeText(
                        MainActivity.this,
                        "بدأ التحميل: " + safeName,
                        Toast.LENGTH_SHORT
                ).show());
            }
        } catch (Exception e) {
            mainHandler.post(() -> Toast.makeText(
                    MainActivity.this,
                    "تعذر بدء التحميل: " + e.getMessage(),
                    Toast.LENGTH_LONG
            ).show());
        }
    }

    // ────────── TV & Mobile Remote Command Router ──────────
    private void handleRemoteCommand(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return;
        String k = cmd.trim();
        mainHandler.post(() -> {
            if ("BACK".equals(k)) {
                handleSmartBack();
                return;
            }
            if (nativeActive && exoPlayer != null) {
                if ("PLAY".equals(k) || "MediaPlayPause".equals(k)) {
                    exoPlayer.setPlayWhenReady(!exoPlayer.getPlayWhenReady());
                    return;
                }
                if ("MediaPlay".equals(k)) {
                    exoPlayer.setPlayWhenReady(true);
                    return;
                }
                if ("MediaPause".equals(k)) {
                    exoPlayer.setPlayWhenReady(false);
                    return;
                }
                if ("STOP".equals(k)) {
                    handleSmartBack();
                    return;
                }
                if ("RW".equals(k)) {
                    exoPlayer.seekTo(Math.max(0L, exoPlayer.getCurrentPosition() - 10000L));
                    return;
                }
                if ("FF".equals(k)) {
                    exoPlayer.seekTo(exoPlayer.getCurrentPosition() + 10000L);
                    return;
                }
                if ("VOLUP".equals(k) && audioManager != null) {
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                    return;
                }
                if ("VOLDN".equals(k) && audioManager != null) {
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                    return;
                }
                if ("MUTE".equals(k)) {
                    exoPlayer.setVolume(exoPlayer.getVolume() > 0f ? 0f : 1f);
                    return;
                }
            }
            String q = JSONObject.quote(k);
            evalJs("try{if(window.__remote){window.__remote(" + q + ");}else{document.dispatchEvent(new KeyboardEvent('keydown',{key:" + q + ",bubbles:true,cancelable:true}));}}catch(e){}");
        });
    }

    // ────────── Built-in Wi-Fi Mobile Remote HTTP Server ──────────
    private synchronized void startRemoteServer() {
        if (remoteRunning) return;
        remoteRunning = true;
        remoteServerThread = new Thread(() -> {
            try {
                remoteServerSocket = new ServerSocket(REMOTE_PORT);
                while (remoteRunning) {
                    Socket client = remoteServerSocket.accept();
                    handleRemoteClient(client);
                }
            } catch (Exception ignored) {
                remoteRunning = false;
            }
        }, "IptvRemoteServer");
        remoteServerThread.setDaemon(true);
        remoteServerThread.start();
    }

    private synchronized void stopRemoteServer() {
        remoteRunning = false;
        try {
            if (remoteServerSocket != null) {
                remoteServerSocket.close();
                remoteServerSocket = null;
            }
        } catch (Exception ignored) {
        }
    }

    private void handleRemoteClient(Socket client) {
        try (Socket s = client;
             BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = s.getOutputStream()) {

            String reqLine = in.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";

            String body;
            String contentType;
            if (path.startsWith("/cmd?k=")) {
                String rawKey = path.substring("/cmd?k=".length());
                int amp = rawKey.indexOf('&');
                if (amp >= 0) rawKey = rawKey.substring(0, amp);
                String key = URLDecoder.decode(rawKey, "UTF-8");
                handleRemoteCommand(key);
                body = "{\"ok\":true}";
                contentType = "application/json; charset=utf-8";
            } else {
                body = buildRemoteHtmlPage();
                contentType = "text/html; charset=utf-8";
            }

            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.UTF_8));
            out.write(data);
            out.flush();
        } catch (Exception ignored) {
        }
    }

    private String buildRemoteHtmlPage() {
        return "<!doctype html><html lang='ar' dir='rtl'><head>"
                + "<meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1,user-scalable=no'>"
                + "<title>ريموت IPTV Ultimate Hub</title>"
                + "<style>"
                + "body{margin:0;background:#0b101b;color:#f1f5f9;font-family:sans-serif;display:flex;flex-direction:column;align-items:center;padding:18px;gap:12px}"
                + "h2{margin:4px 0 8px;font-size:18px;color:#38bdf8}"
                + ".row{display:flex;gap:10px;width:100%;max-width:340px;justify-content:center}"
                + "button{flex:1;min-height:52px;border:0;border-radius:14px;background:#1e293b;color:#fff;font-size:16px;font-weight:700}"
                + "button:active{background:#0284c7;transform:scale(.97)}"
                + ".ok{background:#0ea5e9;color:#04121f}.dpad{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;width:100%;max-width:280px}"
                + ".empty{visibility:hidden}.warn{background:#334155}"
                + "</style></head><body>"
                + "<h2>ريموت IPTV Ultimate Hub</h2>"
                + "<div class='row'><button onclick=\"c('HOME')\">الرئيسية</button><button class='warn' onclick=\"c('BACK')\">رجوع</button><button onclick=\"c('FS')\">ملء الشاشة</button></div>"
                + "<div class='dpad'>"
                + "<button class='empty'></button><button onclick=\"c('ArrowUp')\">▲</button><button class='empty'></button>"
                + "<button onclick=\"c('ArrowLeft')\">◄</button><button class='ok' onclick=\"c('Enter')\">OK</button><button onclick=\"c('ArrowRight')\">►</button>"
                + "<button class='empty'></button><button onclick=\"c('ArrowDown')\">▼</button><button class='empty'></button>"
                + "</div>"
                + "<div class='row'><button onclick=\"c('CHUP')\">قناة +</button><button onclick=\"c('PLAY')\">تشغيل / إيقاف</button><button onclick=\"c('CHDN')\">قناة -</button></div>"
                + "<div class='row'><button onclick=\"c('VOLUP')\">صوت +</button><button onclick=\"c('MUTE')\">كتم</button><button onclick=\"c('VOLDN')\">صوت -</button></div>"
                + "<div class='row'><button onclick=\"c('RW')\">⏪ 10ث</button><button onclick=\"c('STOP')\">إيقاف</button><button onclick=\"c('FF')\">10ث ⏩</button></div>"
                + "<script>function c(k){fetch('/cmd?k='+encodeURIComponent(k)).catch(()=>{});if(navigator.vibrate)navigator.vibrate(25);}</script>"
                + "</body></html>";
    }

    private String getLocalIpAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                int ip = wi.getIpAddress();
                if (ip != 0) {
                    return String.format(Locale.US, "%d.%d.%d.%d",
                            (ip & 0xff), (ip >> 8 & 0xff), (ip >> 16 & 0xff), (ip >> 24 & 0xff));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void checkForAppUpdateAsync(boolean manual) {
        String manifestUrl = getUpdateUrl();
        if (manifestUrl.isEmpty()) {
            if (manual) {
                mainHandler.post(() -> Toast.makeText(
                        MainActivity.this,
                        "لم يتم ضبط رابط التحديث بعد في strings.xml",
                        Toast.LENGTH_SHORT
                ).show());
            }
            return;
        }

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(manifestUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                if (conn.getResponseCode() != 200) return;

                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();

                JSONObject json = new JSONObject(sb.toString());
                int remoteCode = json.optInt("versionCode", 0);
                String remoteName = json.optString("versionName", "");
                String apkUrl = json.optString("apkUrl", "");
                JSONArray notes = json.optJSONArray("notes");

                int currentCode = getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionCode;

                if (remoteCode > currentCode && !apkUrl.isEmpty()) {
                    StringBuilder msg = new StringBuilder();
                    msg.append("يتوفر تحديث جديد: ").append(remoteName).append("\n\n");
                    if (notes != null) {
                        for (int i = 0; i < notes.length(); i++) {
                            msg.append("• ").append(notes.optString(i)).append("\n");
                        }
                    }
                    notifyUpdate("إصدار " + remoteName + " متاح — افتح البرنامج للتحديث");
                    mainHandler.post(() -> showUpdateDialog(msg.toString().trim(), apkUrl));
                } else if (manual) {
                    mainHandler.post(() -> Toast.makeText(
                            MainActivity.this,
                            "أنت على أحدث إصدار بالفعل",
                            Toast.LENGTH_SHORT
                    ).show());
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    // ────────── حفظ ملف نصي (ترجمة SRT) في مجلد التنزيلات ──────────
    private void saveTextFileImpl(String filename, String content) {
        try {
            String safe = (filename == null || filename.trim().isEmpty())
                    ? ("subtitle-" + System.currentTimeMillis() + ".srt")
                    : filename.replaceAll("[\\\\/:*?\"<>|]", "_");
            if (content == null) content = "";
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) { toastMsg("تعذر إنشاء ملف الترجمة"); return; }
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) { toastMsg("تعذر الكتابة في مجلد التنزيلات"); return; }
                os.write(bytes);
                os.flush();
                os.close();
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (dir != null && !dir.exists()) dir.mkdirs();
                File f = new File(dir, safe);
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(bytes);
                fos.flush();
                fos.close();
            }
            toastMsg("اتحفظت الترجمة: " + safe);
        } catch (Throwable t) {
            toastMsg("تعذر حفظ الترجمة: " + t.getMessage());
        }
    }

    // ────────── التحديث: رابط قابل للضبط + إشعار + تحميل وتثبيت داخل البرنامج ──────────
    private String getUpdateUrl() {
        try {
            String v = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_UPDATE_URL, "");
            if (v != null && !v.trim().isEmpty()) return v.trim();
        } catch (Throwable ignored) { }
        try { return getString(R.string.update_manifest_url).trim(); } catch (Throwable t) { return ""; }
    }

    private void setUpdateUrl(String url) {
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(PREF_UPDATE_URL, url == null ? "" : url.trim()).apply();
        } catch (Throwable ignored) { }
    }

    private void notifyUpdate(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(CH_UPDATE, "تحديثات البرنامج", NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? new Notification.Builder(this, CH_UPDATE)
                    : new Notification.Builder(this);
            b.setContentTitle("IPTV Ultimate Hub — تحديث متاح")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setAutoCancel(true);
            nm.notify(NOTIF_UPDATE, b.build());
        } catch (Throwable ignored) { }
    }

    private void downloadAndInstallUpdate(String apkUrl) {
        if (apkUrl == null || apkUrl.trim().isEmpty()) {
            toastMsg("رابط التحديث غير صالح");
            return;
        }
        toastMsg("جارٍ تحميل التحديث… هيفتح المثبّت لوحده لما يخلص");
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(apkUrl.trim()).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.connect();
                int code = c.getResponseCode();
                if (code != 200) {
                    toastMsg("فشل تحميل التحديث (HTTP " + code + ")");
                    return;
                }
                File dir = getExternalFilesDir("updates");
                if (dir == null) dir = new File(getFilesDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) {
                    toastMsg("تعذر إنشاء مجلد التحديث");
                    return;
                }
                File apk = new File(dir, "iptv-update.apk");
                InputStream is = c.getInputStream();
                FileOutputStream fos = new FileOutputStream(apk);
                byte[] buf = new byte[16384];
                int n;
                long total = 0;
                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    total += n;
                }
                try { fos.flush(); } catch (Throwable ignored) { }
                try { fos.close(); } catch (Throwable ignored) { }
                try { is.close(); } catch (Throwable ignored) { }
                if (total < 100000L) {
                    toastMsg("الملف المحمّل غير مكتمل (" + total + " بايت)");
                    return;
                }
                installApk(apk);
            } catch (Exception e) {
                toastMsg("فشل التحديث: " + e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    private void installApk(File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            toastMsg("تعذر فتح المثبّت: " + t.getMessage());
        }
    }

    private void showUpdateDialog(String message, String apkUrl) {
        new AlertDialog.Builder(this)
                .setTitle("تقرير تحديث التطبيق")
                .setMessage(message)
                .setPositiveButton("تحميل وتثبيت", (d, w) -> downloadAndInstallUpdate(apkUrl))
                .setNegativeButton("لاحقاً", null)
                .show();
    }

    // JavaScript bridge: window.NativePlayer
    public class NativePlayerBridge {
        @JavascriptInterface
        public void play(String url) {
            mainHandler.post(() -> {
                if (url == null || url.trim().isEmpty()) return;
                requestAudioFocus();
                showNativeOverlay();
                MediaItem item = MediaItem.fromUri(Uri.parse(url));
                exoPlayer.setMediaItem(item);
                exoPlayer.prepare();
                exoPlayer.setPlayWhenReady(true);
            });
        }

        @JavascriptInterface
        public void stop() {
            mainHandler.post(() -> {
                abandonAudioFocus();
                if (exoPlayer != null) {
                    exoPlayer.stop();
                    exoPlayer.clearMediaItems();
                }
                hideNativeOverlay();
            });
        }

        @JavascriptInterface
        public void pause() {
            mainHandler.post(() -> {
                if (exoPlayer != null) exoPlayer.setPlayWhenReady(false);
            });
        }

        @JavascriptInterface
        public void resume() {
            mainHandler.post(() -> {
                if (exoPlayer != null) {
                    requestAudioFocus();
                    exoPlayer.setPlayWhenReady(true);
                }
            });
        }

        @JavascriptInterface
        public void seekTo(long positionMs) {
            mainHandler.post(() -> {
                if (exoPlayer != null) exoPlayer.seekTo(Math.max(0L, positionMs));
            });
        }

        @JavascriptInterface
        public void setVolume(float volume) {
            mainHandler.post(() -> {
                if (exoPlayer != null) exoPlayer.setVolume(Math.max(0f, Math.min(1f, volume)));
            });
        }
    }

    // JavaScript bridge: window.Android
    public class AndroidBridge {
        @JavascriptInterface
        public void openInside(final String url) {
            if (url != null && !url.trim().isEmpty()) {
                final String u = url.trim();
                runOnUiThread(new Runnable() {
                    @Override public void run() { MainActivity.this.openInside(u); }
                });
            }
        }

        @JavascriptInterface
        public void openExternal(String url) {
            if (url != null && !url.trim().isEmpty()) {
                openExternalUrl(url.trim());
            }
        }

        @JavascriptInterface
        public void download(String url, String filename) {
            if (url != null && !url.trim().isEmpty()) {
                startNativeDownload(url.trim(), filename);
            }
        }

        @JavascriptInterface
        public void checkUpdate() {
            checkForAppUpdateAsync(true);
        }

        @JavascriptInterface
        public String getAppVersion() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "29.21.0";
            }
        }

        @JavascriptInterface
        public void exit() {
            mainHandler.post(MainActivity.this::finish);
        }

        @JavascriptInterface
        public void toggleRemote(boolean enable) {
            if (enable) startRemoteServer();
            else stopRemoteServer();
        }

        @JavascriptInterface
        public void saveTextFile(String filename, String content) {
            MainActivity.this.saveTextFileImpl(filename, content);
        }

        @JavascriptInterface
        public void setUpdateUrl(String url) {
            MainActivity.this.setUpdateUrl(url);
        }

        @JavascriptInterface
        public String getUpdateUrlJs() {
            return getUpdateUrl();
        }

        @JavascriptInterface
        public void startAudioCapture() {
            mainHandler.post(MainActivity.this::beginAudioCapture);
        }

        @JavascriptInterface
        public boolean isCapturing() {
            return AudioCaptureService.isRunning();
        }

        @JavascriptInterface
        public void setCaptureActive(boolean on) {
            mainHandler.post(() -> {
                if (on) beginAudioCapture();
                else stopAudioCapture();
            });
        }

        @JavascriptInterface
        public String remoteInfo() {
            String ip = getLocalIpAddress();
            if (remoteRunning && ip != null) {
                return "ريموت الموبايل: http://" + ip + ":" + REMOTE_PORT;
            }
            return (isTvDevice ? "Android TV" : "Android Mobile") + " • v" + getAppVersion() + " • ExoPlayer";
        }
    }

    // JavaScript bridge: window.NativeCast (Google Cast / Chromecast via Media3 CastPlayer)
    public class NativeCastBridge {
        @JavascriptInterface
        public boolean isAvailable() {
            return castPlayer != null;
        }

        @JavascriptInterface
        public boolean isConnected() {
            return castPlayer != null && castPlayer.isCastSessionAvailable();
        }

        @JavascriptInterface
        public void openPicker() {
            mainHandler.post(() -> {
                try {
                    MediaRouteSelector selector = new MediaRouteSelector.Builder()
                            .addControlCategory(CastMediaControlIntent.categoryForCast(
                                    CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
                            .build();
                    MediaRouteChooserDialog dialog = new MediaRouteChooserDialog(MainActivity.this);
                    dialog.setRouteSelector(selector);
                    dialog.show();
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "تعذّر فتح قائمة أجهزة Cast (تأكد من Google Play Services)", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void cast(String url, String title) {
            mainHandler.post(() -> {
                if (castPlayer == null) {
                    Toast.makeText(MainActivity.this, "Cast غير مدعوم على هذا الجهاز", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!castPlayer.isCastSessionAvailable()) {
                    openPicker();
                    return;
                }
                if (url == null || !url.startsWith("http")) {
                    Toast.makeText(MainActivity.this, "شغّل قناة أو فيلم أولاً للبث على الشاشة", Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    String mime = url.toLowerCase(Locale.ROOT).contains(".m3u8")
                            ? MimeTypes.APPLICATION_M3U8
                            : url.toLowerCase(Locale.ROOT).contains(".mpd")
                            ? MimeTypes.APPLICATION_MPD
                            : MimeTypes.VIDEO_MP4;
                    MediaItem item = new MediaItem.Builder()
                            .setUri(Uri.parse(url))
                            .setMimeType(mime)
                            .setMediaMetadata(new MediaMetadata.Builder()
                                    .setTitle(title != null && !title.isEmpty() ? title : "IPTV Ultimate Hub")
                                    .build())
                            .build();
                    castPlayer.setMediaItem(item);
                    castPlayer.prepare();
                    castPlayer.play();
                    Toast.makeText(MainActivity.this, "تم إرسال البث للشاشة بنجاح", Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "تعذّر إرسال الرابط للشاشة", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void playPause() {
            mainHandler.post(() -> {
                if (castPlayer != null && castPlayer.isCastSessionAvailable()) {
                    if (castPlayer.isPlaying()) castPlayer.pause();
                    else castPlayer.play();
                }
            });
        }

        @JavascriptInterface
        public void stop() {
            mainHandler.post(() -> {
                if (castPlayer != null && castPlayer.isCastSessionAvailable()) {
                    castPlayer.stop();
                }
            });
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_BACK) {
                handleSmartBack();
                return true;
            }
            if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                handleRemoteCommand("PLAY");
                return true;
            }
            if (code == KeyEvent.KEYCODE_MEDIA_PLAY) {
                handleRemoteCommand("MediaPlay");
                return true;
            }
            if (code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                handleRemoteCommand("MediaPause");
                return true;
            }
            if (code == KeyEvent.KEYCODE_MEDIA_STOP) {
                handleRemoteCommand("STOP");
                return true;
            }
            if (code == KeyEvent.KEYCODE_MEDIA_REWIND) {
                handleRemoteCommand("RW");
                return true;
            }
            if (code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                handleRemoteCommand("FF");
                return true;
            }
            if (code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_MEDIA_NEXT) {
                handleRemoteCommand("CHUP");
                return true;
            }
            if (code == KeyEvent.KEYCODE_CHANNEL_DOWN || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                handleRemoteCommand("CHDN");
                return true;
            }
            if (code == KeyEvent.KEYCODE_VOLUME_MUTE) {
                handleRemoteCommand("MUTE");
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void handleSmartBack() {
        // 0. In-app browser layer: back inside it, or close it
        if (appBrowserLayer != null && appBrowserLayer.getVisibility() == View.VISIBLE) {
            if (appBrowserWeb != null && appBrowserWeb.canGoBack()) {
                appBrowserWeb.goBack();
            } else {
                closeInside();
            }
            return;
        }
        // 1. If native ExoPlayer overlay is active, close it cleanly first
        if (nativeActive) {
            evalJs("try{if(typeof closePlayer==='function'){closePlayer();}else if(window.NativePlayer){window.NativePlayer.stop();}}catch(e){window.NativePlayer&&window.NativePlayer.stop();}");
            abandonAudioFocus();
            if (exoPlayer != null) {
                exoPlayer.stop();
                exoPlayer.clearMediaItems();
            }
            hideNativeOverlay();
            return;
        }
        // 2. Ask the SPA (modals / player / overlays) to handle Back first
        if (webView != null) {
            webView.evaluateJavascript(
                    "(function(){try{"
                            + "var p=document.getElementById('player');if(p&&!p.classList.contains('hide')&&typeof closePlayer==='function'){closePlayer();return true;}"
                            + "var m=document.getElementById('modal');if(m&&!m.classList.contains('hide')&&typeof closeModal==='function'){closeModal();return true;}"
                            + "if(document.body.classList.contains('hubWatching')&&typeof hubExitWatch==='function'){hubExitWatch();return true;}"
                            + "return false;}catch(e){return false;}})()",
                    value -> {
                        if ("true".equals(value)) {
                            return;
                        }
                        if (webView != null && webView.canGoBack()) {
                            webView.goBack();
                            return;
                        }
                        long now = System.currentTimeMillis();
                        if (now - lastBackPressMs < 2000L) {
                            finish();
                        } else {
                            lastBackPressMs = now;
                            Toast.makeText(MainActivity.this, "اضغط رجوع مرة أخرى للخروج", Toast.LENGTH_SHORT).show();
                        }
                    }
            );
            return;
        }
        finish();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW && webView != null) {
            webView.clearCache(false);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (exoPlayer != null) exoPlayer.setPlayWhenReady(false);
        abandonAudioFocus();
    }

    @Override
    protected void onDestroy() {
        stopRemoteServer();
        abandonAudioFocus();
        if (castPlayer != null) {
            castPlayer.release();
            castPlayer = null;
        }
        if (exoPlayer != null) {
            exoPlayer.release();
            exoPlayer = null;
        }
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
