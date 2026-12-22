package com.dentsu.qr;

import android.Manifest;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.media.MediaScannerConnection;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

import androidx.activity.result.ActivityResult;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.HttpURLConnection;
import java.net.URL;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plugin natif dentsu-qr.
 *  - getConnectedWifi : nom (SSID) du Wi-Fi actuellement connecté.
 *  - getPassword      : mot de passe du réseau, uniquement si le téléphone est rooté
 *                       (sinon chaîne vide → l'app le demande à l'utilisateur).
 *  - saveImage        : enregistre l'image PNG du QR code dans la galerie.
 */
@CapacitorPlugin(
    name = "WifiQr",
    permissions = {
        @Permission(
            alias = "location",
            strings = { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }
        ),
        @Permission(
            alias = "camera",
            strings = { Manifest.permission.CAMERA }
        )
    }
)
public class WifiQrPlugin extends Plugin {

    private static final String[] ROOT_CONFIG_FILES = {
        "/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml",
        "/data/misc/wifi/WifiConfigStore.xml",
        "/data/misc/wifi/wpa_supplicant.conf"
    };

    /* ------------------------------------------------------------------ */
    /* Wi-Fi connecté                                                      */
    /* ------------------------------------------------------------------ */

    private boolean hasLocationPermission() {
        return getPermissionState("location") == PermissionState.GRANTED;
    }

    @PluginMethod
    public void getConnectedWifi(PluginCall call) {
        if (!hasLocationPermission()) {
            requestPermissionForAlias("location", call, "locationPermsCallback");
            return;
        }
        call.resolve(readWifi());
    }

    @PermissionCallback
    private void locationPermsCallback(PluginCall call) {
        if (!hasLocationPermission()) {
            call.resolve(fail("permission"));
            return;
        }
        call.resolve(readWifi());
    }

    private JSObject fail(String reason) {
        JSObject res = new JSObject();
        res.put("connected", false);
        res.put("reason", reason);
        res.put("sdk", Build.VERSION.SDK_INT);
        return res;
    }

    private JSObject readWifi() {
        Context ctx = getContext();
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return fail("unavailable");
            if (!wm.isWifiEnabled()) return fail("wifi_off");

            // Sans localisation active, Android masque le SSID.
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            boolean locOn = false;
            if (lm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    locOn = lm.isLocationEnabled();
                } else {
                    locOn = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                        || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
                }
            }
            if (!locOn) return fail("location_off");

