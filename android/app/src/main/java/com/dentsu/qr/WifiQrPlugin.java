package com.dentsu.qr;

import android.Manifest;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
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
            return res;
        } catch (Exception e) {
            return fail("unavailable");
        }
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
        if (ssid != null && !ssid.isEmpty()) {
            String pw = readPasswordFromRoot(ssid);
            if (pw != null && !pw.isEmpty()) {
                res.put("password", pw);
                res.put("source", "root");
            }
        }
        call.resolve(res);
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
}
