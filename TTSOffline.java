package com.n3vgames.android;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

/**
 * TTS base (offline data, 3 Dec 2026): the game's data files (Base.ja, Data.ja, prebuilt.ja, builtin/*.ja) come
 * from inside the APK - no Trainz Land, no internet.
 *
 * The launcher's download root (resources.arsc) points to http://127.0.0.1:47801/ttsdat ; this class serves that
 * address from the APK assets tts_data/<file> (stored, not compressed).  The launcher's own download screen copies
 * them into TrainzResources like a normal download - one round, a few seconds.  Any request path that ends with a
 * known file name is answered (the launcher adds its version / texture type to the path); everything else is 404
 * (the launcher's redirect check then falls back to the root itself).
 *
 * Started from TTSHornPad.onCreate (the content provider starts before any activity, so the server is up before the
 * launcher checks its files).  Log: TTSOffline.log next to Trainz.log's folder (app external files).
 */
final class TTSOffline {
    static final int PORT = 47801;
    static final String DIR = "tts_data/";
    static volatile boolean started;
    static Context app;
    static File logFile;
    static final HashMap<String, Long> SIZE = new HashMap<>();
    static final List<String> NAMES = new ArrayList<>();

    private TTSOffline() {
    }

    static synchronized void start(Context c) {
        if (started || c == null) return;
        started = true;
        app = c.getApplicationContext();
        try {
            File ext = app.getExternalFilesDir(null);
            logFile = new File(ext != null ? ext : app.getFilesDir(), "TTSOffline.log");
        } catch (Throwable t) {
            logFile = new File(app.getFilesDir(), "TTSOffline.log");
        }
        try {
            readIndex();
        } catch (Throwable t) {
            log("index: " + t);
        }
        if (NAMES.isEmpty()) {
            log("no data files in this APK - offline data off");
            return;
        }
        try {
            dropOldRedirects();
        } catch (Throwable t) {
            log("redirects: " + t);
        }
        try {
            skipSizePrompt();
        } catch (Throwable t) {
            log("prompt: " + t);
        }
        try {
            pinDataDir();
        } catch (Throwable t) {
            log("dataDir: " + t);
        }
        // offline 2 (3 Dec): no download at all - the data files are copied out of the APK straight into
        // TrainzResources, so the launcher finds them and never shows its download screen
        installer = new Thread(new Runnable() {
            public void run() {
                installData();
            }
        }, "tts-offline-install");
        installer.start();
        Thread th = new Thread(new Runnable() {
            public void run() {
                serveLoop();
            }
        }, "tts-offline-data");
        th.setDaemon(true);
        th.start();
    }

    /** tts_data/index.txt: "<name>\t<size>" per line (written at APK build time) */
    static void readIndex() throws Exception {
        InputStream in = app.getAssets().open(DIR + "index.txt");
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        String l;
        while ((l = r.readLine()) != null) {
            l = l.trim();
            if (l.length() == 0 || l.startsWith("#")) continue;
            String[] p = l.split("\t");
            if (p.length < 2) continue;
            String n = p[0].trim();
            NAMES.add(n);
            SIZE.put(n, Long.parseLong(p[1].trim()));
        }
        r.close();
        // longest names first: "builtin/mobile-1.ja" is matched before a shorter name could be
        java.util.Collections.sort(NAMES, new java.util.Comparator<String>() {
            public int compare(String a, String b) {
                return b.length() - a.length();
            }
        });
    }

    /** an old redirect file to Trainz Land (remoteDataUrl.n3v) would win over our address: removed */
    static void dropOldRedirects() {
        List<File> dirs = new ArrayList<>();
        File ext = app.getExternalFilesDir(null);
        File fil = app.getFilesDir();
        if (ext != null) {
            dirs.add(ext);
            dirs.add(new File(ext, "data"));
            dirs.add(new File(ext, "TrainzResources"));
        }
        dirs.add(fil);
        dirs.add(new File(fil, "data"));
        dirs.add(new File(fil, "TrainzResources"));
        for (File d : dirs) {
            File f = new File(d, "remoteDataUrl.n3v");
            if (!f.isFile()) continue;
            String s = "";
            try {
                FileInputStream in = new FileInputStream(f);
                byte[] b = new byte[(int) Math.min(4096, f.length())];
                int n = in.read(b);
                in.close();
                if (n > 0) s = new String(b, 0, n, "ISO-8859-1");
            } catch (Exception ignored) {
            }
            if (!s.contains("127.0.0.1:" + PORT)) {
                boolean ok = f.delete();
                log("old redirect " + f + " (" + s.trim() + ") removed=" + ok);
            }
        }
    }

