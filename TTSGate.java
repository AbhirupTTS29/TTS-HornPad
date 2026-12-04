package com.n3vgames.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * TTS Trainz Simulator - leak-control gate (account login + owner approval + device binding).
 *
 *  - The game does not open until the player has logged in with a Firebase account (the same Firebase
 *    project as TTS Forge) AND the developer has approved that account (game_access/<uid>.status).
 *  - The first approved open on a phone binds that phone's id to the account.  The same account on any
 *    other phone is refused (a shared login does not work).
 *  - The developer's own account (game_access/<uid>.admin = true) always opens.
 *  - After one successful online open the phone may start the game offline for GRACE_DAYS.  Whenever the
 *    phone is online at start, the account is re-checked in the background: if the developer has blocked
 *    it (or the binding no longer matches) the game is shut again at once.

 *  - Login: "Sign in with Google" (system browser + loopback redirect + PKCE, exactly like TTS Forge) or
 *    email + password.  Both end in the same Firebase account (uid) -> the same game_access/<uid> record.
 *  - Plain HTTPS to the Firebase REST API - no Google Play Services.  The Firebase project values are NOT
 *    in this source: they are read from the APK asset tts_gate.cfg (two lines: api key, project id).
 *
 * Hooks (TTSHornPad): onActivityResumed(game) -> TTSGate.check(activity); returns false while the login
 * screen must stay in front.
 */
public final class TTSGate {

    static final int GRACE_DAYS = 7;
    static int POLL_MS = 20000;                 // dec3: pending accounts are asked again this often
    static final byte[] SESS_SECRET = "tts-trainz-gate-v1-1078783-keep".getBytes();

    // overridable for the host test only
    static String AUTH_BASE = "https://identitytoolkit.googleapis.com";
    static String TOKEN_BASE = "https://securetoken.googleapis.com";
    static String FS_BASE = "https://firestore.googleapis.com";
    static String GOOGLE_AUTH = "https://accounts.google.com/o/oauth2/v2/auth";
    static String GOOGLE_TOKEN = "https://oauth2.googleapis.com/token";
    static boolean PATCH_VIA_POST = false;      // host test: the JDK's HttpURLConnection has no PATCH

    static String fbKey = "", fbPid = "", gId = "", gSecret = "";   // from assets/tts_gate.cfg
    static boolean deviceMode = false;          // dec4: no-login edition - silent device check, no login screen
    static volatile boolean passed = false;     // the gate has been cleared in this process
    static volatile boolean rechecked = false;
    static volatile boolean showing = false;

    // ---------------------------------------------------------------- hook
    /** true = the game may run; false = the login screen is (being) shown in front. */
    public static boolean check(Activity game) {
        if (passed) return true;
        Context app = game.getApplicationContext();
        logCtx = app;
        loadConfig(app);
        if (deviceMode) return deviceCheck(game);
        if (offlineOk(app)) {
            passed = true;
            recheckAsync(game);
            return true;
        }
        show(game);
        return false;
    }

    /**
     * dec3: the login comes BEFORE the game is loaded - called when the launcher (trainzlauncher) is created.
     * A phone without a valid session gets the login screen now, while the app is still small: the browser of the
     * Google sign-in no longer pushes a fully loaded game out of memory (that killed the sign-in on some phones).
     * -> true = the launcher was closed; the login screen opens it again when the player is through.
     */
    public static boolean beforeLauncher(Activity launcher) {
        try {
            if (passed) return false;
            Context app = launcher.getApplicationContext();
            logCtx = app;
            loadConfig(app);
            if (deviceMode) { deviceSync(app, null); return false; }   // no login screen; the game's check decides
            if (offlineOk(app)) {
                passed = true;
                recheckAsync(launcher);
                return false;
            }
            glog("login needed before the game loads");
            Intent i = new Intent(launcher, GateActivity.class);
            i.putExtra("tts_next", launcher.getClass().getName());
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            launcher.startActivity(i);
            launcher.finish();
            return true;
        } catch (Throwable t) {
            glog("beforeLauncher: " + t);
            return false;                         // the game's own check (onResume) still keeps it shut
        }
    }

    static void show(Activity from) {
        try {
            Intent i = new Intent(from, GateActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            from.startActivity(i);          // singleTop + reorder: an open login screen is only brought forward
        } catch (Throwable t) {
            showing = false;
        }
    }

    static void loadConfig(Context c) {
        if (fbKey.length() > 0) return;
        try {
            InputStream in = c.getAssets().open("tts_gate.cfg");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String a = r.readLine(), b = r.readLine(), c2 = r.readLine(), d = r.readLine();
            r.close();
            if (a != null) fbKey = a.trim();
            if (b != null) fbPid = b.trim();
            if (c2 != null) gId = c2.trim();
            if (d != null) gSecret = d.trim();
            String e = r.readLine();                                  // dec4: "mode=device" = no-login edition
            deviceMode = e != null && e.trim().equals("mode=device");
        } catch (Throwable t) {
            // missing config -> the gate cannot verify anybody -> it stays shut (fail closed)
        }
    }

    static String deviceId(Context c) {
        String a = "";
        try { a = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ANDROID_ID); } catch (Throwable t) { }
        if (a == null) a = "";
        return sha(("ttstrainz|" + a).getBytes()).substring(0, 32);
    }

    // ---------------------------------------------------------------- the decision (pure logic, testable)
    static final int OK = 0, PENDING = 1, BLOCKED = 2, OTHER_DEVICE = 3, BAD_LOGIN = 4, NET = 5, ERR = 6, EXISTS = 7, WEAK = 8, NOCFG = 9;

    static final class Res {
        int code; String uid = "", refresh = "", msg = "";
        Res(int c, String m) { code = c; msg = m; }
    }

    static Res login(String email, String pass, boolean signup, String dev) {
        if (fbKey.length() == 0 || fbPid.length() == 0) return new Res(NOCFG, "This build is not configured.");
        String idToken, uid, refresh;
        try {
            JSONObject body = new JSONObject();
            body.put("email", email); body.put("password", pass); body.put("returnSecureToken", true);
            String ep = signup ? "accounts:signUp" : "accounts:signInWithPassword";
            JSONObject r = new JSONObject(http("POST", AUTH_BASE + "/v1/" + ep + "?key=" + fbKey, body.toString(), null));
            idToken = r.optString("idToken", ""); uid = r.optString("localId", ""); refresh = r.optString("refreshToken", "");
            if (idToken.length() == 0 || uid.length() == 0) return new Res(ERR, "Login failed.");
        } catch (HttpErr he) {
            if (he.code >= 500 || he.code == 429) return new Res(NET, "Server busy. Try again in a moment.");
            return authErr(he.body);
        } catch (Throwable t) {
            return new Res(NET, "No connection. Check your internet.");
        }
        Res r = access(uid, idToken, email, dev);
        r.uid = uid; r.refresh = refresh;
        return r;
    }

