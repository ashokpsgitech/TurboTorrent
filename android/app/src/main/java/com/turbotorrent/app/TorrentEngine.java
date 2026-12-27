package com.turbotorrent.app;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.os.Build;
import android.os.Environment;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;
import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.AlertListener;
import org.libtorrent4j.AnnounceEndpoint;
import org.libtorrent4j.AnnounceEntry;
import org.libtorrent4j.AnnounceInfohash;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.PeerInfo;
import org.libtorrent4j.PieceIndexBitfield;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.Sha1Hash;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.MetadataReceivedAlert;
import org.libtorrent4j.alerts.SaveResumeDataAlert;
import org.libtorrent4j.alerts.TorrentErrorAlert;
import org.libtorrent4j.alerts.TorrentFinishedAlert;
import org.libtorrent4j.swig.libtorrent;
import org.libtorrent4j.swig.settings_pack;
import org.libtorrent4j.swig.torrent_flags_t;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class TorrentEngine {

    private static final String PREFS_NAME = "turbotorrent_prefs";
    private static final String DEFAULT_BOOTSTRAP =
            "router.bittorrent.com:6881," +
            "router.utorrent.com:6881," +
            "dht.transmissionbt.com:6881," +
            "dht.libtorrent.org:25401";

    private static final List<String> PUBLIC_TRACKERS = Arrays.asList(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker1.bt.moack.co.kr:80/announce",
            "udp://open.demonii.com:1337/announce",
            "https://tracker.tamersunion.org:443/announce",
            "https://tracker.gbitt.info:443/announce",
            "http://tracker.opentrackr.org:1337/announce",
            "udp://tracker.bittor.pw:1337/announce"
    );

    private final Context context;
    private final SharedPreferences prefs;
    private final File torrentsDir;
    private final File resumeDir;
    private final SessionManager sessionManager;
    private final Map<String, JSONObject> metaStore = new ConcurrentHashMap<>();
    private final Map<String, String> errorStore = new ConcurrentHashMap<>();
    private final ArrayDeque<long[]> speedHistory = new ArrayDeque<>();
    private final Object lock = new Object();

    private volatile boolean started = false;

    public TorrentEngine(Context ctx) {
        this.context = ctx.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.torrentsDir = new File(this.context.getFilesDir(), "torrents");
        this.resumeDir = new File(this.context.getFilesDir(), "resume");
        if (!torrentsDir.exists()) torrentsDir.mkdirs();
        if (!resumeDir.exists()) resumeDir.mkdirs();

        ensureDefaultDownloadDir();
        this.sessionManager = new SessionManager(false);
    }

    private String getPublicDownloadsDir() {
        File pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!pub.exists()) pub.mkdirs();
        return pub.getAbsolutePath();
    }

    private String getAppFallbackDownloadsDir() {
        File ext = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (ext == null) {
            ext = new File(context.getFilesDir(), "downloads");
        }
        if (!ext.exists()) ext.mkdirs();
        return ext.getAbsolutePath();
    }

    private String getDefaultDownloadDir() {
        if (hasPublicDownloadsAccess()) {
            File pub = new File(getPublicDownloadsDir());
            if (pub.exists() || pub.mkdirs()) {
                return pub.getAbsolutePath();
            }
        }
        return getAppFallbackDownloadsDir();
    }

    public boolean hasPublicDownloadsAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void ensureDefaultDownloadDir() {
        syncDefaultDownloadDirIfAllowed();
    }

    public void syncDefaultDownloadDirIfAllowed() {
        boolean custom = prefs.getBoolean("custom_download_dir_set", false);
        String current = prefs.getString("download_dir", "");
        if (hasPublicDownloadsAccess()) {
            if (!custom || current.isEmpty() || current.contains("/Android/data/")) {
                String pub = getPublicDownloadsDir();
                prefs.edit()
                        .putString("download_dir", pub)
                        .putBoolean("custom_download_dir_set", false)
                        .apply();
                return;
            }
        }
        if (current.isEmpty()) {
            prefs.edit().putString("download_dir", getDefaultDownloadDir()).apply();
        } else {
            File f = new File(current);
            if (!f.exists() && !f.mkdirs()) {
                prefs.edit().putString("download_dir", getDefaultDownloadDir()).apply();
            }
        }
    }

    public String getDownloadDir() {
        syncDefaultDownloadDirIfAllowed();
        return prefs.getString("download_dir", getDefaultDownloadDir());
    }

    public void start() {
        synchronized (lock) {
            if (started) return;

            sessionManager.addListener(new AlertListener() {
                @Override
                public int[] types() {
                    return new int[]{
                            AlertType.SAVE_RESUME_DATA.swig(),
                            AlertType.METADATA_RECEIVED.swig(),
                            AlertType.TORRENT_FINISHED.swig(),
                            AlertType.TORRENT_ERROR.swig()
                    };
                }

                @Override
                public void alert(Alert<?> alert) {
                    try {
                        if (alert instanceof SaveResumeDataAlert) {
                            SaveResumeDataAlert sr = (SaveResumeDataAlert) alert;
                            TorrentHandle h = sr.handle();
                            if (h != null && h.isValid()) {
                                String ih = infoHashStr(h);
                                byte[] buf = AddTorrentParams.writeResumeDataBuf(sr.params());
                                writeBytes(new File(resumeDir, ih + ".fastresume"), buf);
                            }
                        } else if (alert instanceof MetadataReceivedAlert) {
                            MetadataReceivedAlert mr = (MetadataReceivedAlert) alert;
                            TorrentHandle h = mr.handle();
                            if (h != null && h.isValid()) {
                                onMetadataReceived(h);
                            }
                        } else if (alert instanceof TorrentFinishedAlert) {
                            TorrentFinishedAlert tf = (TorrentFinishedAlert) alert;
                            TorrentHandle h = tf.handle();
                            if (h != null && h.isValid()) {
                                h.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
                                if (!prefs.getBoolean("seed_after_complete", true)) {
                                    pauseTorrent(infoHashStr(h));
                                }
                            }
                        } else if (alert instanceof TorrentErrorAlert) {
                            TorrentErrorAlert te = (TorrentErrorAlert) alert;
                            TorrentHandle h = te.handle();
                            if (h != null && h.isValid()) {
                                String ih = infoHashStr(h);
                                String msg = te.error().getMessage();
                                if (!maybeTriggerV1Fallback(ih, msg)) {
                                    errorStore.put(ih, msg);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            SettingsPack sp = buildSettingsPack();
            SessionParams sessionParams = new SessionParams(sp);
            // POSIX disk I/O avoids mmap/FUSE SIGBUS/SIGSEGV crashes on Android with large files
            sessionParams.setPosixDiskIO();
            sessionManager.start(sessionParams);
            started = true;
            restoreSavedTorrents();
        }
    }

    private SettingsPack buildSettingsPack() {
        SettingsPack sp = new SettingsPack();
        String profile = prefs.getString("profile", "turbo");

        if ("turbo".equals(profile)) {
            sp.connectionsLimit(600);
            sp.setInteger(settings_pack.int_types.connection_speed.swigValue(), 300);
            sp.setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 1200);
            sp.setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), 1500);
            sp.setInteger(settings_pack.int_types.aio_threads.swigValue(), 4);
            sp.setInteger(settings_pack.int_types.hashing_threads.swigValue(), 1);
            sp.setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), 0);
            sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true);
            sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true);
            sp.activeDownloads(8);
            sp.activeSeeds(15);
            sp.activeLimit(500);
            sp.activeDhtLimit(300);
            sp.activeTrackerLimit(800);
            sp.sendBufferWatermark(2 * 1024 * 1024);
            sp.maxQueuedDiskBytes(8 * 1024 * 1024);
        } else if ("balanced".equals(profile)) {
            sp.connectionsLimit(300);
            sp.setInteger(settings_pack.int_types.connection_speed.swigValue(), 120);
            sp.setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 500);
            sp.setInteger(settings_pack.int_types.aio_threads.swigValue(), 3);
            sp.setInteger(settings_pack.int_types.hashing_threads.swigValue(), 1);
            sp.setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), 1);
            sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true);
            sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true);
            sp.activeDownloads(4);
            sp.activeSeeds(8);
            sp.activeLimit(250);
        } else {
            sp.connectionsLimit(120);
            sp.setInteger(settings_pack.int_types.connection_speed.swigValue(), 40);
            sp.setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 200);
            sp.setInteger(settings_pack.int_types.aio_threads.swigValue(), 2);
            sp.setInteger(settings_pack.int_types.hashing_threads.swigValue(), 1);
            sp.setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), 1);
            sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), false);
            sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), false);
            sp.activeDownloads(2);
            sp.activeSeeds(3);
            sp.activeLimit(100);
        }

        int dlKbps = prefs.getInt("download_limit_kbps", 0);
        int ulKbps = prefs.getInt("upload_limit_kbps", 0);
        int port = prefs.getInt("listen_port", 6881);
        String enc = prefs.getString("encryption", "enabled");
        int encPolicy = "forced".equals(enc) ? 0 : ("disabled".equals(enc) ? 2 : 1);

        sp.downloadRateLimit(dlKbps > 0 ? dlKbps * 1024 : 0);
        sp.uploadRateLimit(ulKbps > 0 ? ulKbps * 1024 : 0);
        sp.setEnableDht(prefs.getBoolean("enable_dht", true));
        sp.setEnableLsd(prefs.getBoolean("enable_lsd", true));
        sp.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), prefs.getBoolean("enable_upnp", true));
        sp.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), prefs.getBoolean("enable_upnp", true));
        sp.setDhtBootstrapNodes(DEFAULT_BOOTSTRAP);
        sp.listenInterfaces("0.0.0.0:" + port + ",[::]:" + port);
        sp.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), encPolicy);
        sp.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), encPolicy);
        sp.setInteger(settings_pack.int_types.allowed_enc_level.swigValue(), 3);
        return sp;
    }

    private void restoreSavedTorrents() {
        File[] files = torrentsDir.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null) return;
        Arrays.sort(files, Comparator.comparing(File::getName));
        SessionHandle sh = new SessionHandle(sessionManager.swig());

        for (File metaFile : files) {
            try {
                JSONObject meta = new JSONObject(new String(readBytes(metaFile), StandardCharsets.UTF_8));
                String ih = meta.optString("info_hash", metaFile.getName().replace(".json", ""));
                String savePath = meta.optString("save_path", getDownloadDir());
                File saveDir = new File(savePath);
                if (!saveDir.exists()) saveDir.mkdirs();

                File resumeFile = new File(resumeDir, ih + ".fastresume");
                File torrentFile = new File(torrentsDir, ih + ".torrent");
                boolean paused = meta.optBoolean("paused", false);
                boolean sequential = meta.optBoolean("sequential", false);

                AddTorrentParams params = null;
                if (resumeFile.exists()) {
                    try {
                        org.libtorrent4j.swig.error_code ec = new org.libtorrent4j.swig.error_code();
                        org.libtorrent4j.swig.add_torrent_params swigAtp = libtorrent.read_resume_data_ex(
                                org.libtorrent4j.Vectors.bytes2byte_vector(readBytes(resumeFile)), ec);
                        if (ec.value() == 0) {
                            params = new AddTorrentParams(swigAtp);
                        }
                    } catch (Exception ignored) {
                    }
                }

                if (params == null) {
                    if (torrentFile.exists()) {
                        params = new AddTorrentParams();
                        params.setTorrentInfo(new TorrentInfo(torrentFile));
                    } else if (meta.has("magnet_uri")) {
                        params = AddTorrentParams.parseMagnetUri(meta.getString("magnet_uri"));
                    }
                }
                if (params == null) continue;

                if (torrentFile.exists() && params.getTorrentInfo() == null) {
                    try {
                        params.setTorrentInfo(new TorrentInfo(torrentFile));
                    } catch (Exception ignored) {
                    }
                }

                params.setSavePath(savePath);
                torrent_flags_t flags = params.getFlags();
                if (paused) {
                    flags = flags.and_(TorrentFlags.AUTO_MANAGED.inv()).or_(TorrentFlags.PAUSED);
                } else {
                    flags = flags.or_(TorrentFlags.AUTO_MANAGED).and_(TorrentFlags.PAUSED.inv());
                }
                if (sequential) {
                    flags = flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD);
                }
                params.setFlags(flags);

                metaStore.put(ih, meta);
                sh.swig().async_add_torrent(params.swig());
            } catch (Exception ignored) {
            }
        }
    }

    private void onMetadataReceived(TorrentHandle h) {
        String ih = infoHashStr(h);
        try {
            TorrentInfo ti = h.torrentFile();
            if (ti == null) return;

            JSONObject meta = metaStore.getOrDefault(ih, new JSONObject());
            meta.put("info_hash", ih);
            meta.put("name", ti.name());
            meta.put("is_private", ti.isPrivate());
            meta.put("piece_count", ti.numPieces());
            metaStore.put(ih, meta);
            saveMeta(ih, meta);

            if (prefs.getBoolean("auto_boost_trackers", true) && !ti.isPrivate()) {
                appendPublicTrackers(h);
            }
            h.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
        } catch (Exception ignored) {
        }
    }

    public static String stripV2FromMagnet(String magnetUri) {
        if (magnetUri == null) return "";
        String uri = magnetUri.trim();
        String lower = uri.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("magnet:?") || !lower.contains("xt=urn:btih:") || !lower.contains("xt=urn:btmh:")) {
            return uri;
        }
        String query = uri.substring(8);
        String[] parts = query.split("&");
        StringBuilder sb = new StringBuilder("magnet:?");
        boolean first = true;
        for (String part : parts) {
            if (part.toLowerCase(Locale.ROOT).startsWith("xt=urn:btmh:")) continue;
            if (!first) sb.append('&');
            sb.append(part);
            first = false;
        }
        return sb.toString();
    }

    private boolean maybeTriggerV1Fallback(String ih, String errorMsg) {
        String low = errorMsg == null ? "" : errorMsg.toLowerCase(Locale.ROOT);
        if (!low.contains("v1 and v2") && !low.contains("same data") && !low.contains("mismatching")) {
            return false;
        }
        final String v1Uri;
        final String savePath;
        final boolean sequential;
        synchronized (lock) {
            JSONObject meta = metaStore.get(ih);
            if (meta == null || meta.optBoolean("v1_fallback_attempted", false)) {
                return false;
            }
            String magnetUri = meta.optString("magnet_uri", "");
            v1Uri = stripV2FromMagnet(magnetUri);
            if (v1Uri.isEmpty() || v1Uri.equals(magnetUri)) {
                return false;
            }
            try {
                meta.put("v1_fallback_attempted", true);
                saveMeta(ih, meta);
            } catch (Exception ignored) {
            }
            savePath = meta.optString("save_path", getDownloadDir());
            sequential = meta.optBoolean("sequential", false);
        }

        new Thread(() -> {
            try {
                synchronized (lock) {
                    if (findHandle(ih) != null) {
                        removeTorrent(ih, false);
                    }
                    String newIh = addMagnet(v1Uri, savePath, sequential);
                    JSONObject newMeta = metaStore.get(newIh);
                    if (newMeta != null) {
                        newMeta.put("v1_fallback_attempted", true);
                        saveMeta(newIh, newMeta);
                    }
                }
            } catch (Throwable exc) {
                errorStore.put(ih, errorMsg + " (v1 fallback failed: " + exc.getMessage() + ")");
            }
        }, "turbotorrent-v1-fallback").start();
        return true;
    }

    public String addMagnetOrUrl(String uri, String customSavePath, boolean sequential) throws Exception {
        String trimmed = uri == null ? "" : uri.trim();
        if (trimmed.toLowerCase(Locale.ROOT).startsWith("magnet:?")) {
            return addMagnet(trimmed, customSavePath, sequential);
        }
        if (trimmed.toLowerCase(Locale.ROOT).startsWith("http://")
                || trimmed.toLowerCase(Locale.ROOT).startsWith("https://")) {
            HttpURLConnection conn = (HttpURLConnection) new URL(trimmed).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            try (InputStream in = conn.getInputStream()) {
                byte[] bytes = readAll(in);
                return addTorrentBytes(bytes, customSavePath, sequential);
            }
        }
        throw new IllegalArgumentException("Enter a valid magnet:? link or http(s):// .torrent URL");
    }

    public String addMagnet(String magnetUri, String customSavePath, boolean sequential) throws Exception {
        AddTorrentParams params = AddTorrentParams.parseMagnetUri(magnetUri);
        String savePath = (customSavePath != null && !customSavePath.trim().isEmpty())
                ? customSavePath.trim()
                : getDownloadDir();
        File dir = new File(savePath);
        if (!dir.exists()) dir.mkdirs();
        params.setSavePath(savePath);

        torrent_flags_t flags = params.getFlags()
                .or_(TorrentFlags.AUTO_MANAGED)
                .and_(TorrentFlags.PAUSED.inv());
        if (sequential) {
            flags = flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD);
        }
        params.setFlags(flags);

        String ih = params.getInfoHashes().getBest().toHex().toLowerCase(Locale.ROOT);
        if (ih.isEmpty() || ih.replace("0", "").isEmpty()) {
            throw new IllegalArgumentException("Magnet link does not contain a valid info-hash");
        }

        synchronized (lock) {
            if (findHandle(ih) != null) return ih;

            if (prefs.getBoolean("auto_boost_trackers", true)) {
                List<String> trackers = new ArrayList<>(params.getTrackers());
                for (String tr : PUBLIC_TRACKERS) {
                    if (!trackers.contains(tr)) trackers.add(tr);
                }
                params.setTrackers(trackers);
            }

            JSONObject meta = new JSONObject();
            meta.put("info_hash", ih);
            meta.put("name", params.getName() != null && !params.getName().isEmpty() ? params.getName() : ih);
            meta.put("magnet_uri", magnetUri);
            meta.put("save_path", savePath);
            meta.put("sequential", sequential);
            meta.put("paused", false);
            meta.put("added_at", System.currentTimeMillis() / 1000L);
            metaStore.put(ih, meta);
            saveMeta(ih, meta);

            SessionHandle sh = new SessionHandle(sessionManager.swig());
            org.libtorrent4j.swig.error_code ec = new org.libtorrent4j.swig.error_code();
            sh.swig().add_torrent(params.swig(), ec);
            if (ec.value() != 0) {
                throw new IllegalStateException("Failed to add magnet: " + ec.message());
            }
            return ih;
        }
    }

    public String addTorrentBytes(byte[] data, String customSavePath, boolean sequential) throws Exception {
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("Empty .torrent file");
        }
        TorrentInfo ti = new TorrentInfo(data);
        String savePath = (customSavePath != null && !customSavePath.trim().isEmpty())
                ? customSavePath.trim()
                : getDownloadDir();
        File dir = new File(savePath);
        if (!dir.exists()) dir.mkdirs();

        String ih = ti.infoHashes().getBest().toHex().toLowerCase(Locale.ROOT);
        synchronized (lock) {
            if (findHandle(ih) != null) return ih;

            writeBytes(new File(torrentsDir, ih + ".torrent"), data);

            AddTorrentParams params = new AddTorrentParams();
            params.setTorrentInfo(ti);
            params.setSavePath(savePath);
            torrent_flags_t flags = params.getFlags()
                    .or_(TorrentFlags.AUTO_MANAGED)
                    .and_(TorrentFlags.PAUSED.inv());
            if (sequential) {
                flags = flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD);
            }
            params.setFlags(flags);

            JSONObject meta = new JSONObject();
            meta.put("info_hash", ih);
            meta.put("name", ti.name());
            meta.put("save_path", savePath);
            meta.put("is_private", ti.isPrivate());
            meta.put("piece_count", ti.numPieces());
            meta.put("sequential", sequential);
            meta.put("paused", false);
            meta.put("added_at", System.currentTimeMillis() / 1000L);
            metaStore.put(ih, meta);
            saveMeta(ih, meta);

            SessionHandle sh = new SessionHandle(sessionManager.swig());
            org.libtorrent4j.swig.error_code ec = new org.libtorrent4j.swig.error_code();
            TorrentHandle handle = new TorrentHandle(sh.swig().add_torrent(params.swig(), ec));
            if (ec.value() != 0) {
                throw new IllegalStateException("Failed to add torrent: " + ec.message());
            }
            if (prefs.getBoolean("auto_boost_trackers", true) && !ti.isPrivate()) {
                appendPublicTrackers(handle);
            }
            return ih;
        }
    }

    public void pauseTorrent(String ih) {
        synchronized (lock) {
            TorrentHandle h = findHandle(ih);
            if (h == null) return;
            h.unsetFlags(TorrentFlags.AUTO_MANAGED);
            h.pause();
            updateMetaFlag(ih, "paused", true);
        }
    }

    public void resumeTorrent(String ih) {
        synchronized (lock) {
            TorrentHandle h = findHandle(ih);
            if (h == null) return;
            errorStore.remove(ih.toLowerCase(Locale.ROOT));
            h.setFlags(TorrentFlags.AUTO_MANAGED);
            h.resume();
            updateMetaFlag(ih, "paused", false);
        }
    }

    public void setSequential(String ih, boolean enabled) {
        synchronized (lock) {
            TorrentHandle h = findHandle(ih);
            if (h == null) return;
            if (enabled) h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
            else h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD);
            updateMetaFlag(ih, "sequential", enabled);
        }
    }

    public JSONObject boostTrackers(String ih) throws Exception {
        synchronized (lock) {
            TorrentHandle h = findHandle(ih);
            JSONObject res = new JSONObject();
            if (h == null) throw new IllegalArgumentException("Torrent not found");
            TorrentInfo ti = h.torrentFile();
            if (ti != null && ti.isPrivate()) {
                res.put("added", 0);
                res.put("skipped", true);
                res.put("reason", "Private torrent: external trackers disabled");
                return res;
            }
            int added = appendPublicTrackers(h);
            res.put("added", added);
            res.put("skipped", false);
            return res;
        }
    }

    public void setFilePriority(String ih, int fileIndex, int prioVal) {
        synchronized (lock) {
            TorrentHandle h = findHandle(ih);
            if (h == null) return;
            Priority p = Priority.fromSwig(Math.max(0, Math.min(7, prioVal)));
            h.filePriority(fileIndex, p);
        }
    }

    public String[] getOpenLocationInfo(String ih) {
        synchronized (lock) {
            String key = ih == null ? "" : ih.toLowerCase(Locale.ROOT);
            JSONObject meta = metaStore.get(key);
            TorrentHandle h = findHandle(ih);
            String savePath = meta != null ? meta.optString("save_path", "") : "";
            if (savePath.isEmpty() && h != null) {
                try {
                    savePath = h.savePath();
                } catch (Throwable ignored) {
                }
            }
            if (savePath.isEmpty()) savePath = getDownloadDir();

            File base = new File(savePath);
            if (h != null) {
                try {
                    TorrentInfo ti = h.torrentFile();
                    if (ti != null) {
                        FileStorage fs = ti.files();
                        List<File> realFiles = new ArrayList<>();
                        for (int i = 0; i < fs.numFiles(); i++) {
                            if (fs.fileFlags(i).and_(FileStorage.FLAG_PAD_FILE).non_zero()) continue;
                            realFiles.add(new File(base, fs.filePath(i)));
                        }
                        if (realFiles.size() == 1 && realFiles.get(0).exists()) {
                            return new String[]{realFiles.get(0).getAbsolutePath(), base.getAbsolutePath()};
                        }
                        String name = ti.name();
                        if (name != null && !name.isEmpty()) {
                            File named = new File(base, name);
                            if (named.exists()) {
                                return new String[]{named.getAbsolutePath(), base.getAbsolutePath()};
                            }
                        }
                        if (!realFiles.isEmpty() && realFiles.get(0).exists()) {
                            return new String[]{realFiles.get(0).getAbsolutePath(), base.getAbsolutePath()};
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            return new String[]{base.getAbsolutePath(), base.getAbsolutePath()};
        }
    }

    public void removeTorrent(String ih, boolean deleteFiles) {
        synchronized (lock) {
            TorrentHandle h = findHandle(ih);
            String key = ih.toLowerCase(Locale.ROOT);
            JSONObject meta = metaStore.get(key);
            String savePath = meta != null ? meta.optString("save_path", "") : "";
            List<File> filesToDelete = new ArrayList<>();
            File torrentSubdir = null;

            if (h != null && deleteFiles) {
                try {
                    h.unsetFlags(TorrentFlags.AUTO_MANAGED);
                    h.pause();
                } catch (Throwable ignored) {
                }
                try {
                    if (savePath.isEmpty()) savePath = h.savePath();
                    TorrentInfo ti = h.torrentFile();
                    if (ti != null && !savePath.isEmpty()) {
                        FileStorage fs = ti.files();
                        for (int i = 0; i < fs.numFiles(); i++) {
                            filesToDelete.add(new File(savePath, fs.filePath(i)));
                        }
                        String name = ti.name();
                        if (fs.numFiles() > 1 && name != null && !name.isEmpty()) {
                            torrentSubdir = new File(savePath, name);
                        }
                    } else if (!savePath.isEmpty() && meta != null) {
                        String name = meta.optString("name", "");
                        if (!name.isEmpty() && !name.equals(key)) {
                            File maybe = new File(savePath, name);
                            if (maybe.isFile()) filesToDelete.add(maybe);
                            else if (maybe.isDirectory()) torrentSubdir = maybe;
                        }
                    }
                    if (!savePath.isEmpty()) {
                        filesToDelete.add(new File(savePath, "." + key + ".parts"));
                    }
                } catch (Throwable ignored) {
                }
            }

            if (h != null) {
                if (deleteFiles) {
                    sessionManager.remove(h, SessionHandle.DELETE_FILES.or_(SessionHandle.DELETE_PARTFILE));
                } else {
                    sessionManager.remove(h);
                }
            }

            metaStore.remove(key);
            errorStore.remove(key);
            new File(torrentsDir, key + ".json").delete();
            new File(torrentsDir, key + ".torrent").delete();
            new File(resumeDir, key + ".fastresume").delete();

            if (deleteFiles && (!filesToDelete.isEmpty() || torrentSubdir != null)) {
                final List<File> cleanupFiles = filesToDelete;
                final File cleanupDir = torrentSubdir;
                final File baseDir = savePath.isEmpty() ? null : new File(savePath);
                new Thread(() -> {
                    for (int attempt = 0; attempt < 6; attempt++) {
                        try {
                            Thread.sleep(250);
                        } catch (InterruptedException ignored) {
                        }
                        boolean anyLeft = false;
                        for (File f : cleanupFiles) {
                            try {
                                if (f.exists()) {
                                    if (!f.delete()) anyLeft = true;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        if (!anyLeft) break;
                    }
                    if (cleanupDir != null && cleanupDir.exists() && cleanupDir.isDirectory()) {
                        deleteEmptyDirs(cleanupDir, baseDir);
                    }
                    try {
                        List<String> paths = new ArrayList<>();
                        for (File f : cleanupFiles) paths.add(f.getAbsolutePath());
                        if (!paths.isEmpty()) {
                            MediaScannerConnection.scanFile(context, paths.toArray(new String[0]), null, null);
                        }
                    } catch (Throwable ignored) {
                    }
                }, "turbotorrent-delete-cleanup").start();
            }
        }
    }

    private void deleteEmptyDirs(File dir, File stopAt) {
        if (dir == null || !dir.isDirectory()) return;
        if (stopAt != null && dir.getAbsolutePath().equals(stopAt.getAbsolutePath())) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isDirectory()) deleteEmptyDirs(c, stopAt);
            }
        }
        children = dir.listFiles();
        if (children == null || children.length == 0) {
            dir.delete();
        }
    }

    public void updateSettings(JSONObject updates) {
        synchronized (lock) {
            SharedPreferences.Editor ed = prefs.edit();
            if (updates.has("download_dir")) {
                String dir = updates.optString("download_dir", "").trim();
                if (!dir.isEmpty()) {
                    File f = new File(dir);
                    if (f.exists() || f.mkdirs()) {
                        ed.putString("download_dir", dir);
                        ed.putBoolean("custom_download_dir_set", true);
                    }
                }
            }
            if (updates.has("profile")) ed.putString("profile", updates.optString("profile", "turbo"));
            if (updates.has("encryption")) ed.putString("encryption", updates.optString("encryption", "enabled"));
            if (updates.has("download_limit_kbps")) ed.putInt("download_limit_kbps", Math.max(0, updates.optInt("download_limit_kbps", 0)));
            if (updates.has("upload_limit_kbps")) ed.putInt("upload_limit_kbps", Math.max(0, updates.optInt("upload_limit_kbps", 0)));
            if (updates.has("listen_port")) {
                int p = Math.max(1024, Math.min(65535, updates.optInt("listen_port", 6881)));
                ed.putInt("listen_port", p);
            }
            if (updates.has("enable_dht")) ed.putBoolean("enable_dht", updates.optBoolean("enable_dht", true));
            if (updates.has("enable_lsd")) ed.putBoolean("enable_lsd", updates.optBoolean("enable_lsd", true));
            if (updates.has("enable_upnp")) ed.putBoolean("enable_upnp", updates.optBoolean("enable_upnp", true));
            if (updates.has("auto_boost_trackers")) ed.putBoolean("auto_boost_trackers", updates.optBoolean("auto_boost_trackers", true));
            if (updates.has("seed_after_complete")) ed.putBoolean("seed_after_complete", updates.optBoolean("seed_after_complete", true));
            ed.apply();

            if (started) {
                sessionManager.applySettings(buildSettingsPack());
            }
        }
    }

    public JSONObject getSnapshot() {
        synchronized (lock) {
            JSONObject root = new JSONObject();
            try {
                List<JSONObject> torrentList = new ArrayList<>();
                long totalDown = 0;
                long totalUp = 0;
                int activeCount = 0;

                if (started) {
                    SessionHandle sh = new SessionHandle(sessionManager.swig());
                    for (TorrentHandle h : sh.torrents()) {
                        if (h == null || !h.isValid()) continue;
                        JSONObject item = serializeStatus(h);
                        torrentList.add(item);
                        totalDown += item.getLong("download_rate");
                        totalUp += item.getLong("upload_rate");
                        String st = item.getString("state");
                        if (!item.getBoolean("paused") && ("downloading".equals(st) || "seeding".equals(st)
                                || "fetching_metadata".equals(st) || "checking".equals(st))) {
                            activeCount++;
                        }
                    }
                }

                torrentList.sort((a, b) -> Long.compare(b.optLong("added_at", 0), a.optLong("added_at", 0)));

                synchronized (speedHistory) {
                    speedHistory.addLast(new long[]{System.currentTimeMillis() / 1000L, totalDown, totalUp});
                    while (speedHistory.size() > 60) speedHistory.removeFirst();
                }

                JSONArray historyArr = new JSONArray();
                synchronized (speedHistory) {
                    for (long[] pt : speedHistory) {
                        JSONObject p = new JSONObject();
                        p.put("ts", pt[0]);
                        p.put("down", pt[1]);
                        p.put("up", pt[2]);
                        historyArr.put(p);
                    }
                }

                JSONObject global = new JSONObject();
                global.put("download_rate", totalDown);
                global.put("upload_rate", totalUp);
                global.put("dht_nodes", started ? sessionManager.dhtNodes() : 0);
                global.put("listen_port", prefs.getInt("listen_port", 6881));
                global.put("active_torrents", activeCount);
                global.put("total_torrents", torrentList.size());
                global.put("profile", prefs.getString("profile", "turbo"));
                global.put("has_public_storage", hasPublicDownloadsAccess());
                global.put("speed_history", historyArr);

                JSONArray torrentsArr = new JSONArray();
                for (JSONObject item : torrentList) torrentsArr.put(item);

                root.put("global", global);
                root.put("torrents", torrentsArr);
                root.put("settings", getSettingsJson());
            } catch (Throwable ignored) {
            }
            return root;
        }
    }

    public JSONObject getSettingsJson() {
        JSONObject s = new JSONObject();
        try {
            s.put("download_dir", getDownloadDir());
            s.put("profile", prefs.getString("profile", "turbo"));
            s.put("encryption", prefs.getString("encryption", "enabled"));
            s.put("download_limit_kbps", prefs.getInt("download_limit_kbps", 0));
            s.put("upload_limit_kbps", prefs.getInt("upload_limit_kbps", 0));
            s.put("listen_port", prefs.getInt("listen_port", 6881));
            s.put("enable_dht", prefs.getBoolean("enable_dht", true));
            s.put("enable_lsd", prefs.getBoolean("enable_lsd", true));
            s.put("enable_upnp", prefs.getBoolean("enable_upnp", true));
            s.put("auto_boost_trackers", prefs.getBoolean("auto_boost_trackers", true));
            s.put("seed_after_complete", prefs.getBoolean("seed_after_complete", true));
            s.put("has_public_storage", hasPublicDownloadsAccess());
        } catch (Exception ignored) {
        }
        return s;
    }

    public JSONObject getDetails(String ih) throws Exception {
        synchronized (lock) {
            TorrentHandle h = findHandle(ih);
            if (h == null) throw new IllegalArgumentException("Torrent not found");

        JSONObject root = new JSONObject();
        JSONObject summary = serializeStatus(h);
        TorrentStatus st = h.status(true);
        TorrentInfo ti = h.torrentFile();

        JSONArray filesArr = new JSONArray();
        if (ti != null) {
            FileStorage fs = ti.files();
            long[] fp = h.fileProgress();
            Priority[] prios = h.filePriorities();
            for (int i = 0; i < fs.numFiles(); i++) {
                if (fs.fileFlags(i).and_(FileStorage.FLAG_PAD_FILE).non_zero()) continue;
                long size = fs.fileSize(i);
                long done = (i < fp.length) ? fp[i] : 0L;
                int prio = (i < prios.length) ? prios[i].swig() : 4;
                JSONObject f = new JSONObject();
                f.put("index", i);
                f.put("path", fs.filePath(i));
                f.put("size", size);
                f.put("done", done);
                f.put("progress", size > 0 ? Math.round((done * 10000.0) / size) / 100.0 : 100.0);
                f.put("priority", prio);
                filesArr.put(f);
            }
        }

        JSONArray peersArr = new JSONArray();
        List<PeerInfo> peers = h.peerInfo();
        peers.sort((a, b) -> Integer.compare(b.downSpeed() + b.upSpeed(), a.downSpeed() + a.upSpeed()));
        int peerLimit = Math.min(80, peers.size());
        for (int i = 0; i < peerLimit; i++) {
            PeerInfo p = peers.get(i);
            JSONObject po = new JSONObject();
            po.put("address", p.ip());
            po.put("client", p.client() != null && !p.client().isEmpty() ? p.client() : "Unknown");
            po.put("down_rate", p.downSpeed());
            po.put("up_rate", p.upSpeed());
            po.put("progress", Math.round(p.progress() * 1000.0) / 10.0);
            po.put("connection", p.connectionType() != null && p.connectionType().name().contains("UTP") ? "uTP" : "TCP");
            peersArr.put(po);
        }

        JSONArray trackersArr = new JSONArray();
        for (AnnounceEntry tr : h.trackers()) {
            String msg = "";
            String status = "idle";
            for (AnnounceEndpoint ep : tr.endpoints()) {
                AnnounceInfohash aih = ep.infohashV1();
                if (aih != null) {
                    String m = aih.message();
                    if (m != null && !m.isEmpty()) msg = m;
                    if (aih.fails() > 0) status = "error";
                    else if (aih.isWorking()) status = "working";
                }
            }
            JSONObject to = new JSONObject();
            to.put("url", tr.url());
            to.put("tier", tr.tier());
            to.put("status", status);
            to.put("message", msg);
            trackersArr.put(to);
        }

        JSONArray pieceBins = new JSONArray();
        if (st.hasMetadata()) {
            PieceIndexBitfield bf = st.pieces();
            int total = bf.size();
            int bins = Math.min(120, total);
            if (total > 0) {
                double step = (double) total / bins;
                for (int i = 0; i < bins; i++) {
                    int start = (int) (i * step);
                    int end = Math.max(start + 1, (int) ((i + 1) * step));
                    int have = 0;
                    for (int k = start; k < end && k < total; k++) {
                        if (bf.getBit(k)) have++;
                    }
                    pieceBins.put(Math.round((have * 1000.0) / Math.max(1, end - start)) / 1000.0);
                }
            }
        }

        root.put("summary", summary);
        root.put("files", filesArr);
        root.put("peers", peersArr);
        root.put("trackers", trackersArr);
        root.put("piece_bins", pieceBins);
        root.put("piece_length", ti != null ? ti.pieceLength() : 0);
        return root;
        }
    }

    private JSONObject serializeStatus(TorrentHandle h) throws Exception {
        TorrentStatus st = h.status();
        String ih = infoHashStr(h);
        JSONObject meta = metaStore.getOrDefault(ih, new JSONObject());
        boolean isPaused = st.flags().and_(TorrentFlags.PAUSED).non_zero()
                && !st.flags().and_(TorrentFlags.AUTO_MANAGED).non_zero();
        String stateName = isPaused ? "paused" : mapState(st.state());

        long dlRate = st.downloadPayloadRate();
        long ulRate = st.uploadPayloadRate();
        long wanted = st.totalWanted();
        long done = st.totalWantedDone();
        long remaining = Math.max(0L, wanted - done);
        long totalDown = st.allTimeDownload();
        long totalUp = st.allTimeUpload();
        double ratio = totalDown > 0 ? Math.round((totalUp * 100.0) / totalDown) / 100.0 : 0.0;

        JSONObject o = new JSONObject();
        o.put("info_hash", ih);
        String name = st.name();
        if (name == null || name.isEmpty()) name = meta.optString("name", ih);
        o.put("name", name);
        o.put("state", stateName);
        o.put("paused", isPaused);
        o.put("progress", Math.round(st.progress() * 10000.0) / 100.0);
        o.put("download_rate", dlRate);
        o.put("upload_rate", ulRate);
        o.put("total_wanted", wanted);
        o.put("total_wanted_done", done);
        o.put("ratio", ratio);
        o.put("num_peers", st.numPeers());
        o.put("num_seeds", st.numSeeds());
        o.put("list_peers", st.listPeers());
        o.put("list_seeds", st.listSeeds());
        if (dlRate > 0 && remaining > 0) {
            o.put("eta_seconds", remaining / dlRate);
        } else {
            o.put("eta_seconds", JSONObject.NULL);
        }
        o.put("sequential", st.flags().and_(TorrentFlags.SEQUENTIAL_DOWNLOAD).non_zero());
        o.put("has_metadata", st.hasMetadata());
        o.put("is_private", meta.optBoolean("is_private", false));
        o.put("piece_count", meta.optInt("piece_count", 0));
        o.put("save_path", meta.optString("save_path", getDownloadDir()));
        o.put("added_at", meta.optLong("added_at", System.currentTimeMillis() / 1000L));
        o.put("error", errorStore.getOrDefault(ih, ""));
        return o;
    }

    private String mapState(TorrentStatus.State state) {
        if (state == null) return "unknown";
        switch (state) {
            case CHECKING_FILES: return "checking";
            case DOWNLOADING_METADATA: return "fetching_metadata";
            case DOWNLOADING: return "downloading";
            case FINISHED: return "finished";
            case SEEDING: return "seeding";
            case CHECKING_RESUME_DATA: return "checking_resume";
            default: return state.name().toLowerCase(Locale.ROOT);
        }
    }

    private int appendPublicTrackers(TorrentHandle h) {
        Set<String> existing = new HashSet<>();
        for (AnnounceEntry e : h.trackers()) {
            existing.add(e.url());
        }
        int added = 0;
        short tier = (short) existing.size();
        for (String url : PUBLIC_TRACKERS) {
            if (!existing.contains(url)) {
                AnnounceEntry ae = new AnnounceEntry(url);
                ae.tier(tier);
                h.addTracker(ae);
                existing.add(url);
                added++;
            }
        }
        if (added > 0) {
            try {
                h.forceReannounce();
                h.forceDHTAnnounce();
            } catch (Exception ignored) {
            }
        }
        return added;
    }

    private TorrentHandle findHandle(String ih) {
        if (!started || ih == null) return null;
        String target = ih.toLowerCase(Locale.ROOT).trim();
        SessionHandle sh = new SessionHandle(sessionManager.swig());
        for (TorrentHandle h : sh.torrents()) {
            if (h != null && h.isValid() && infoHashStr(h).equals(target)) {
                return h;
            }
        }
        return null;
    }

    private String infoHashStr(TorrentHandle h) {
        Sha1Hash ih = h.infoHash();
        return ih != null ? ih.toHex().toLowerCase(Locale.ROOT) : "";
    }

    private void updateMetaFlag(String ih, String key, boolean val) {
        String k = ih.toLowerCase(Locale.ROOT);
        JSONObject meta = metaStore.get(k);
        if (meta != null) {
            try {
                meta.put(key, val);
                saveMeta(k, meta);
            } catch (Exception ignored) {
            }
        }
    }

    private void saveMeta(String ih, JSONObject meta) {
        try {
            writeBytes(new File(torrentsDir, ih + ".json"), meta.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    public void shutdown() {
        synchronized (lock) {
            if (!started) return;
            try {
                SessionHandle sh = new SessionHandle(sessionManager.swig());
                for (TorrentHandle h : sh.torrents()) {
                    if (h != null && h.isValid() && h.status().hasMetadata()) {
                        h.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
                    }
                }
                Thread.sleep(400);
            } catch (Exception ignored) {
            }
            try {
                sessionManager.stop();
            } catch (Exception ignored) {
            }
            started = false;
        }
    }

    private static byte[] readBytes(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static void writeBytes(File f, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }
}