    // ------------------------------------------------------------------ offline 2: install the data files
    static volatile Thread installer;
    static volatile boolean installedNow;      // files were copied in this process (first start / repair)
    static volatile String installError;
    static volatile long instDone, instTotal;

    /**
     * dec3: the game activity (trainz.keks) writes NVApkPreferences on every start: dataDir =
     * /sdcard/Android/data/<pkg>/files.  On a fresh install the launcher runs BEFORE that and picks the internal
     * folder on its "first run" - the data then landed in one folder and the game looked in the other (the old
     * "downloads twice, black screen in between").  The same preferences are now written at process start, before
     * the launcher, so there is one data folder from the very first start; a stray copy we made in the internal
     * folder before is removed.
     */
    static void pinDataDir() {
        android.content.SharedPreferences p = app.getSharedPreferences("NVApkPreferences", 0);
        String want = "/sdcard/Android/data/" + app.getPackageName() + "/files";
        try {
            app.getExternalFilesDir(null);                  // makes sure the folder exists
        } catch (Throwable ignored) {
        }
        if (!p.contains("appInstalledExternal") || !want.equals(p.getString("dataDir", ""))) {
            p.edit().putBoolean("appDataExternal", false).putBoolean("appInstalledExternal", false)
                    .putString("dataDir", want).commit();
            log("data folder set to " + want + " (as the game sets it)");
        }
        // our own copy in the internal folder from an earlier build is not used by the game: free the space
        try {
            File in = new File(app.getFilesDir(), "TrainzResources");
            if (!new File(want).getCanonicalPath().equals(new File(app.getFilesDir().getAbsolutePath()).getCanonicalPath())) {
                long freed = 0;
                for (String n : NAMES) {
                    File f = new File(in, n);
                    Long k = SIZE.get(n);
                    if (f.isFile() && k != null && f.length() == k && f.delete()) freed += k;
                }
                if (freed > 0) log("removed the unused internal copy (" + (freed >> 20) + " MB)");
            }
        } catch (Throwable t) {
            log("cleanup: " + t);
        }
    }

    /** the folder the launcher calls STORAGE_DATA (NvAPKFileHelper.setContext: the saved dataDir, else on a first
     *  run the app's external files folder when the app is installed on external storage, else the internal one) */
    static File storageData() {
        try {
            android.content.SharedPreferences p = app.getSharedPreferences("NVApkPreferences", 0);
            String d = p.getString("dataDir", null);
            if (d != null && d.startsWith("/")) return new File(d);
        } catch (Throwable ignored) {
        }
        boolean extInstall = (app.getApplicationInfo().flags & 0x40000) != 0;   // FLAG_EXTERNAL_STORAGE
        boolean mounted = "mounted".equals(android.os.Environment.getExternalStorageState());
        if (extInstall && mounted) {
            File e = app.getExternalFilesDir(null);
            if (e != null) return e;
        }
        return app.getFilesDir();
    }

    /** the launcher's own check: the file is there and its archive version can be read */
    static boolean fileOk(File f) {
        if (!f.isFile() || f.length() < 1024) return false;
        try {
            Class<?> c = Class.forName("com.n3vgames.android.N3vJetArchive");
            Object ja = c.getConstructor(File.class).newInstance(f);
            Object v = c.getMethod("readFileVersion").invoke(ja);
            return !(v instanceof Integer) || ((Integer) v) >= 0;
        } catch (Throwable t) {
            return true;                               // cannot ask - the file exists, the launcher decides
        }
    }

