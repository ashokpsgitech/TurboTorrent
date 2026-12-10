package com.turbotorrent.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.IBinder;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class MainActivity extends AppCompatActivity {

    private WebView webView;
    private TorrentService torrentService;
    private boolean bound = false;
    private boolean pendingSequential = false;
    private boolean storagePromptOpen = false;
    private String pendingSavePath = null;
    private String pendingMagnet = null;

    private final ExecutorService ioPool = Executors.newCachedThreadPool();
    private ScheduledExecutorService uiTicker;

    private final ActivityResultLauncher<String[]> pickTorrentLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null || torrentService == null) return;
                final boolean seq = pendingSequential;
                final String savePath = pendingSavePath;
                ioPool.execute(() -> {
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in == null) return;
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                        torrentService.getEngine().addTorrentBytes(out.toByteArray(), savePath, seq);
                        pushSnapshotNow();
                        evalJs("window.onNativeToast('Added .torrent file!')");
                    } catch (Exception e) {
                        evalJs("window.onNativeToast(" + JSONObject.quote("Error: " + e.getMessage()) + ")");
                    }
                });
            });

    private final ActivityResultLauncher<String> notifPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {});

    private final ActivityResultLauncher<String[]> storagePermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                storagePromptOpen = false;
                if (bound && torrentService != null) {
                    torrentService.getEngine().syncDefaultDownloadDirIfAllowed();
                    pushSnapshotNow();
                }
                requestNotificationPermissionIfNeeded();
            });

    private final BroadcastReceiver stopReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (TorrentService.BROADCAST_STOPPED.equals(intent.getAction())) {
                finishAndRemoveTask();
            }
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            TorrentService.LocalBinder binder = (TorrentService.LocalBinder) service;
            torrentService = binder.getService();
            bound = true;
            if (pendingMagnet != null) {
                final String m = pendingMagnet;
                pendingMagnet = null;
                ioPool.execute(() -> {
                    try {
                        torrentService.getEngine().addMagnetOrUrl(m, null, false);
                        evalJs("window.onNativeToast('Magnet added!')");
                    } catch (Exception ignored) {
                    }
                });
            }
            pushSnapshotNow();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            torrentService = null;
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.loadUrl("file:///android_asset/index.html");

        requestStoragePermissionOnFirstLaunch();
        handleIncomingIntent(getIntent());

        Intent svcIntent = new Intent(this, TorrentService.class);
        ContextCompat.startForegroundService(this, svcIntent);
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE);

        IntentFilter filter = new IntentFilter(TorrentService.BROADCAST_STOPPED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stopReceiver, filter);
        }

        uiTicker = Executors.newSingleThreadScheduledExecutor();
        uiTicker.scheduleWithFixedDelay(this::pushSnapshotNow, 1, 1, TimeUnit.SECONDS);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data != null && "magnet".equalsIgnoreCase(data.getScheme())) {
            String uri = data.toString();
            if (bound && torrentService != null) {
                ioPool.execute(() -> {
                    try {
                        torrentService.getEngine().addMagnetOrUrl(uri, null, false);
                        pushSnapshotNow();
                        evalJs("window.onNativeToast('Magnet added!')");
                    } catch (Exception ignored) {
                    }
                });
            } else {
                pendingMagnet = uri;
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (bound && torrentService != null) {
            torrentService.getEngine().syncDefaultDownloadDirIfAllowed();
            pushSnapshotNow();
        }
        if (!storagePromptOpen) {
            requestNotificationPermissionIfNeeded();
        }
    }

    private void requestStoragePermissionOnFirstLaunch() {
        SharedPreferences prefs = getSharedPreferences("turbotorrent_prefs", MODE_PRIVATE);
        if (prefs.getBoolean("asked_storage_permission", false)) {
            return;
        }
        prefs.edit().putBoolean("asked_storage_permission", true).apply();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                storagePromptOpen = true;
                new AlertDialog.Builder(this)
                        .setTitle("Allow File Access")
                        .setMessage("Allow TurboTorrent to access files so downloads are saved directly into your Downloads folder and can be deleted cleanly.")
                        .setCancelable(false)
                        .setPositiveButton("Allow", (d, w) -> {
                            storagePromptOpen = false;
                            openAllFilesAccessSettings();
                        })
                        .setNegativeButton("Not Now", (d, w) -> {
                            storagePromptOpen = false;
                            requestNotificationPermissionIfNeeded();
                        })
                        .show();
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            boolean hasWrite = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
            if (!hasWrite) {
                storagePromptOpen = true;
                storagePermLauncher.launch(new String[]{
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        Manifest.permission.READ_EXTERNAL_STORAGE
                });
            }
        }
    }

    private void openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                startActivity(intent);
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            storagePermLauncher.launch(new String[]{
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
            });
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            SharedPreferences prefs = getSharedPreferences("turbotorrent_prefs", MODE_PRIVATE);
            if (prefs.getBoolean("asked_notif_permission", false)) return;
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                prefs.edit().putBoolean("asked_notif_permission", true).apply();
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
    }

    private void pushSnapshotNow() {
        if (!bound || torrentService == null) return;
        try {
            String json = torrentService.getEngine().getSnapshot().toString();
            evalJs("window.onNativeSnapshot && window.onNativeSnapshot(" + json + ")");
        } catch (Throwable ignored) {
        }
    }

    private void evalJs(String script) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(stopReceiver);
        } catch (Exception ignored) {
        }
        if (uiTicker != null) uiTicker.shutdownNow();
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        ioPool.shutdownNow();
        super.onDestroy();
    }

    public class AndroidBridge {

        @JavascriptInterface
        public String getSnapshot() {
            if (!bound || torrentService == null) return "{}";
            return torrentService.getEngine().getSnapshot().toString();
        }

        @JavascriptInterface
        public void addMagnet(String uri, String savePath, boolean sequential) {
            if (!bound || torrentService == null) return;
            ioPool.execute(() -> {
                try {
                    torrentService.getEngine().addMagnetOrUrl(uri, savePath, sequential);
                    pushSnapshotNow();
                    evalJs("window.onNativeToast('Torrent added!')");
                } catch (Exception e) {
                    evalJs("window.onNativeToast(" + JSONObject.quote("Error: " + e.getMessage()) + ")");
                }
            });
        }

        @JavascriptInterface
        public void pickTorrentFile(String savePath, boolean sequential) {
            pendingSavePath = savePath;
            pendingSequential = sequential;
            runOnUiThread(() -> pickTorrentLauncher.launch(new String[]{"*/*"}));
        }

        @JavascriptInterface
        public void pauseTorrent(String ih) {
            if (torrentService != null) {
                ioPool.execute(() -> {
                    torrentService.getEngine().pauseTorrent(ih);
                    pushSnapshotNow();
                });
            }
        }

        @JavascriptInterface
        public void resumeTorrent(String ih) {
            if (torrentService != null) {
                ioPool.execute(() -> {
                    torrentService.getEngine().resumeTorrent(ih);
                    pushSnapshotNow();
                });
            }
        }

        @JavascriptInterface
        public void setSequential(String ih, boolean enabled) {
            if (torrentService != null) {
                ioPool.execute(() -> {
                    torrentService.getEngine().setSequential(ih, enabled);
                    pushSnapshotNow();
                });
            }
        }

        @JavascriptInterface
        public void boostTrackers(String ih) {
            if (torrentService == null) return;
            ioPool.execute(() -> {
                try {
                    JSONObject res = torrentService.getEngine().boostTrackers(ih);
                    String msg = res.optBoolean("skipped")
                            ? res.optString("reason")
                            : "Tracker boost applied (+" + res.optInt("added") + " trackers)";
                    evalJs("window.onNativeToast(" + JSONObject.quote(msg) + ")");
                } catch (Exception e) {
                    evalJs("window.onNativeToast(" + JSONObject.quote("Error: " + e.getMessage()) + ")");
                }
            });
        }

        @JavascriptInterface
        public void setFilePriority(String ih, int idx, int prio) {
            if (torrentService != null) {
                ioPool.execute(() -> {
                    torrentService.getEngine().setFilePriority(ih, idx, prio);
                    evalJs("window.onNativeToast('File priority updated')");
                });
            }
        }

        @JavascriptInterface
        public void removeTorrent(String ih, boolean deleteFiles) {
            if (torrentService != null) {
                ioPool.execute(() -> {
                    torrentService.getEngine().removeTorrent(ih, deleteFiles);
                    pushSnapshotNow();
                    evalJs("window.onNativeToast(" + JSONObject.quote(deleteFiles ? "Torrent and files deleted" : "Torrent removed from list") + ")");
                });
            }
        }

        @JavascriptInterface
        public void openLocation(String ih) {
            if (torrentService == null) return;
            ioPool.execute(() -> {
                String[] info = torrentService.getEngine().getOpenLocationInfo(ih);
                String targetPath = info[0];
                String savePath = info[1];
                java.io.File targetFile = new java.io.File(targetPath);
                java.io.File folderToOpen = targetFile.isDirectory() ? targetFile : new java.io.File(savePath);

                runOnUiThread(() -> {
                    try {
                        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
                        String folderAbs = folderToOpen.getAbsolutePath();
                        if (folderAbs.startsWith(extRoot)) {
                            String rel = folderAbs.substring(extRoot.length()).replaceFirst("^/+", "");
                            String docId = rel.isEmpty() ? "primary:" : "primary:" + rel;
                            Uri docUri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId);
                            Intent intent = new Intent(Intent.ACTION_VIEW);
                            intent.setDataAndType(docUri, "vnd.android.document/directory");
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            startActivity(intent);
                            return;
                        }
                    } catch (Throwable ignored) {
                    }
                    try {
                        Intent dlIntent = new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS);
                        dlIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(dlIntent);
                        evalJs("window.onNativeToast(" + JSONObject.quote("Location: " + folderToOpen.getAbsolutePath()) + ")");
                    } catch (Throwable e) {
                        evalJs("window.onNativeToast(" + JSONObject.quote("Saved in: " + folderToOpen.getAbsolutePath()) + ")");
                    }
                });
            });
        }

        @JavascriptInterface
        public String getDetails(String ih) {
            if (torrentService == null) return "{}";
            try {
                return torrentService.getEngine().getDetails(ih).toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void updateSettings(String jsonStr) {
            if (torrentService == null) return;
            ioPool.execute(() -> {
                try {
                    torrentService.getEngine().updateSettings(new JSONObject(jsonStr));
                    pushSnapshotNow();
                    evalJs("window.onNativeToast('Settings saved & applied!')");
                } catch (Exception e) {
                    evalJs("window.onNativeToast(" + JSONObject.quote("Error: " + e.getMessage()) + ")");
                }
            });
        }

        @JavascriptInterface
        public void requestPublicStoragePermission() {
            runOnUiThread(() -> openAllFilesAccessSettings());
        }

        @JavascriptInterface
        public String getLastCrash() {
            try {
                java.io.File f = new java.io.File(getFilesDir(), "last_crash.txt");
                if (!f.exists()) return "";
                byte[] b = new byte[(int) Math.min(8192, f.length())];
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    int n = in.read(b);
                    return n > 0 ? new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8) : "";
                }
            } catch (Throwable ignored) {
                return "";
            }
        }

        @JavascriptInterface
        public void clearLastCrash() {
            try {
                new java.io.File(getFilesDir(), "last_crash.txt").delete();
            } catch (Throwable ignored) {
            }
        }

        @JavascriptInterface
        public void stopService() {
            if (torrentService != null) {
                torrentService.stopServiceCompletely();
            } else {
                finishAndRemoveTask();
            }
        }
    }
}