    // ---------------------------------------------------------------- Google sign-in (browser + loopback + PKCE)
    static final class GFlow {
        final String verifier, challenge, state;
        final ServerSocket ss;
        final int port;
        volatile boolean cancelled = false;
        String error = "";

        GFlow() throws Exception {
            SecureRandom rnd = new SecureRandom();
            byte[] v = new byte[64]; rnd.nextBytes(v);
            verifier = b64url(v);
            challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes("US-ASCII")));
            byte[] st = new byte[18]; rnd.nextBytes(st);
            state = b64url(st);
            ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));   // loopback only
            port = ss.getLocalPort();
        }

        String redirect() { return "http://127.0.0.1:" + port; }

        String url() throws Exception {
            return GOOGLE_AUTH + "?client_id=" + URLEncoder.encode(gId, "UTF-8")
                + "&redirect_uri=" + URLEncoder.encode(redirect(), "UTF-8")
                + "&response_type=code&scope=" + URLEncoder.encode("openid email profile", "UTF-8")
                + "&code_challenge=" + challenge + "&code_challenge_method=S256"
                + "&state=" + state + "&prompt=select_account";
        }

        void cancel() { cancelled = true; try { ss.close(); } catch (Throwable t) { } }

        /** blocks until the browser comes back with the code (or timeout / cancel); null = no code, see error */
        String waitCode(int seconds) {
            long end = System.currentTimeMillis() + seconds * 1000L;
            try {
                ss.setSoTimeout(1000);
                while (!cancelled && System.currentTimeMillis() < end) {
                    Socket c;
                    try { c = ss.accept(); } catch (java.net.SocketTimeoutException e) { continue; }
                    try {
                        c.setSoTimeout(3000);
                        String line = readLine(c.getInputStream());
                        // drain the headers
                        for (int i = 0; i < 64; i++) { String h = readLine(c.getInputStream()); if (h == null || h.length() == 0) break; }
                        String code = null, st = null, err = null;
                        if (line != null && line.startsWith("GET ")) {
                            int sp = line.indexOf(' ', 4);
                            String target = line.substring(4, sp < 0 ? line.length() : sp);
                            int q = target.indexOf('?');
                            if (q >= 0) {
                                for (String kv : target.substring(q + 1).split("&")) {
                                    int e = kv.indexOf('=');
                                    if (e < 0) continue;
                                    String k = kv.substring(0, e), v = URLDecoder.decode(kv.substring(e + 1), "UTF-8");
                                    if (k.equals("code")) code = v; else if (k.equals("state")) st = v; else if (k.equals("error")) err = v;
                                }
                            }
                        }
                        boolean mine = st != null && st.equals(state);     // anything else (favicon, strangers) is ignored
                        String page = mine ? (code != null ? "Sign-in complete. Go back to TTS Trainz Simulator."
                                                           : "Sign-in was cancelled. Go back to the game.")
                                           : "";
                        byte[] body = page.getBytes("UTF-8");
                        OutputStream o = c.getOutputStream();
                        o.write(("HTTP/1.1 " + (mine ? "200 OK" : "404 Not Found") + "\r\nContent-Type: text/plain; charset=utf-8\r\n"
                            + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
                        o.write(body); o.flush();
                        if (mine) {
                            if (code != null) return code;
                            error = err != null ? err : "cancelled";
                            return null;
                        }
                    } catch (Throwable t) {
                        // a broken connection: keep waiting
                    } finally {
                        try { c.close(); } catch (Throwable t) { }
                    }
                }
            } catch (Throwable t) {
                if (!cancelled) error = "server";
            } finally {
                try { ss.close(); } catch (Throwable t) { }
            }
            if (error.length() == 0) error = cancelled ? "cancelled" : "timeout";
            return null;
        }
    }

    static String readLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = in.read()) >= 0) {
            if (ch == '\n') break;
            if (ch != '\r') sb.append((char) ch);
            if (sb.length() > 4096) break;
        }
        return (ch < 0 && sb.length() == 0) ? null : sb.toString();
    }

    static String b64url(byte[] b) {
        final String A = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (; i + 2 < b.length; i += 3) {
            int n = ((b[i] & 255) << 16) | ((b[i + 1] & 255) << 8) | (b[i + 2] & 255);
            sb.append(A.charAt(n >> 18 & 63)).append(A.charAt(n >> 12 & 63)).append(A.charAt(n >> 6 & 63)).append(A.charAt(n & 63));
        }
        if (b.length - i == 1) {
            int n = (b[i] & 255) << 16;
            sb.append(A.charAt(n >> 18 & 63)).append(A.charAt(n >> 12 & 63));
        } else if (b.length - i == 2) {
            int n = ((b[i] & 255) << 16) | ((b[i + 1] & 255) << 8);
            sb.append(A.charAt(n >> 18 & 63)).append(A.charAt(n >> 12 & 63)).append(A.charAt(n >> 6 & 63));
        }
        return sb.toString();
    }

    /** the Google code -> Google id_token -> Firebase session -> the same access check as email login */
    static Res googleFinish(String code, GFlow f, String dev) {
        if (fbKey.length() == 0 || fbPid.length() == 0 || gId.length() == 0) return new Res(NOCFG, "Google sign-in is not configured.");
        try {
            String form = "code=" + URLEncoder.encode(code, "UTF-8") + "&client_id=" + URLEncoder.encode(gId, "UTF-8")
                + "&redirect_uri=" + URLEncoder.encode(f.redirect(), "UTF-8") + "&grant_type=authorization_code"
                + "&code_verifier=" + URLEncoder.encode(f.verifier, "UTF-8");
            if (gSecret.length() > 0) form += "&client_secret=" + URLEncoder.encode(gSecret, "UTF-8");
            JSONObject g = new JSONObject(httpForm(GOOGLE_TOKEN, form));
            String gid = g.optString("id_token", "");
            if (gid.length() == 0) return new Res(ERR, "Google did not return an id token.");
            JSONObject body = new JSONObject();
            body.put("postBody", "id_token=" + gid + "&providerId=google.com");
            body.put("requestUri", "http://localhost");
            body.put("returnSecureToken", true);
            body.put("returnIdpCredential", true);
            JSONObject r = new JSONObject(http("POST", AUTH_BASE + "/v1/accounts:signInWithIdp?key=" + fbKey, body.toString(), null));
            String idToken = r.optString("idToken", ""), uid = r.optString("localId", ""), refresh = r.optString("refreshToken", "");
            if (idToken.length() == 0 || uid.length() == 0) return new Res(ERR, "Firebase sign-in failed.");
            Res a = access(uid, idToken, r.optString("email", ""), dev);
            a.uid = uid; a.refresh = refresh;
            return a;
        } catch (HttpErr he) {
            glog("google token/idp http " + he.code + " " + shortErr(he.body));
            if (he.code >= 500 || he.code == 429) return new Res(NET, "Server busy. Try again in a moment.");
            return new Res(ERR, "Google sign-in failed (" + he.code + " " + shortErr(he.body) + ").");
        } catch (Throwable t) {
            return new Res(NET, "No connection. Check your internet.");
        }
    }

    /** background re-check with the saved refresh token; NET = could not tell (keep the grace period) */
    static Res recheck(String refresh, String dev) {
        try {
            String form = "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(refresh, "UTF-8");
            JSONObject r = new JSONObject(httpForm(TOKEN_BASE + "/v1/token?key=" + fbKey, form));
            String idToken = r.optString("id_token", ""), uid = r.optString("user_id", "");
            if (idToken.length() == 0 || uid.length() == 0) return new Res(ERR, "");
            Res a = access(uid, idToken, "", dev);
            a.uid = uid; a.refresh = r.optString("refresh_token", refresh);
            return a;
        } catch (HttpErr he) {
            // a revoked / deleted account answers 400 from the token endpoint
            if (he.code == 400) return new Res(BLOCKED, "Account no longer valid.");
            return new Res(NET, "");
        } catch (Throwable t) {
            return new Res(NET, "");
        }
    }

    static Res access(String uid, String idToken, String email, String dev) {
        try {
            String url = FS_BASE + "/v1/projects/" + fbPid + "/databases/(default)/documents/game_access/" + uid;
            JSONObject doc;
            try {
                doc = new JSONObject(http("GET", url, null, idToken));
            } catch (HttpErr he) {
                if (he.code == 404) {
                    if (email.length() > 0) register(url, idToken, email, dev);
                    return new Res(PENDING, "Request sent. Waiting for the developer to approve your access.");
                }
                throw he;
            }
            JSONObject f = doc.optJSONObject("fields");
            String status = fsStr(f, "status"), bound = fsStr(f, "device");
            glog("access: status=" + status + " bound=" + (bound.length() == 0 ? "-" : (bound.equals(dev) ? "this phone" : "other phone")));
            boolean admin = fsBool(f, "admin");
            if (admin) {
                if (bound.length() == 0) bind(url, idToken, dev);     // owner: works on any phone, binding is only informative
                return new Res(OK, "");
            }
            if ("blocked".equals(status)) return new Res(BLOCKED, "This account is blocked.");
            if (!"approved".equals(status)) return new Res(PENDING, "Waiting for the developer to approve your access.");
            if (bound.length() == 0) {
                int bc = bind(url, idToken, dev);
                // two phones can race the first bind: only the first PATCH wins, so READ IT BACK and compare
                JSONObject again = new JSONObject(http("GET", url, null, idToken));
                String now = fsStr(again.optJSONObject("fields"), "device");
                if (now.length() == 0) {
                    glog("bind refused (http " + bc + ")");
                    return new Res(ERR, "Approved, but this phone could not be saved (http " + bc
                        + "). Ask the developer to check the Firestore rules.");
                }
                if (!dev.equals(now)) return new Res(OTHER_DEVICE, "This account is already used on another device.");
            } else if (!bound.equals(dev)) {
                return new Res(OTHER_DEVICE, "This account is already used on another device.");
            }
            return new Res(OK, "");
        } catch (HttpErr he) {
            glog("access http " + he.code);
            if (he.code == 401 || he.code == 403) return new Res(ERR, "Access check was refused.");
            return new Res(NET, "No connection. Check your internet.");
        } catch (Throwable t) {
            glog("access: " + t);
            return new Res(NET, "No connection. Check your internet.");
        }
    }

    /** the access request: status pending + email + time, and (dec3) the requesting phone's id, so the developer
     *  sees which phone asked and that phone is bound as soon as he approves.  Firestore rules from before dec3
     *  refuse the extra field - then the request is sent again without it (the phone binds at the first open). */
    static void register(String docUrl, String idToken, String email, String dev) {
        String url = docUrl + "?currentDocument.exists=false&updateMask.fieldPaths=status"
            + "&updateMask.fieldPaths=email&updateMask.fieldPaths=at";
        try {
            JSONObject fields = new JSONObject();
            fields.put("status", strVal("pending"));
            fields.put("email", strVal(email));
            fields.put("at", intVal(System.currentTimeMillis() / 1000));
            if (dev != null && dev.length() > 0) {
                JSONObject f2 = new JSONObject(fields.toString()).put("device", strVal(dev));
                try {
                    http("PATCH", url + "&updateMask.fieldPaths=device", new JSONObject().put("fields", f2).toString(), idToken);
                    glog("request sent (with device)");
                    return;
                } catch (HttpErr he) {
                    glog("request with device refused (http " + he.code + "), sending without");
                }
            }
            http("PATCH", url, new JSONObject().put("fields", fields).toString(), idToken);
            glog("request sent");
        } catch (Throwable t) {
            glog("request failed: " + t);
        }
    }

    /** -> 200 when the phone id was written, else the http code (0 = no connection) */
    static int bind(String docUrl, String idToken, String dev) {
        try {
            JSONObject fields = new JSONObject().put("device", strVal(dev));
            http("PATCH", docUrl + "?updateMask.fieldPaths=device", new JSONObject().put("fields", fields).toString(), idToken);
            glog("phone bound");
            return 200;
        } catch (HttpErr he) {
            return he.code;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** dec3: a small log (codes only, no tokens / passwords) next to TTSOffline.log - TTSGate.log */
    static Context logCtx;
    static synchronized void glog(String m) {
        try {
            if (logCtx == null) return;
            java.io.File d = logCtx.getExternalFilesDir(null);
            if (d == null) return;
            java.io.File f = new java.io.File(d, "TTSGate.log");
            if (f.length() > 256 * 1024) f.delete();
            java.io.FileOutputStream o = new java.io.FileOutputStream(f, true);
            o.write((new java.util.Date() + "  " + m + "\n").getBytes("UTF-8"));
            o.close();
        } catch (Throwable ignore) { }
    }

    // ---------------------------------------------------------------- offline session (device-bound, signed)
    static void saveSession(Context c, String uid, String dev, String refresh) {
        try {
            long exp = System.currentTimeMillis() / 1000 + (long) GRACE_DAYS * 86400;
            String payload = uid + "|" + dev + "|" + exp;
            SharedPreferences.Editor e = c.getSharedPreferences("tts_gate", Context.MODE_PRIVATE).edit();
            e.putString("sess", payload + "|" + hmac(payload));
            if (refresh != null && refresh.length() > 0) e.putString("rt", refresh);
            e.apply();
        } catch (Throwable ignore) { }
    }

    static void clearSession(Context c) {
        try {
            c.getSharedPreferences("tts_gate", Context.MODE_PRIVATE).edit().putString("sess", "").putString("rt", "").apply();
        } catch (Throwable ignore) { }
    }

    static boolean offlineOk(Context c) {
        try {
            String s = c.getSharedPreferences("tts_gate", Context.MODE_PRIVATE).getString("sess", "");
            if (s == null || s.length() == 0) return false;
            int k = s.lastIndexOf('|');
            if (k < 0) return false;
            String payload = s.substring(0, k), mac = s.substring(k + 1);
            if (!hmac(payload).equals(mac)) return false;
            String[] p = payload.split("\\|");
            if (p.length != 3) return false;
            if (!p[1].equals(deviceId(c))) return false;
            return System.currentTimeMillis() / 1000 < Long.parseLong(p[2]);
        } catch (Throwable t) { return false; }
    }

    static void recheckAsync(final Activity game) {
        if (rechecked) return;
        rechecked = true;
        final Context app = game.getApplicationContext();
        new Thread(new Runnable() { public void run() {
            try {
                String rt = app.getSharedPreferences("tts_gate", Context.MODE_PRIVATE).getString("rt", "");
                if (rt == null || rt.length() == 0) return;
                Res r = recheck(rt, deviceId(app));
                if (r.code == OK) {
                    saveSession(app, r.uid, deviceId(app), r.refresh);          // renew the grace period
                } else if (r.code == BLOCKED || r.code == PENDING || r.code == OTHER_DEVICE) {
                    clearSession(app);                                            // revoked: shut the game again
                    passed = false;
                    game.runOnUiThread(new Runnable() { public void run() { show(game); } });
                }
            } catch (Throwable ignore) { }
        } }).start();
    }

    // ---------------------------------------------------------------- dec4: no-login edition (device check)
    // No account and no login screen.  On the first start the phone registers itself (Firebase anonymous sign-in)
    // in Firestore game_devices/<device id> with status "pending"; the owner sees every phone there and sets
    // status "blocked" (stops it) or "approved".  Anything but "blocked" plays.  The last answer is kept signed on
    // the phone; without any answer for 7 days the game asks for internet once.  Log lines only in TTSGate.log.
    static final long DEV_GRACE = 7L * 86400;
    static volatile boolean devSyncing = false;

    static String[] devCache(Context c) {                   // -> {status, time} or null
        try {
            String s = c.getSharedPreferences("tts_gate", Context.MODE_PRIVATE).getString("dsess", "");
            int k = s.lastIndexOf('|');
            if (k < 0) return null;
            String payload = s.substring(0, k);
            if (!hmac("dev|" + payload).equals(s.substring(k + 1))) return null;
            String[] p = payload.split("\\|");
            if (p.length != 3 || !p[0].equals(deviceId(c))) return null;
            return new String[] { p[1], p[2] };
        } catch (Throwable t) { return null; }
    }

    static void devSave(Context c, String status) {
        try {
            String payload = deviceId(c) + "|" + status + "|" + (System.currentTimeMillis() / 1000);
            c.getSharedPreferences("tts_gate", Context.MODE_PRIVATE).edit().putString("dsess", payload + "|" + hmac("dev|" + payload)).apply();
        } catch (Throwable ignore) { }
    }

    static boolean deviceCheck(final Activity game) {
        Context app = game.getApplicationContext();
        String[] c = devCache(app);
        long now = System.currentTimeMillis() / 1000;
        if (c != null && "blocked".equals(c[0])) { devStop(game, false); return false; }
        if (c == null) { devSave(app, "new"); c = devCache(app); }
        long t = 0;
        try { t = Long.parseLong(c[1]); } catch (Throwable ignore) { }
        deviceSync(app, game);
        if (c != null && now - t > DEV_GRACE && now > t) { devStop(game, true); return false; }
        passed = true;
        return true;
    }

    /** the blocked / offline note: a plain message, the game closes on OK */
    static void devStop(final Activity game, final boolean offline) {
        passed = false;
        game.runOnUiThread(new Runnable() { public void run() {
            try {
                new android.app.AlertDialog.Builder(game)
                    .setTitle("TTS Trainz Simulator")
                    .setMessage(offline ? "Connect to the internet once to continue, then open the game again."
                                        : "This copy of TTS Trainz Simulator cannot run on this device.")
                    .setCancelable(false)
                    .setPositiveButton("OK", new android.content.DialogInterface.OnClickListener() {
                        public void onClick(android.content.DialogInterface d, int w) {
                            try { game.finishAffinity(); } catch (Throwable ignore) { }
                            android.os.Process.killProcess(android.os.Process.myPid());
                        } })
                    .show();
            } catch (Throwable t) { android.os.Process.killProcess(android.os.Process.myPid()); }
        } });
    }

    static void deviceSync(final Context app, final Activity game) {
        if (devSyncing) return;
        devSyncing = true;
        logCtx = app;
        new Thread(new Runnable() { public void run() {
            try {
                String st = deviceStatus(app);
                if (st == null) return;                       // no answer (offline): keep the cached one
                devSave(app, st);
                glog("device: " + st);
                if ("blocked".equals(st) && game != null) devStop(game, false);
            } catch (Throwable t) {
                glog("device: " + t);
            } finally { devSyncing = false; }
        } }).start();
    }

    /** -> the status from Firestore ("pending" / "approved" / "blocked" / ...), null = no answer */
    static String deviceStatus(Context app) {
        try {
            if (fbKey.length() == 0 || fbPid.length() == 0) return null;
            SharedPreferences sp = app.getSharedPreferences("tts_gate", Context.MODE_PRIVATE);
            String rt = sp.getString("art", ""), idToken = "", uid = "";
            if (rt != null && rt.length() > 0) {
                try {
                    JSONObject r = new JSONObject(httpForm(TOKEN_BASE + "/v1/token?key=" + fbKey,
                        "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(rt, "UTF-8")));
                    idToken = r.optString("id_token", ""); uid = r.optString("user_id", "");
                    rt = r.optString("refresh_token", rt);
                } catch (HttpErr he) { if (he.code != 400) return null; idToken = ""; }
            }
            if (idToken.length() == 0) {                     // anonymous Firebase account for this phone
                JSONObject r = new JSONObject(http("POST", AUTH_BASE + "/v1/accounts:signUp?key=" + fbKey,
                    new JSONObject().put("returnSecureToken", true).toString(), null));
                idToken = r.optString("idToken", ""); uid = r.optString("localId", ""); rt = r.optString("refreshToken", "");
                if (idToken.length() == 0) return null;
            }
            sp.edit().putString("art", rt).apply();
            String dev = deviceId(app);
            String url = FS_BASE + "/v1/projects/" + fbPid + "/databases/(default)/documents/game_devices/" + dev;
            String model = (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).trim();
            if (model.length() > 60) model = model.substring(0, 60);
            long now = System.currentTimeMillis() / 1000;
            JSONObject doc;
            try {
                doc = new JSONObject(http("GET", url, null, idToken));
            } catch (HttpErr he) {
                if (he.code != 404) return null;
                JSONObject f = new JSONObject().put("status", strVal("pending")).put("model", strVal(model))
                    .put("uid", strVal(uid)).put("app", strVal("nologin")).put("at", intVal(now)).put("seen", intVal(now));
                http("PATCH", url + "?currentDocument.exists=false&updateMask.fieldPaths=status&updateMask.fieldPaths=model"
                    + "&updateMask.fieldPaths=uid&updateMask.fieldPaths=app&updateMask.fieldPaths=at&updateMask.fieldPaths=seen",
                    new JSONObject().put("fields", f).toString(), idToken);
                glog("device registered");
                return "pending";
            }
            String status = fsStr(doc.optJSONObject("fields"), "status");
            try {                                            // last seen (lets the owner see that the phone is in use)
                JSONObject f = new JSONObject().put("seen", intVal(now)).put("uid", strVal(uid)).put("model", strVal(model));
                http("PATCH", url + "?updateMask.fieldPaths=seen&updateMask.fieldPaths=uid&updateMask.fieldPaths=model",
                    new JSONObject().put("fields", f).toString(), idToken);
            } catch (Throwable ignore) { }
            return status.length() == 0 ? "pending" : status;
        } catch (HttpErr he) {
            glog("device http " + he.code);
            return null;
        } catch (Throwable t) {
            glog("device: " + t);
            return null;
        }
    }

    // ---------------------------------------------------------------- login screen
    public static final class GateActivity extends Activity {
        EditText email, pass;
        TextView status, devView;
        View loginBtn, signupBtn, googleBtn;
        String dev;
        GFlow flow;
        volatile String pendRefresh = "";          // dec3: a pending account is re-checked by itself
        volatile boolean polling = false, alive = true;
        String next = null;
        float density = 2f;
        boolean passShown = false;

        // dec3 look: dark card, gold accent (the game's colours)
        // TTS premium login (4 Dec 2026): navy glass card over the loading picture, saffron accent
        static final int BG_TOP = 0xFF101A2A, BG_BOT = 0xFF05080D, CARD = 0xDC0B1322, CARD_LINE = 0x33FFFFFF,
            FIELD = 0xC0060A12, FIELD_LINE = 0x40FFFFFF, GOLD = 0xFFFF9933, TEXT = 0xFFF1F4F8, MUTED = 0xFF9AA6B8,
            FAINT = 0xFF6E7A8C;
        android.animation.ValueAnimator kenBurns;

        int dp(float v) { return (int) (v * density + 0.5f); }

        static android.graphics.drawable.GradientDrawable round(int fill, int line, float radiusPx, int linePx) {
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setColor(fill);
            g.setCornerRadius(radiusPx);
            if (linePx > 0) g.setStroke(linePx, line);
            return g;
        }

        @SuppressWarnings("deprecation")
        static void bg(View v, android.graphics.drawable.Drawable d) {
            try { v.setBackgroundDrawable(d); } catch (Throwable t) { }
        }

        TextView text(String s, int color, float sp, boolean bold) {
            TextView t = new TextView(this);
            t.setText(s); t.setTextColor(color); t.setTextSize(sp);
            if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            return t;
        }

        LinearLayout.LayoutParams lp(int w, int h, int top) {
            LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(w, h);
            l.topMargin = top;
            return l;
        }

        /** a flat rounded button (TextView: same look on every Android version / skin) */
        TextView button(String label, int fill, int line, int textColor) {
            TextView b = text(label, textColor, 15f, true);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(12), 0, dp(12), 0);
            b.setClickable(true); b.setFocusable(true);
            bg(b, round(fill, line, dp(12), line == 0 ? 0 : dp(1)));
            return b;
        }

        boolean compact = false;                    // landscape: slimmer fields

        EditText field(String hint, int type) {
            EditText e = new EditText(this);
            e.setHint(hint);
            e.setSingleLine(true);
            e.setInputType(type);
            e.setTextColor(TEXT); e.setHintTextColor(FAINT); e.setTextSize(15f);
            e.setPadding(dp(14), dp(compact ? 10 : 12), dp(14), dp(compact ? 10 : 12));
            bg(e, null);
            return e;
        }

        /** a field inside a rounded box whose border turns gold while typing */
        LinearLayout box(final EditText e, View right) {
            final LinearLayout b = new LinearLayout(this);
            b.setOrientation(LinearLayout.HORIZONTAL);
            b.setGravity(Gravity.CENTER_VERTICAL);
            bg(b, round(FIELD, FIELD_LINE, dp(10), dp(1)));
            b.addView(e, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            if (right != null) b.addView(right);
            e.setOnFocusChangeListener(new View.OnFocusChangeListener() { public void onFocusChange(View v, boolean f) {
                bg(b, round(FIELD, f ? GOLD : FIELD_LINE, dp(10), dp(f ? 2 : 1)));
            } });
            return b;
        }

        /** dec3: the game logo from the APK (res/drawable/icon_trainz.png), else the launcher icon; null = text badge */
        View logoView() {
            try {
                android.graphics.drawable.Drawable d = null;
                int id = getResources().getIdentifier("icon_trainz", "drawable", getPackageName());
                if (id != 0) d = getResources().getDrawable(id);
                if (d == null) d = getPackageManager().getApplicationIcon(getPackageName());
                if (d == null) return null;
                android.widget.ImageView iv = new android.widget.ImageView(this);
                iv.setImageDrawable(d);
                iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                iv.setAdjustViewBounds(true);
                return iv;
            } catch (Throwable t) { return null; }
        }

        @Override protected void onCreate(Bundle b) {
            super.onCreate(b);
            dev = deviceId(this);
            logCtx = getApplicationContext();
            loadConfig(getApplicationContext());
            try { next = getIntent().getStringExtra("tts_next"); } catch (Throwable t) { next = null; }
            try { getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE); } catch (Throwable t) { }
            int sw = 0, sh = 0;
            try {
                android.util.DisplayMetrics m = getResources().getDisplayMetrics();
                density = m.density; sw = m.widthPixels; sh = m.heightPixels;
            } catch (Throwable t) { }
            boolean wide = sw > sh && sw > 0;                       // landscape: two columns, fits without scrolling
            compact = wide;
            final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT, WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;

            // ---- left: who we are + Google
            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            left.setGravity(Gravity.CENTER_HORIZONTAL);

            View logo = logoView();                                  // the game logo (icon_trainz), else the app icon
            int ls = dp(wide ? 60 : 84);
            if (logo != null) left.addView(logo, new LinearLayout.LayoutParams(ls, ls));
            else {
                TextView badge = text("TTS", 0xFF1A1200, 13f, true);
                badge.setGravity(Gravity.CENTER);
                bg(badge, round(GOLD, 0, dp(10), 0));
                left.addView(badge, new LinearLayout.LayoutParams(dp(52), dp(30)));
            }

            TextView title = text("TTS Trainz Simulator", TEXT, 22f, true);
            title.setGravity(Gravity.CENTER);
            try { title.setLetterSpacing(0.02f); } catch (Throwable t) { }
            left.addView(title, lp(WRAP, WRAP, dp(10)));
            LinearLayout tri = new LinearLayout(this);
            tri.setOrientation(LinearLayout.HORIZONTAL);
            int[] tc = { 0xFFFF9933, 0xFFF4F4F0, 0xFF1FA34A };
            for (int i = 0; i < 3; i++) {
                View seg = new View(this);
                bg(seg, round(tc[i], 0, dp(2), 0));
                LinearLayout.LayoutParams sl2 = new LinearLayout.LayoutParams(dp(34), dp(3));
                sl2.leftMargin = dp(2); sl2.rightMargin = dp(2);
                tri.addView(seg, sl2);
            }
            left.addView(tri, lp(WRAP, WRAP, dp(8)));
            TextView sub = text("Sign in to start the game", MUTED, 13.5f, false);
            sub.setGravity(Gravity.CENTER);
            left.addView(sub, lp(WRAP, WRAP, dp(2)));

            LinearLayout g = new LinearLayout(this);
            g.setOrientation(LinearLayout.HORIZONTAL);
            g.setGravity(Gravity.CENTER);
            g.setClickable(true); g.setFocusable(true);
            bg(g, round(0xFFFFFFFF, 0, dp(12), 0));
            TextView gG = text("G", 0xFF4285F4, 19f, true);
            g.addView(gG);
            TextView gT = text("   Continue with Google", 0xFF1F2328, 15f, true);
            g.addView(gT);
            googleBtn = g;
            left.addView(g, lp(MATCH, dp(48), dp(22)));

            TextView info = text("New accounts need the developer's approval.\nOne account plays on one phone.", FAINT, 12f, false);
            info.setGravity(Gravity.CENTER);
            left.addView(info, lp(WRAP, WRAP, dp(14)));

            devView = text("Device ID  " + dev + "\ntap to copy", FAINT, 11f, false);
            devView.setGravity(Gravity.CENTER);
            try { devView.setTypeface(android.graphics.Typeface.MONOSPACE); } catch (Throwable t) { }
            devView.setPadding(dp(8), dp(6), dp(8), dp(6));
            left.addView(devView, lp(WRAP, WRAP, dp(10)));

            // ---- right: email
            LinearLayout right = new LinearLayout(this);
            right.setOrientation(LinearLayout.VERTICAL);

            LinearLayout orRow = new LinearLayout(this);
            orRow.setOrientation(LinearLayout.HORIZONTAL);
            orRow.setGravity(Gravity.CENTER_VERTICAL);
            View l1 = new View(this); l1.setBackgroundColor(CARD_LINE);
            orRow.addView(l1, new LinearLayout.LayoutParams(0, dp(1), 1f));
            TextView or = text("  or with email  ", FAINT, 12f, false);
            orRow.addView(or);
            View l2 = new View(this); l2.setBackgroundColor(CARD_LINE);
            orRow.addView(l2, new LinearLayout.LayoutParams(0, dp(1), 1f));
            if (!wide) right.addView(orRow, lp(MATCH, WRAP, dp(18)));
            else {
                TextView eh = text("Email login", TEXT, 15f, true);
                right.addView(eh, lp(WRAP, WRAP, 0));
            }

            email = field("Email", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
            right.addView(box(email, null), lp(MATCH, WRAP, dp(wide ? 10 : 14)));

            pass = field("Password (6+ characters)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            final TextView eye = text("SHOW", MUTED, 11.5f, true);
            eye.setPadding(dp(12), dp(10), dp(14), dp(10));
            eye.setClickable(true);
            eye.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                passShown = !passShown;
                pass.setInputType(InputType.TYPE_CLASS_TEXT | (passShown ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                                                                          : InputType.TYPE_TEXT_VARIATION_PASSWORD));
                try { pass.setSelection(pass.getText().length()); } catch (Throwable t) { }
                eye.setText(passShown ? "HIDE" : "SHOW");
            } });
            right.addView(box(pass, eye), lp(MATCH, WRAP, dp(10)));

            loginBtn = button("Login", GOLD, 0, 0xFF1A1006);
            try {
                android.graphics.drawable.GradientDrawable lg = new android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, new int[] { 0xFFFFB061, 0xFFE8791A });
                lg.setCornerRadius(dp(12));
                bg(loginBtn, lg);
            } catch (Throwable t) { }
            right.addView(loginBtn, lp(MATCH, dp(48), dp(14)));
            signupBtn = button("Create account", 0x22FFFFFF, 0x55FFFFFF, TEXT);
            right.addView(signupBtn, lp(MATCH, dp(46), dp(10)));

            status = text("", MUTED, 13f, false);
            status.setGravity(Gravity.CENTER);
            status.setPadding(dp(12), dp(10), dp(12), dp(10));
            status.setVisibility(View.GONE);
            right.addView(status, lp(MATCH, WRAP, dp(14)));

            // ---- card
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            int cp = dp(wide ? 18 : 22);
            card.setPadding(cp, cp, cp, cp);
            bg(card, round(CARD, CARD_LINE, dp(22), dp(1)));
            if (wide) {
                card.addView(left, new LinearLayout.LayoutParams(0, WRAP, 1f));
                View sep = new View(this); sep.setBackgroundColor(CARD_LINE);
                LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(dp(1), MATCH);
                sl.leftMargin = dp(22); sl.rightMargin = dp(22);
                card.addView(sep, sl);
                card.addView(right, new LinearLayout.LayoutParams(0, WRAP, 1f));
            } else {
                card.addView(left, new LinearLayout.LayoutParams(MATCH, WRAP));
                card.addView(right, new LinearLayout.LayoutParams(MATCH, WRAP));
            }

            LinearLayout outer = new LinearLayout(this);
            outer.setOrientation(LinearLayout.VERTICAL);
            outer.setGravity(Gravity.CENTER);
            outer.setPadding(dp(16), dp(wide ? 8 : 16), dp(16), dp(wide ? 8 : 16));
            int maxW = wide ? dp(760) : dp(440);
            int cw = sw > 0 ? Math.min(sw - dp(32), maxW) : MATCH;
            outer.addView(card, new LinearLayout.LayoutParams(cw, WRAP));

            ScrollView sv = new ScrollView(this);
            sv.setFillViewport(true);
            sv.addView(outer);
            android.widget.FrameLayout root = new android.widget.FrameLayout(this);
            bg(root, new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, new int[] { BG_TOP, BG_BOT }));
            android.widget.ImageView pic = null;
            try {
                int bid = getResources().getIdentifier("bg_main", "drawable", getPackageName());
                if (bid != 0) {
                    pic = new android.widget.ImageView(this);
                    pic.setImageResource(bid);
                    pic.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                    root.addView(pic, new android.widget.FrameLayout.LayoutParams(MATCH, MATCH));
                }
            } catch (Throwable t) { pic = null; }
            View shade = new View(this);
            bg(shade, new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, new int[] { 0x99040810, 0x66040810, 0xD0040810 }));
            root.addView(shade, new android.widget.FrameLayout.LayoutParams(MATCH, MATCH));
            root.addView(sv, new android.widget.FrameLayout.LayoutParams(MATCH, MATCH));
            setContentView(root);
            // slow cinematic zoom on the picture (Ken Burns), back and forth
            if (pic != null) {
                final View pv = pic;
                try {
                    kenBurns = android.animation.ValueAnimator.ofFloat(0f, 1f);
                    kenBurns.setDuration(16000);
                    kenBurns.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                    kenBurns.setRepeatMode(android.animation.ValueAnimator.REVERSE);
                    kenBurns.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
                    kenBurns.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                        public void onAnimationUpdate(android.animation.ValueAnimator va) {
                            float f = (Float) va.getAnimatedValue();
                            float sc = 1.04f + 0.08f * f;
                            pv.setScaleX(sc);
                            pv.setScaleY(sc);
                            pv.setTranslationX(-pv.getWidth() * 0.025f * f);
                        }
                    });
                    kenBurns.start();
                } catch (Throwable t) { }
            }
            // the card comes up softly, the logo pops after it
            try {
                card.setAlpha(0f);
                card.setTranslationY(dp(28));
                card.animate().alpha(1f).translationY(0f).setDuration(650).setStartDelay(120)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f)).start();
                if (logo != null) {
                    logo.setScaleX(0.6f);
                    logo.setScaleY(0.6f);
                    logo.setAlpha(0f);
                    logo.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(700).setStartDelay(450)
                        .setInterpolator(new android.view.animation.OvershootInterpolator(1.6f)).start();
                }
            } catch (Throwable t) { }

            loginBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { go(false); } });
            signupBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { go(true); } });
            googleBtn.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { goGoogle(); } });
            devView.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Device ID", dev));
                    setStatus("Device ID copied.", true);
                } catch (Throwable t) { }
            } });
        }

        @Override public void onBackPressed() { finishAffinity(); }   // no way past the gate

        @Override protected void onDestroy() {
            alive = false;
            if (flow != null) flow.cancel();
            showing = false;
            try { if (kenBurns != null) kenBurns.cancel(); } catch (Throwable t) { }
            super.onDestroy();
        }

        @Override protected void onNewIntent(Intent i) {
            super.onNewIntent(i);
            try { String n = i.getStringExtra("tts_next"); if (n != null) next = n; } catch (Throwable t) { }
        }

        /** through the gate: back to the game behind, or (login before loading) open the launcher again */
        void proceed(String uid, String refresh) {
            saveSession(getApplicationContext(), uid, dev, refresh);
            passed = true;
            glog("gate passed");
            runOnUiThread(new Runnable() { public void run() {
                if (next != null) {
                    try {
                        Intent l = new Intent();
                        l.setClassName(getPackageName(), next);
                        l.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(l);
                    } catch (Throwable t) { glog("reopen launcher: " + t); }
                }
                finish();
            } });
        }

        /** dec3: waiting for approval - asks Firebase again every 20 s and opens by itself once approved */
        void pollPending(final String refresh) {
            pendRefresh = refresh == null ? "" : refresh;
            if (polling || pendRefresh.length() == 0) return;
            polling = true;
            new Thread(new Runnable() { public void run() {
                try {
                    for (int n = 0; alive && n < 90; n++) {              // 30 minutes
                        try { Thread.sleep(POLL_MS); } catch (InterruptedException e) { break; }
                        if (!alive || passed) break;
                        Res r = recheck(pendRefresh, dev);
                        if (r.refresh != null && r.refresh.length() > 0) pendRefresh = r.refresh;
                        if (r.code == OK) { proceed(r.uid, r.refresh); break; }
                        if (r.code == BLOCKED || r.code == OTHER_DEVICE || r.code == ERR) {
                            if (r.msg != null && r.msg.length() > 0) setStatus(r.msg, true);
                            if (r.code != ERR) break;
                        }
                    }
                } finally { polling = false; }
            } }).start();
        }

        void result(Res r) {
            if (r.code == OK) { proceed(r.uid, r.refresh); return; }
            glog("result " + r.code + " " + r.msg);
            if (r.code == PENDING) {
                setStatus(r.msg + "\nThis screen opens the game by itself once you are approved.", true);
                pollPending(r.refresh);
            } else {
                setStatus(r.msg, true);
            }
        }

        void setStatus(final String s, final boolean enable) {
            runOnUiThread(new Runnable() { public void run() {
                status.setText(s);
                status.setVisibility(s == null || s.length() == 0 ? View.GONE : View.VISIBLE);
                int[] c = tone(s);
                status.setTextColor(c[0]);
                bg(status, round(c[1], c[2], dp(10), dp(1)));
                loginBtn.setEnabled(enable); signupBtn.setEnabled(enable); googleBtn.setEnabled(true);
                loginBtn.setAlpha(enable ? 1f : 0.45f); signupBtn.setAlpha(enable ? 1f : 0.45f);
            } });
        }

        /** status colour: amber = waiting for approval, blue = working, green = done, red = a problem */
        static int[] tone(String s) {
            String l = s == null ? "" : s.toLowerCase(java.util.Locale.ROOT);
            if (l.contains("could not") || l.contains("failed") || l.contains("refused") || l.contains("blocked")
                || l.contains("another") || l.contains("wrong") || l.contains("invalid") || l.contains("timed out")
                || l.contains("cancelled") || l.contains("not configured") || l.contains("no internet"))
                return new int[] { 0xFFFF9A8F, 0x22E5484D, 0x66E5484D };
            if (l.contains("waiting") || l.contains("request sent") || l.contains("pending") || l.contains("approve"))
                return new int[] { 0xFFFFD27A, 0x22FFB020, 0x66FFB020 };
            if (l.endsWith("...") || l.contains("opening google") || l.contains("checking"))
                return new int[] { 0xFF9CC8FF, 0x1F4A90E2, 0x554A90E2 };
            if (l.contains("copied") || l.startsWith("welcome") || l.contains("approved!"))
                return new int[] { 0xFF8FE3A8, 0x1F2EB872, 0x552EB872 };
            return new int[] { 0xFFFF9A8F, 0x22E5484D, 0x66E5484D };
        }

        void goGoogle() {
            loadConfig(getApplicationContext());
            if (gId.length() == 0) { setStatus("Google sign-in is not configured in this build.", true); return; }
            try {
                if (flow != null) flow.cancel();                 // a second tap restarts cleanly
                final GFlow f = new GFlow();
                flow = f;
                setStatus("Opening Google... pick your account, then come back to the game.", true);
                final String u = f.url();
                new Thread(new Runnable() { public void run() {
                    String code = f.waitCode(300);
                    if (code == null) {
                        glog("google: no code (" + f.error + ")");
                        if (!"cancelled".equals(f.error) || flow == f) setStatus(googleMsg(f.error), true);
                        return;
                    }
                    try {                                         // pull the game back over the browser
                        Intent back = new Intent(GateActivity.this, GateActivity.class);
                        back.addFlags(0x10000000 | 0x20000 | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        startActivity(back);
                    } catch (Throwable ignore) { }
                    setStatus("Checking your access...", false);
                    result(googleFinish(code, f, dev));
                } }).start();
                glog("google: opening the browser");
                Intent v = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
                v.addCategory(Intent.CATEGORY_BROWSABLE);
                try {
                    startActivity(v);
                } catch (android.content.ActivityNotFoundException nf) {
                    // no default browser chosen / disabled: let the player pick one
                    startActivity(Intent.createChooser(new Intent(Intent.ACTION_VIEW, Uri.parse(u)), "Sign in with Google"));
                }
            } catch (Throwable t) {
                glog("google open: " + t);
                setStatus("Could not open the browser for Google sign-in.", true);
            }
        }

        String googleMsg(String e) {
            if ("timeout".equals(e)) return "Google sign-in timed out. Try again.";
            if ("cancelled".equals(e)) return "Google sign-in was cancelled.";
            if ("access_denied".equals(e)) return "Google refused this sign-in (access_denied). Try again, or use email - "
                + "if it keeps happening tell the developer (Google consent screen).";
            if ("server".equals(e)) return "Google sign-in could not wait for the answer. Try again.";
            return "Google sign-in failed.";
        }

        void go(final boolean signup) {
            final String em = email.getText().toString().trim();
            final String pw = pass.getText().toString();
            if (em.length() < 3 || pw.length() < 6) { setStatus("Enter your email and a password (6+ characters).", true); return; }
            setStatus(signup ? "Creating account..." : "Signing in...", false);
            new Thread(new Runnable() { public void run() {
                result(login(em, pw, signup, dev));          // OK: the game behind resumes / the launcher reopens
            } }).start();
        }
    }

    // ---------------------------------------------------------------- tiny HTTP + JSON helpers
    static final class HttpErr extends Exception { int code; String body; HttpErr(int c, String b) { code = c; body = b; } }

    static String httpForm(String url, String form) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000); con.setReadTimeout(20000);
        con.setRequestMethod("POST");
        con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        con.setDoOutput(true);
        OutputStream os = con.getOutputStream(); os.write(form.getBytes("UTF-8")); os.close();
        return finish(con);
    }

    static String http(String method, String url, String body, String bearer) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000); con.setReadTimeout(20000);
        if ("PATCH".equals(method) && PATCH_VIA_POST) {
            con.setRequestMethod("POST");
            con.setRequestProperty("X-HTTP-Method-Override", "PATCH");
        } else {
            con.setRequestMethod(method);
        }
        con.setRequestProperty("Content-Type", "application/json");
        if (bearer != null) con.setRequestProperty("Authorization", "Bearer " + bearer);
        if (body != null) {
            con.setDoOutput(true);
            OutputStream os = con.getOutputStream(); os.write(body.getBytes("UTF-8")); os.close();
        }
        return finish(con);
    }

    static String finish(HttpURLConnection con) throws Exception {
        int code = con.getResponseCode();
        InputStream in = code >= 400 ? con.getErrorStream() : con.getInputStream();
        String out = readAll(in);
        con.disconnect();
        if (code >= 400) throw new HttpErr(code, out);
        return out;
    }

    static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096]; int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toString("UTF-8");
    }

    static String shortErr(String body) {
        try {
            JSONObject j = new JSONObject(body);
            Object e = j.opt("error");
            if (e instanceof JSONObject) return ((JSONObject) e).optString("message", "");
            return String.valueOf(e == null ? "" : e) + (j.has("error_description") ? ": " + j.optString("error_description") : "");
        } catch (Throwable t) { return ""; }
    }

    static Res authErr(String body) {
        String m = "";
        try { m = new JSONObject(body).optJSONObject("error").optString("message", ""); } catch (Throwable t) { }
        if (m.contains("EMAIL_NOT_FOUND") || m.contains("INVALID_PASSWORD") || m.contains("INVALID_LOGIN"))
            return new Res(BAD_LOGIN, "Wrong email or password.");
        if (m.contains("EMAIL_EXISTS")) return new Res(EXISTS, "That email already has an account. Use Login.");
        if (m.contains("WEAK_PASSWORD")) return new Res(WEAK, "Password too weak (6+ characters).");
        if (m.contains("TOO_MANY_ATTEMPTS")) return new Res(ERR, "Too many tries. Wait a little.");
        if (m.contains("OPERATION_NOT_ALLOWED")) return new Res(ERR, "Email login is not enabled for this app.");
        return new Res(ERR, "Login failed.");
    }

    static JSONObject strVal(String s) { try { return new JSONObject().put("stringValue", s); } catch (Exception e) { return new JSONObject(); } }
    static JSONObject intVal(long v) { try { return new JSONObject().put("integerValue", String.valueOf(v)); } catch (Exception e) { return new JSONObject(); } }
    static String fsStr(JSONObject fields, String k) {
        if (fields == null) return "";
        JSONObject v = fields.optJSONObject(k);
        return v == null ? "" : v.optString("stringValue", "");
    }
    static boolean fsBool(JSONObject fields, String k) {
        if (fields == null) return false;
        JSONObject v = fields.optJSONObject(k);
        return v != null && v.optBoolean("booleanValue", false);
    }

    static String hex(byte[] h) {
        StringBuilder sb = new StringBuilder();
        for (byte x : h) sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return sb.toString();
    }
    static String sha(byte[] b) {
        try { return hex(MessageDigest.getInstance("SHA-256").digest(b)); }
        catch (Throwable t) { return "00000000000000000000000000000000"; }
    }
    static String hmac(String msg) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(SESS_SECRET, "HmacSHA256"));
            return hex(m.doFinal(msg.getBytes("UTF-8")));
        } catch (Throwable t) { return ""; }
    }
}