    static void installData() {
        long t0 = System.currentTimeMillis();
        try {
            File res = new File(storageData(), "TrainzResources");
            List<String> need = new ArrayList<>();
            long bytes = 0;
            for (String n : NAMES) {
                if (!fileOk(new File(res, n))) {
                    need.add(n);
                    Long k = SIZE.get(n);
                    bytes += k != null ? k : 0;
                }
            }
            if (need.isEmpty()) {
                log("data files: all " + NAMES.size() + " in " + res);
                return;
            }
            res.mkdirs();
            long free = res.getUsableSpace();
            log("installing " + need.size() + " data file(s), " + (bytes >> 20) + " MB, into " + res + " (free "
                    + (free >> 20) + " MB)");
            if (free > 0 && free < bytes + (40L << 20)) {
                installError = "not enough free space (" + (bytes >> 20) + " MB needed)";
                log(installError);
                return;
            }
            instTotal = bytes;
            byte[] b = new byte[1 << 20];
            for (String n : need) {
                File dst = new File(res, n);
                File tmp = new File(res, n + ".ttstmp");
                File par = dst.getParentFile();
                if (par != null) par.mkdirs();
                InputStream in = null;
                AssetFileDescriptor fd = null;
                try {
                    try {
                        fd = app.getAssets().openFd(DIR + n);
                        in = fd.createInputStream();
                    } catch (Exception e) {
                        in = app.getAssets().open(DIR + n, AssetManager.ACCESS_STREAMING);
                    }
                    OutputStream o = new java.io.BufferedOutputStream(new FileOutputStream(tmp), 1 << 20);
                    int r;
                    long one = 0;
                    while ((r = in.read(b)) > 0) {
                        o.write(b, 0, r);
                        one += r;
                        instDone += r;
                    }
                    o.close();
                    Long want = SIZE.get(n);
                    if (want != null && one != want) throw new java.io.IOException("short copy " + one + "/" + want);
                    if (dst.exists()) dst.delete();
                    if (!tmp.renameTo(dst)) throw new java.io.IOException("rename failed");
                    installedNow = true;
                    log("installed " + n + " (" + one + " bytes)");
                } finally {
                    try {
                        if (in != null) in.close();
                    } catch (Exception ignored) {
                    }
                    try {
                        if (fd != null) fd.close();
                    } catch (Exception ignored) {
                    }
                    if (tmp.exists()) tmp.delete();
                }
            }
            log("data installed in " + (System.currentTimeMillis() - t0) + " ms");
        } catch (Throwable t) {
            installError = String.valueOf(t);
            log("install: " + t);
        }
    }

    /** the launcher's "needs to download N MB" question is skipped (it is a local copy, not a download) */
    static void skipSizePrompt() throws Exception {
        int vc = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionCode;
        android.content.SharedPreferences p = app.getSharedPreferences("N3VDownloadActivityPreferences", 0);
        if (p.getInt("UserOKVersion", 0) != vc) p.edit().putInt("UserOKVersion", vc).commit();
    }

    /**
     * Called from TTSHornPad when the launcher (trainzlauncher) is created, before its onResume checks the files:
     * waits for the copy (it began when the app process started, during the TTS start screen).  When files were
     * copied now, the TTS start screen is run once more so the TTS effects are put into the fresh files before the
     * game opens - the launcher itself is closed and opened again by that screen.  -> true = launcher was closed
     */
    static boolean beforeLauncher(android.app.Activity a) {
        Thread th = installer;
        if (th != null && th.isAlive()) {
            try {
                th.join(400);                              // the check alone (files already there) is quick
            } catch (InterruptedException ignored) {
            }
        }
        if (th != null && th.isAlive()) {
            log("launcher waits for the data copy ...");
            try {
                android.widget.Toast.makeText(a, "Installing game data (first start) ...",
                        android.widget.Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
            try {
                th.join(120000);
            } catch (InterruptedException ignored) {
            }
        }
        if (installError != null) {
            try {
                android.widget.Toast.makeText(a, "Game data: " + installError, android.widget.Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
        }
        if (installedNow) {
            installedNow = false;
            try {
                android.content.Intent i = new android.content.Intent();
                i.setClassName(a.getPackageName(), "com.n3vgames.android.TTSPrepActivity");
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK);
                a.startActivity(i);
                a.finish();
                log("data ready - the TTS start screen runs again (effects), then the game");
                return true;
            } catch (Throwable t) {
                log("restart: " + t);
            }
        }
        return false;
    }

    static void serveLoop() {
        ServerSocket ss = null;
        for (int attempt = 0; attempt < 20 && ss == null; attempt++) {
            try {
                ss = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"));
                ss.setReuseAddress(true);
            } catch (Exception e) {
                log("bind " + PORT + ": " + e);
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                }
            }
        }
        if (ss == null) return;
        log("data server up on http://127.0.0.1:" + PORT + " (" + NAMES.size() + " files in the APK)");
        while (true) {
            try {
                final Socket s = ss.accept();
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        serve(s);
                    }
                }, "tts-offline-req");
                t.setDaemon(true);
                t.start();
            } catch (Throwable e) {
                log("accept: " + e);
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    static String readLine(InputStream in) throws Exception {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) break;
        }
        if (c < 0 && b.length() == 0) return null;
        return b.toString();
    }

