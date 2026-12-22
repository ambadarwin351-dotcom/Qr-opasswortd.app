package com.dentsu.qr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.Map;

/**
 * Service de capture : pendant que l'utilisateur affiche le QR « Partager le Wi-Fi »
 * des réglages Android, ce service lit l'écran (avec l'accord donné à dentsu-qr),
 * cherche le QR code contenant « WIFI:... » et prévient l'application.
 * Aucun mot de passe n'est demandé, aucune capture d'écran manuelle n'est nécessaire.
 */
public class QrCaptureService extends Service {

    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String PREFS = "dentsuqr_native";
    public static final String KEY_PAYLOAD = "pending_payload";
    public static final String KEY_STATUS = "pending_status";
    public static final String STATUS_FOUND = "found";
    public static final String STATUS_TIMEOUT = "timeout";

    private static final String TAG = "dentsu-qr";
    private static final String CHANNEL_ID = "dentsu_qr_capture";
    private static final int NOTIF_ID = 47022;
    private static final long TIMEOUT_RECENT_MS = 120000;
    private static final long TIMEOUT_OLD_MS = 45000;
    private static final long MIN_INTERVAL_MS = 350;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread thread;
    private Handler handler;
    private volatile boolean closed = false;
    private long startedAt = 0;
    private long lastDecodeAt = 0;
    private final MultiFormatReader reader = new MultiFormatReader();

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            shutdown();
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = null;
        try {
            data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        } catch (Throwable ignored) {
        }
        if (data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            // Android 14 impose de passer le service en premier plan (type mediaProjection)
            // AVANT d'obtenir la projection.
            Notification notif = buildNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(this, NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            projection.registerCallback(projectionCallback, new Handler(getMainLooper()));
            startedAt = SystemClock.elapsedRealtime();
            startCapture();
        } catch (Throwable t) {
            Log.w(TAG, "capture start failed", t);
            shutdown();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                "Lecture du QR Wi-Fi", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("dentsu-qr lit le QR affiché dans Wi-Fi → Partager");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_qr)
            .setContentTitle("dentsu-qr lit le QR du Wi-Fi")
            .setContentText("Réglages Wi-Fi → ton réseau → Partager, puis reste sur le QR")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setContentIntent(pi);
        return b.build();
    }

    @SuppressWarnings("deprecation")
    private void startCapture() {
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        if (wm != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
        }
        final int w = Math.max(1, dm.widthPixels);
        final int h = Math.max(1, dm.heightPixels);
        final int dpi = dm.densityDpi > 0 ? dm.densityDpi : 320;

        thread = new HandlerThread("dentsu-qr-capture");
        thread.start();
        handler = new Handler(thread.getLooper());

        imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader ir) {
                Image img = null;
                try {
                    img = ir.acquireLatestImage();
                } catch (Throwable ignored) {
                }
                if (img == null) return;
                try {
                    long now = SystemClock.elapsedRealtime();
                    if (now - startedAt > timeoutLimit()) {
                        Log.i(TAG, "capture timeout");
                        timedOut();
                        return;
                    }
                    if (now - lastDecodeAt < MIN_INTERVAL_MS) return;
                    lastDecodeAt = now;
                    String payload = decodeImage(img);
                    if (payload != null) {
                        found(payload);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "frame decode failed", t);
                } finally {
                    try {
                        img.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, handler);

        virtualDisplay = projection.createVirtualDisplay("dentsu-qr", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader.getSurface(), null, handler);
    }

    /** Cherche un QR « WIFI:... » dans une image de l'écran. */
    private String decodeImage(Image img) {
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int w = img.getWidth();
        int h = img.getHeight();
        if (pixelStride <= 0 || rowStride <= 0 || w <= 0 || h <= 0) return null;

        int bufW = rowStride / pixelStride;
        if (bufW <= 0) return null;
        buffer.rewind();
        Bitmap raw = Bitmap.createBitmap(bufW, h, Bitmap.Config.ARGB_8888);
        raw.copyPixelsFromBuffer(buffer);
        Bitmap bmp = raw;
        if (bufW != w) {
            bmp = Bitmap.createBitmap(raw, 0, 0, w, h);
            raw.recycle();
        }

        // Réduit l'image pour aller vite (le QR reste largement lisible).
        int maxDim = Math.max(w, h);
        Bitmap work = bmp;
        if (maxDim > 1280) {
            float k = 1280f / maxDim;
            work = Bitmap.createScaledBitmap(bmp, Math.round(w * k), Math.round(h * k), true);
            bmp.recycle();
        }

        String found = null;
        try {
            found = decodeBitmap(work);
            if (found == null) {
                // Deuxième essai sur la moitié centrale (QR affiché au centre de l'écran).
                int cw = work.getWidth() / 2 + work.getWidth() / 6;
                int ch = work.getHeight() / 2 + work.getHeight() / 6;
                int cx = Math.max(0, (work.getWidth() - cw) / 2);
                int cy = Math.max(0, (work.getHeight() - ch) / 2);
                Bitmap crop = Bitmap.createBitmap(work, cx, cy, cw, ch);
                found = decodeBitmap(crop);
                crop.recycle();
            }
        } finally {
            work.recycle();
        }
        return found;
    }

    private String decodeBitmap(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] pixels = new int[w * h];
        bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        RGBLuminanceSource source = new RGBLuminanceSource(w, h, pixels);
        BinaryBitmap binary = new BinaryBitmap(new HybridBinarizer(source));
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        try {
            Result r = reader.decode(binary, hints);
            if (r != null && r.getText() != null) {
                String txt = r.getText().trim();
                if (txt.toUpperCase().startsWith("WIFI:")) return txt;
            }
        } catch (Throwable ignored) {
        } finally {
            reader.reset();
        }
        return null;
    }

    /** Android 10+ : 2 minutes pour trouver le QR. Android 9 et moins : 45 s (le QR système n'existe pas toujours). */
    private long timeoutLimit() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? TIMEOUT_RECENT_MS : TIMEOUT_OLD_MS;
    }

    /** QR trouvé : on enregistre le contenu et on ramène l'utilisateur dans dentsu-qr. */
    private void found(String payload) {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            sp.edit().putString(KEY_PAYLOAD, payload).putString(KEY_STATUS, STATUS_FOUND).apply();
        } catch (Throwable ignored) {
        }
        bringAppToFront(payload);
    }

    /** Aucun QR trouvé à temps : on prévient l'app et on la ramène pour proposer les solutions de repli. */
    private void timedOut() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            sp.edit().remove(KEY_PAYLOAD).putString(KEY_STATUS, STATUS_TIMEOUT).apply();
        } catch (Throwable ignored) {
        }
        bringAppToFront(null);
    }

    private void bringAppToFront(String payload) {
        shutdown();
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                if (payload != null) launch.putExtra("dentsuqr_payload", payload);
                startActivity(launch);
            }
        } catch (Throwable t) {
            Log.w(TAG, "launch failed", t);
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    private synchronized void shutdown() {
        if (closed) return;
        closed = true;
        try {
            if (virtualDisplay != null) virtualDisplay.release();
        } catch (Throwable ignored) {
        }
        virtualDisplay = null;
        try {
            if (imageReader != null) imageReader.close();
        } catch (Throwable ignored) {
        }
        imageReader = null;
        try {
            if (projection != null) projection.stop();
        } catch (Throwable ignored) {
        }
        projection = null;
        try {
            if (thread != null) thread.quitSafely();
        } catch (Throwable ignored) {
        }
        thread = null;
        handler = null;
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }
}