            boolean onWifi = false;
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network n = cm.getActiveNetwork();
                if (n != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                    onWifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                }
            }

            String ssid = null;
            WifiInfo info = wm.getConnectionInfo();
            if (info != null) {
                String raw = info.getSSID();
                if (raw != null) {
                    raw = raw.trim();
                    if (raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
                        raw = raw.substring(1, raw.length() - 1);
                    }
                    if (!raw.isEmpty() && !raw.equals("<unknown ssid>") && !raw.equalsIgnoreCase("0x")) {
                        ssid = raw;
                    }
                }
            }
            if (ssid == null) return fail(onWifi ? "no_wifi" : "no_wifi");

            JSObject res = new JSObject();
            res.put("connected", true);
            res.put("ssid", ssid);
            res.put("sdk", Build.VERSION.SDK_INT);
            return res;
        } catch (Exception e) {
            return fail("unavailable");
        }
    }

    /* ------------------------------------------------------------------ */
    /* Récupération automatique du QR « Partager le Wi-Fi » d'Android      */
    /* ------------------------------------------------------------------ */

    /**
     * Demande l'accord Android pour lire l'écran, démarre QrCaptureService puis ouvre
     * les réglages Wi-Fi. Dès que le QR « Partager » est affiché, le service le lit
     * et ramène l'utilisateur dans dentsu-qr avec le QR prêt.
     */
    @PluginMethod
    public void captureSystemQr(PluginCall call) {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getContext()
                .getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                JSObject r = new JSObject();
                r.put("started", false);
                r.put("reason", "unavailable");
                call.resolve(r);
                return;
            }
            // Android 14+ : demande la capture de TOUT l'écran (sans le choix « Unique l'appli »,
            // qui empêcherait de lire le QR affiché dans les réglages Wi-Fi).
            Intent captureIntent;
            if (Build.VERSION.SDK_INT >= 34) {
                captureIntent = mpm.createScreenCaptureIntent(
                    android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay());
            } else {
                captureIntent = mpm.createScreenCaptureIntent();
            }
            startActivityForResult(call, captureIntent, "onCaptureConsent");
        } catch (Throwable t) {
            JSObject r = new JSObject();
            r.put("started", false);
            r.put("reason", "unavailable");
            call.resolve(r);
        }
    }

    @ActivityCallback
    private void onCaptureConsent(PluginCall call, ActivityResult result) {
        if (call == null) return;
        JSObject res = new JSObject();
        if (result == null || result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) {
            res.put("started", false);
            res.put("reason", "denied");
            call.resolve(res);
            return;
        }
        try {
            Intent svc = new Intent(getContext(), QrCaptureService.class);
            svc.putExtra(QrCaptureService.EXTRA_RESULT_CODE, result.getResultCode());
            svc.putExtra(QrCaptureService.EXTRA_RESULT_DATA, result.getData());
            ContextCompat.startForegroundService(getContext(), svc);
            // Ouvre directement les réglages Wi-Fi : il ne reste qu'à toucher le réseau puis « Partager ».
            Intent wi = new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS);
            wi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(wi);
            res.put("started", true);
        } catch (Throwable t) {
            res.put("started", false);
            res.put("reason", "error");
        }
        call.resolve(res);
    }

    /** Renvoie (et efface) le QR Wi-Fi lu automatiquement par QrCaptureService. */
    @PluginMethod
    public void getPendingSystemQr(PluginCall call) {
        JSObject res = new JSObject();
        String payload = takePendingSystemQr();
        res.put("payload", payload);
        res.put("timeout", payload == null && takePendingTimeout());
        call.resolve(res);
    }

    /** Arrête la lecture automatique en cours. */
    @PluginMethod
    public void stopSystemQr(PluginCall call) {
        try {
            getContext().stopService(new Intent(getContext(), QrCaptureService.class));
        } catch (Throwable ignored) {
        }
        call.resolve();
    }

    private String peekPendingSystemQr() {
        try {
            SharedPreferences sp = getContext().getSharedPreferences(QrCaptureService.PREFS, Context.MODE_PRIVATE);
            return sp.getString(QrCaptureService.KEY_PAYLOAD, null);
        } catch (Throwable t) {
            return null;
        }
    }

    private String takePendingSystemQr() {
        try {
            SharedPreferences sp = getContext().getSharedPreferences(QrCaptureService.PREFS, Context.MODE_PRIVATE);
            String p = sp.getString(QrCaptureService.KEY_PAYLOAD, null);
            if (p != null) {
                sp.edit().remove(QrCaptureService.KEY_PAYLOAD).remove(QrCaptureService.KEY_STATUS).apply();
            }
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean isTimeoutPending() {
        try {
            SharedPreferences sp = getContext().getSharedPreferences(QrCaptureService.PREFS, Context.MODE_PRIVATE);
            return QrCaptureService.STATUS_TIMEOUT.equals(sp.getString(QrCaptureService.KEY_STATUS, null));
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean takePendingTimeout() {
        try {
            SharedPreferences sp = getContext().getSharedPreferences(QrCaptureService.PREFS, Context.MODE_PRIVATE);
            boolean to = QrCaptureService.STATUS_TIMEOUT.equals(sp.getString(QrCaptureService.KEY_STATUS, null));
            if (to) sp.edit().remove(QrCaptureService.KEY_STATUS).remove(QrCaptureService.KEY_PAYLOAD).apply();
            return to;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        try {
            String p = peekPendingSystemQr();
            boolean to = isTimeoutPending();
            if (p != null || to) {
                JSObject ev = new JSObject();
                ev.put("payload", p);
                ev.put("timeout", to);
                notifyListeners("systemQr", ev);
            }
        } catch (Throwable ignored) {
        }
    }

    /* ------------------------------------------------------------------ */
    /* Scanner de QR code avec l'appareil photo                            */
    /* ------------------------------------------------------------------ */

    /** Ouvre le scanner caméra (lit n'importe quel QR) et renvoie son contenu. */
    @PluginMethod
    public void scanQrWithCamera(PluginCall call) {
        if (getPermissionState("camera") != PermissionState.GRANTED) {
            requestPermissionForAlias("camera", call, "cameraPermsCallback");
            return;
        }
        launchScanner(call);
    }

    @PermissionCallback
    private void cameraPermsCallback(PluginCall call) {
        if (call == null) return;
        if (getPermissionState("camera") != PermissionState.GRANTED) {
            JSObject r = new JSObject();
            r.put("cancelled", true);
            r.put("reason", "permission");
            call.resolve(r);
            return;
        }
        launchScanner(call);
    }

    private void launchScanner(PluginCall call) {
        try {
            Intent i = new Intent(getContext(), QrScannerActivity.class);
            startActivityForResult(call, i, "onScanResult");
        } catch (Throwable t) {
            JSObject r = new JSObject();
            r.put("cancelled", true);
            r.put("reason", "unavailable");
            call.resolve(r);
        }
    }

    @ActivityCallback
    private void onScanResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        JSObject res = new JSObject();
        if (result != null && result.getResultCode() == android.app.Activity.RESULT_OK && result.getData() != null) {
            String txt = result.getData().getStringExtra(QrScannerActivity.EXTRA_TEXT);
            if (txt != null && !txt.isEmpty()) {
                res.put("text", txt);
                call.resolve(res);
                return;
            }
        }
        res.put("cancelled", true);
        call.resolve(res);
    }

    /* ------------------------------------------------------------------ */
    /* Mot de passe (root uniquement)                                      */
    /* ------------------------------------------------------------------ */

    @PluginMethod
    public void getPassword(PluginCall call) {
        String ssid = call.getString("ssid", "");
        JSObject res = new JSObject();
        res.put("password", "");
        res.put("source", "none");
        res.put("shizuku", shizukuState());
        res.put("shizukuInstalled", isShizukuInstalled());
        if (ssid != null && !ssid.isEmpty()) {
            // 1) Téléphone rooté : lecture directe des fichiers système.
            String pw = readPasswordFromRoot(ssid);
            if (pw != null && !pw.isEmpty()) {
                res.put("password", pw);
                res.put("source", "root");
                call.resolve(res);
                return;
            }
            // 2) Sans root : lecture via Shizuku (service lancé en ADB / débogage sans fil).
            String spw = readPasswordFromShizuku(ssid);
            if (spw != null && !spw.isEmpty()) {
                res.put("password", spw);
                res.put("source", "shizuku");
            }
        }
        call.resolve(res);
    }

    /* ------------------------------------------------------------------ */
    /* Shizuku : accès privilégié sans root                                */
    /* ------------------------------------------------------------------ */

    private static final int SHIZUKU_PERMISSION_REQUEST = 47021;
    private PluginCall pendingShizukuCall;

    private final Shizuku.OnRequestPermissionResultListener shizukuPermListener =
        new Shizuku.OnRequestPermissionResultListener() {
            @Override
            public void onRequestPermissionResult(int requestCode, int grantResult) {
                if (requestCode != SHIZUKU_PERMISSION_REQUEST) return;
                PluginCall c = pendingShizukuCall;
                pendingShizukuCall = null;
                if (c == null) return;
                JSObject res = new JSObject();
                res.put("state", grantResult == PackageManager.PERMISSION_GRANTED ? "granted" : "denied");
                c.resolve(res);
            }
        };

    @Override
    public void load() {
        super.load();
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermListener);
        } catch (Throwable ignored) {
        }
    }

    /**
     * État de Shizuku :
     *  - "unavailable"      : Shizuku n'est pas installé ou son service n'est pas démarré ;
     *  - "needs_permission" : service actif, autorisation à accorder ;
     *  - "granted"          : prêt à lire les mots de passe enregistrés.
     */
    private String shizukuState() {
        try {
            if (!Shizuku.pingBinder()) return "unavailable";
            int granted;
            if (Shizuku.isPreV11()) {
                granted = Shizuku.checkRemotePermission("moe.shizuku.manager.permission.API_V23");
            } else {
                granted = Shizuku.checkSelfPermission();
            }
            return granted == PackageManager.PERMISSION_GRANTED ? "granted" : "needs_permission";
        } catch (Throwable t) {
            return "unavailable";
        }
    }

    @PluginMethod
    public void shizukuStatus(PluginCall call) {
        JSObject res = new JSObject();
        res.put("state", shizukuState());
        res.put("installed", isShizukuInstalled());
        call.resolve(res);
    }

    /** Vrai si l'application Shizuku est installée sur le téléphone. */
    private boolean isShizukuInstalled() {
        try {
            getContext().getPackageManager().getPackageInfo("moe.shizuku.privileged.api", 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @PluginMethod
    public void requestShizuku(PluginCall call) {
        String st = shizukuState();
        if (!"needs_permission".equals(st)) {
            JSObject res = new JSObject();
            res.put("state", st);
            call.resolve(res);
            return;
        }
        pendingShizukuCall = call;
        try {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST);
        } catch (Throwable t) {
            pendingShizukuCall = null;
            JSObject res = new JSObject();
            res.put("state", "unavailable");
            call.resolve(res);
        }
    }

    /** Ouvre l'application Shizuku (si installée) pour lancer le service. */
    @PluginMethod
    public void openShizuku(PluginCall call) {
        try {
            android.content.Intent i = getContext().getPackageManager()
                .getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (i != null) {
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(i);
                JSObject res = new JSObject();
                res.put("opened", true);
                call.resolve(res);
                return;
            }
        } catch (Throwable ignored) {
        }
        JSObject res = new JSObject();
        res.put("opened", false);
        call.resolve(res);
    }

    /** Ouvre la page d'installation de Shizuku (Play Store / GitHub) si l'app n'est pas installée. */
    @PluginMethod
    public void openShizukuInstall(PluginCall call) {
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                Uri.parse("market://details?id=moe.shizuku.privileged.api"));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            JSObject res = new JSObject();
            res.put("opened", true);
            call.resolve(res);
            return;
        } catch (Throwable ignored) {
        }
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                Uri.parse("https://shizuku.rikka.app/download/"));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            JSObject res = new JSObject();
            res.put("opened", true);
            call.resolve(res);
            return;
        } catch (Throwable ignored) {
        }
        JSObject res = new JSObject();
        res.put("opened", false);
        call.resolve(res);
    }

    /**
     * Lit les réseaux enregistrés (avec leur mot de passe) via l'API système
     * IWifiManager.getPrivilegedConfiguredNetworks, appelée sous l'identité
     * du shell (UID 2000, qui détient READ_WIFI_CREDENTIAL) à travers Shizuku.
     */
    private String readPasswordFromShizuku(String ssid) {
        if (!"granted".equals(shizukuState())) return null;
        try {
            // Lève les restrictions d'API internes d'Android pour cette classe.
            HiddenApiBypass.addHiddenApiExemptions("L");

            IBinder wifiBinder = SystemServiceHelper.getSystemService(Context.WIFI_SERVICE);
            if (wifiBinder == null) return null;
            Class<?> stub = Class.forName("android.net.wifi.IWifiManager$Stub");
            Method asInterface = HiddenApiBypass.getDeclaredMethod(stub, "asInterface", IBinder.class);
            asInterface.setAccessible(true);
            Object iWifi = asInterface.invoke(null, new ShizukuBinderWrapper(wifiBinder));
            if (iWifi == null) return null;

            Class<?> iface = iWifi.getClass();
            String pkg = "com.android.shell";
            String feature = "com.android.shell";

            Object result = null;
            // Android 13+ : (String packageName, String featureId, Bundle extras)
            Bundle extras = new Bundle();
            Object attr = makeAttributionSource(2000, pkg);
            if (attr != null) extras.putParcelable("EXTRA_PARAM_KEY_ATTRIBUTION_SOURCE", (android.os.Parcelable) attr);
            try {
                Method m = HiddenApiBypass.getDeclaredMethod(iface, "getPrivilegedConfiguredNetworks",
                    String.class, String.class, Bundle.class);
                m.setAccessible(true);
                result = m.invoke(iWifi, pkg, feature, extras);
            } catch (Throwable ignored) {
            }
            if (result == null) {
                // Android 11/12 : (String packageName, String featureId)
                try {
                    Method m = HiddenApiBypass.getDeclaredMethod(iface, "getPrivilegedConfiguredNetworks",
                        String.class, String.class);
                    m.setAccessible(true);
                    result = m.invoke(iWifi, pkg, feature);
                } catch (Throwable ignored) {
                }
            }
            if (result == null) {
                // Android 10 : (String packageName)
                try {
                    Method m = HiddenApiBypass.getDeclaredMethod(iface, "getPrivilegedConfiguredNetworks",
                        String.class);
                    m.setAccessible(true);
                    result = m.invoke(iWifi, pkg);
                } catch (Throwable ignored) {
                }
            }
            if (result == null) {
                // Android 9 (API 28) : getPrivilegedConfiguredNetworks() sans paramètre
                try {
                    Method m = HiddenApiBypass.getDeclaredMethod(iface, "getPrivilegedConfiguredNetworks");
                    m.setAccessible(true);
                    result = m.invoke(iWifi);
                } catch (Throwable ignored) {
                }
            }
            if (result == null) return null;

            Object listObj;
            try {
                Method getList = result.getClass().getMethod("getList");
                listObj = getList.invoke(result);
            } catch (Throwable t) {
                Method getList = HiddenApiBypass.getDeclaredMethod(result.getClass(), "getList");
                getList.setAccessible(true);
                listObj = getList.invoke(result);
            }
            if (!(listObj instanceof List)) return null;
            List<?> configs = (List<?>) listObj;
            for (Object cfg : configs) {
                if (cfg == null) continue;
                String cfgSsid = stripQuotes(strField(cfg, "SSID"));
                if (cfgSsid == null || cfgSsid.isEmpty()) continue;
                // Un réseau peut être listé avec un suffixe binaire (octets) : on compare aussi par préfixe.
                boolean match = cfgSsid.equals(ssid) || cfgSsid.startsWith(ssid);
                if (!match) continue;
                String psk = stripQuotes(strField(cfg, "preSharedKey"));
                if (psk != null && !psk.isEmpty()) return psk;
                // WEP : clés dans wepKeys[wepTxKeyIndex]
                try {
                    java.lang.reflect.Field fKeys = HiddenApiBypass.getInstanceFields(cfg.getClass()).stream()
                        .filter(f -> f.getName().equals("wepKeys")).findFirst().orElse(null);
                    if (fKeys != null) {
                        fKeys.setAccessible(true);
                        String[] keys = (String[]) fKeys.get(cfg);
                        if (keys != null) {
                            for (String k : keys) {
                                String kk = stripQuotes(k);
                                if (kk != null && !kk.isEmpty()) return kk;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            return null;
        }
        return null;
    }

    private String strField(Object obj, String name) {
        try {
            java.lang.reflect.Field f = obj.getClass().getField(name);
            f.setAccessible(true);
            Object v = f.get(obj);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            try {
                for (java.lang.reflect.Field f : HiddenApiBypass.getInstanceFields(obj.getClass())) {
                    if (f.getName().equals(name)) {
                        f.setAccessible(true);
                        Object v = f.get(obj);
                        return v instanceof String ? (String) v : null;
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    private String stripQuotes(String v) {
        if (v == null) return null;
        v = v.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) return v.substring(1, v.length() - 1);
        return v;
    }

    /** Construit un AttributionSource (classe interne Android) pour l'UID shell. */
    private Object makeAttributionSource(int uid, String pkg) {
        try {
            Class<?> cls = Class.forName("android.content.AttributionSource");
            // (int uid, String packageName, String attributionTag, Set<String> renouncedPermissions, AttributionSource next)
            try {
                Constructor<?> c = HiddenApiBypass.getDeclaredConstructor(cls, int.class, String.class, String.class, Set.class, cls);
                c.setAccessible(true);
                return c.newInstance(uid, pkg, null, null, null);
            } catch (Throwable ignored) {
            }
            // (int uid, String packageName, String attributionTag)
            Constructor<?> c = HiddenApiBypass.getDeclaredConstructor(cls, int.class, String.class, String.class);
            c.setAccessible(true);
            return c.newInstance(uid, pkg, null);
        } catch (Throwable t) {
            return null;
        }
    }

    private String readPasswordFromRoot(String ssid) {
        for (String path : ROOT_CONFIG_FILES) {
            String content = runSuCat(path);
            if (content == null || content.isEmpty()) continue;
            String pw = findPassword(content, ssid);
            if (pw != null && !pw.isEmpty()) return pw;
        }
        return null;
    }

    private String runSuCat(String path) {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", "cat " + path).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            int lines = 0;
            while ((line = br.readLine()) != null && lines < 40000) {
                sb.append(line).append('\n');
                lines++;
            }
            br.close();
            p.waitFor(3, TimeUnit.SECONDS);
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private String findPassword(String content, String ssid) {
        // 1) wpa_supplicant.conf : network={ ssid="..." psk="..." }
        Matcher m = Pattern.compile("network\\s*=\\s*\\{([^}]*)\\}").matcher(content);
        while (m.find()) {
            String block = m.group(1);
            String s = attr(block, "ssid");
            if (s != null && ssid.equals(s)) {
                String psk = attr(block, "psk");
                if (psk != null && !psk.isEmpty()) return psk;
            }
        }
        // 2) WifiConfigStore.xml : bloc réseau avec SSID / ConfigKey puis PreSharedKey
        Matcher w = Pattern.compile("<(?:WifiConfiguration|Network)[^>]*>(.*?)</(?:WifiConfiguration|Network)>", Pattern.DOTALL).matcher(content);
        while (w.find()) {
            String block = w.group(1);
            String s = xmlString(block, "SSID");
            String cfg = xmlString(block, "ConfigKey");
            boolean match = (s != null && ssid.equals(s))
                || (cfg != null && (cfg.startsWith("\"" + ssid + "\"") || cfg.startsWith(ssid + "WPA") || cfg.startsWith(ssid + "SAE")));
            if (match) {
                String psk = xmlString(block, "PreSharedKey");
                if (psk != null && !psk.isEmpty()) return psk;
            }
        }
        return null;
    }

    private String attr(String block, String name) {
        Matcher m = Pattern.compile("(?:^|\\s)" + Pattern.quote(name) + "\\s*=\\s*(\"[^\"]*\"|[^\\s}]+)").matcher(block);
        if (m.find()) return decodeWifiValue(m.group(1));
        return null;
    }

    private String xmlString(String block, String name) {
        Matcher m = Pattern.compile("<[sS]tring\\s+name=\"" + Pattern.quote(name) + "\"\\s*>([^<]*)</[sS]tring>").matcher(block);
        if (m.find()) return decodeWifiValue(m.group(1));
        return null;
    }

    private String decodeWifiValue(String v) {
        if (v == null) return null;
        v = v.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) return v.substring(1, v.length() - 1);
        if (v.length() >= 2 && v.length() % 2 == 0 && v.matches("[0-9a-fA-F]+")) {
            try {
                byte[] b = new byte[v.length() / 2];
                for (int i = 0; i < b.length; i++) {
                    b[i] = (byte) Integer.parseInt(v.substring(2 * i, 2 * i + 2), 16);
                }
                return new String(b, "UTF-8");
            } catch (Exception e) {
                return v;
            }
        }
        return v;
    }

    /* ------------------------------------------------------------------ */
    /* Enregistrer l'image du QR                                           */
    /* ------------------------------------------------------------------ */

    @PluginMethod
    public void saveImage(PluginCall call) {
        String b64 = call.getString("base64", "");
        String name = call.getString("fileName", "qrcode-wifi.png");
        if (b64 == null || b64.isEmpty()) {
            call.reject("Image vide");
            return;
        }
        if (name == null || name.isEmpty()) name = "qrcode-wifi.png";
        name = name.replaceAll("[\\\\/:*?\"<>|]", "-");
        Context ctx = getContext();
        try {
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            String shown;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/dentsu-qr");
                v.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) {
                    call.reject("Impossible d'enregistrer l'image");
                    return;
                }
                OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                if (os == null) {
                    call.reject("Impossible d'enregistrer l'image");
                    return;
                }
                os.write(bytes);
                os.close();
                v.clear();
                v.put(MediaStore.Images.Media.IS_PENDING, 0);
                ctx.getContentResolver().update(uri, v, null, null);
                shown = "Images/dentsu-qr/" + name;
            } else {
                File base = ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
                File dir = new File(base, "dentsu-qr");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                FileOutputStream fo = new FileOutputStream(f);
                fo.write(bytes);
                fo.close();
                MediaScannerConnection.scanFile(ctx, new String[]{ f.getAbsolutePath() }, new String[]{ "image/png" }, null);
                shown = f.getAbsolutePath();
            }
            JSObject res = new JSObject();
            res.put("path", shown);
            call.resolve(res);
        } catch (Exception e) {
            call.reject("Enregistrement impossible : " + e.getMessage());
        }
    }

    /* ------------------------------------------------------------------ */
    /* Mise à jour intégrée : vérifier, télécharger et installer l'APK     */
    /* ------------------------------------------------------------------ */

    /** Version installée de l'app (versionCode / versionName). */
    @PluginMethod
    public void getAppVersion(PluginCall call) {
        JSObject res = new JSObject();
        try {
            android.content.pm.PackageInfo pi = getContext().getPackageManager()
                .getPackageInfo(getContext().getPackageName(), 0);
            int vc = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ? (int) pi.getLongVersionCode() : pi.versionCode;
            res.put("versionCode", vc);
            res.put("versionName", pi.versionName == null ? "" : pi.versionName);
            res.put("sdk", Build.VERSION.SDK_INT);
        } catch (Throwable t) {
            res.put("versionCode", 0);
            res.put("versionName", "");
        }
        call.resolve(res);
    }

    private void resolveOnUi(final PluginCall call, final JSObject res) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try { call.resolve(res); } catch (Throwable ignored) {}
            }
        });
    }

    private void rejectOnUi(final PluginCall call, final String msg) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try { call.reject(msg); } catch (Throwable ignored) {}
            }
        });
    }

    private void emitUpdatePct(final int pct) {
        try {
            JSObject ev = new JSObject();
            ev.put("pct", pct);
            notifyListeners("updateProgress", ev);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Télécharge la nouvelle APK sur le site puis ouvre l'écran d'installation d'Android.
     * Sur Android 8+, demande d'abord à l'utilisateur d'autoriser « Installer des applications inconnues »
     * pour dentsu-qr (retourne needsPermission=true et ouvre le réglage correspondant).
     */
    @PluginMethod
    public void downloadAndInstallUpdate(PluginCall call) {
        final String apkUrl = call.getString("url");
        if (apkUrl == null || apkUrl.isEmpty() || !(apkUrl.startsWith("https://") || apkUrl.startsWith("http://"))) {
            JSObject r = new JSObject();
            r.put("ready", false);
            r.put("needsPermission", false);
            call.resolve(r);
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PackageManager pm = getContext().getPackageManager();
            if (!pm.canRequestPackageInstalls()) {
                try {
                    Intent si = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getContext().getPackageName()));
                    si.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    getContext().startActivity(si);
                } catch (Throwable ignored) {
                }
                JSObject r = new JSObject();
                r.put("needsPermission", true);
                call.resolve(r);
                return;
            }
        }
        final Context ctx = getContext().getApplicationContext();
        final PluginCall theCall = call;
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    File dir = new File(ctx.getCacheDir(), "update");
                    if (!dir.exists()) dir.mkdirs();
                    final File out = new File(dir, "dentsu-qr.apk");
                    if (out.exists()) out.delete();

                    conn = (HttpURLConnection) new URL(apkUrl).openConnection();
                    conn.setInstanceFollowRedirects(true);
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(30000);
                    conn.setRequestProperty("Cache-Control", "no-cache");
                    conn.connect();
                    int code = conn.getResponseCode();
                    if (code != HttpURLConnection.HTTP_OK) throw new IOException("HTTP " + code);
                    int total = conn.getContentLength();
                    InputStream in = conn.getInputStream();
                    FileOutputStream fos = new FileOutputStream(out);
                    byte[] buf = new byte[16384];
                    long done = 0;
                    int lastPct = -1;
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        fos.write(buf, 0, r);
                        done += r;
                        if (total > 0) {
                            int pct = (int) (done * 100 / total);
                            if (pct >= lastPct + 10 || pct == 100) {
                                lastPct = pct;
                                emitUpdatePct(pct);
                            }
                        }
                    }
                    try { fos.flush(); fos.close(); } catch (Throwable ignored) {}
                    try { in.close(); } catch (Throwable ignored) {}
                    conn.disconnect();
                    if (out.length() < 100000) throw new IOException("fichier incomplet");

                    JSObject res = new JSObject();
                    res.put("ready", true);
                    res.put("size", out.length());
                    resolveOnUi(theCall, res);
                    installApk(ctx, out);
                } catch (Throwable t) {
                    if (conn != null) { try { conn.disconnect(); } catch (Throwable ignored) {} }
                    rejectOnUi(theCall, "Téléchargement impossible : " + t.getMessage());
                }
            }
        }, "dentsu-qr-update").start();
    }

    private void installApk(Context ctx, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.fromFile(apk), "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            Log.w("dentsu-qr", "install intent failed", t);
        }
    }
}