    static void reply(OutputStream o, int code, long len) throws Exception {
        String h = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + (len >= 0 ? "Content-Length: " + len + "\r\n" : "Content-Length: 0\r\n")
                + "Connection: close\r\n\r\n";
        o.write(h.getBytes("ISO-8859-1"));
    }

    /** the known data file a request path asks for ("/ttsdat//57908/ETC1/builtin/mobile-1.ja" -> builtin/mobile-1.ja) */
    static String match(String path) {
        String p = path.replace('\\', '/').toLowerCase(Locale.US);
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        while (p.contains("//")) p = p.replace("//", "/");
        for (String n : NAMES) {
            String ln = n.toLowerCase(Locale.US);
            if (p.equals("/" + ln) || p.endsWith("/" + ln)) return n;
        }
        return null;
    }

    static void serve(Socket s) {
        try {
            s.setSoTimeout(30000);
            InputStream in = s.getInputStream();
            String first = readLine(in);
            if (first == null) {
                s.close();
                return;
            }
            String l;
            while ((l = readLine(in)) != null && l.length() > 0) {
                // headers: not needed (the launcher resumes by skipping on its side)
            }
            String[] p = first.split(" ");
            String method = p.length > 0 ? p[0] : "GET";
            String path = p.length > 1 ? p[1] : "/";
            OutputStream o = s.getOutputStream();
            String name = match(path);
            if (name == null) {
                reply(o, 404, 0);
                log("404 " + path);
                o.flush();
                s.close();
                return;
            }
            AssetManager am = app.getAssets();
            long len = -1;
            InputStream data = null;
            AssetFileDescriptor fd = null;
            try {
                fd = am.openFd(DIR + name);               // stored entry: real length, no inflating
                len = fd.getLength();
                data = fd.createInputStream();
            } catch (Exception e) {
                Long k = SIZE.get(name);
                len = k != null ? k : -1;
                data = am.open(DIR + name, AssetManager.ACCESS_STREAMING);
            }
            reply(o, 200, len);
            long sent = 0;
            if (!method.equalsIgnoreCase("HEAD")) {
                byte[] b = new byte[65536];
                int n;
                while ((n = data.read(b)) > 0) {
                    o.write(b, 0, n);
                    sent += n;
                }
            }
            o.flush();
            try {
                data.close();
            } catch (Exception ignored) {
            }
            if (fd != null) try {
                fd.close();
            } catch (Exception ignored) {
            }
            log(method + " " + name + " " + sent + "/" + len + " bytes");
            s.close();
        } catch (Throwable t) {
            log("request: " + t);
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    static synchronized void log(String m) {
        try {
            if (logFile == null) return;
            if (logFile.length() > 512 * 1024) logFile.delete();
            FileOutputStream f = new FileOutputStream(logFile, true);
            f.write((new java.util.Date() + "  " + m + "\n").getBytes("UTF-8"));
            f.close();
        } catch (Throwable ignored) {
        }
    }
}
