package com.dentsu.qr;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Scanner de QR code avec l'appareil photo (sans dépendance externe :
 * API caméra Android + ZXing déjà embarqué pour la lecture automatique).
 * Lit n'importe quel QR et renvoie son texte à MainActivity.
 */
@SuppressWarnings("deprecation")
public class QrScannerActivity extends Activity implements SurfaceHolder.Callback {

    public static final String EXTRA_TEXT = "text";
    private static final String TAG = "dentsu-qr";
    private static final long DECODE_EVERY_MS = 240;

    private SurfaceView surface;
    private SurfaceHolder holder;
    private Camera camera;
    private int camId = -1;
    private boolean running = false;
    private boolean done = false;
    private boolean torchOn = false;
    private int previewW = 640;
    private int previewH = 480;
    private long lastDecodeAt = 0;
    private volatile boolean decoding = false;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final MultiFormatReader reader = new MultiFormatReader();
    private final Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
    private byte[] smallBuf;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
            && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            finish();
            return;
        }

        List<BarcodeFormat> formats = new ArrayList<>();
        formats.add(BarcodeFormat.QR_CODE);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, formats);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(DecodeHintType.ALSO_INVERTED, Boolean.TRUE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surface = new SurfaceView(this);
        holder = surface.getHolder();
        holder.addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        FrameLayout.LayoutParams match = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(new OverlayView(this), match);

        // Titre + consigne en haut
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(20), dp(28), dp(20), dp(12));
        TextView title = new TextView(this);
        title.setText("Scanner un QR code");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        top.addView(title);
        TextView hint = new TextView(this);
        hint.setText("Vise le QR code : il est lu automatiquement.");
        hint.setTextColor(0xFFBFE9DB);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        hint.setPadding(0, dp(4), 0, 0);
        top.addView(hint);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        root.addView(top, topLp);

        // Boutons en bas : Torche / Fermer
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(dp(16), dp(12), dp(16), dp(28));

        final Button torch = new Button(this);
        torch.setText("Torche");
        torch.setAllCaps(false);
        torch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleTorch();
                torch.setText(torchOn ? "Torche allumée" : "Torche");
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        blp.setMargins(dp(4), 0, dp(4), 0);
        bar.addView(torch, blp);

        Button close = new Button(this);
        close.setText("Fermer");
        close.setAllCaps(false);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(close, blp);

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        root.addView(bar, barLp);

        setContentView(root);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /* ----------------------------- Caméra ----------------------------- */

    private void openCamera() {
        if (camera != null || done) return;
        try {
            camId = findBackCamera();
            if (camId < 0 && Camera.getNumberOfCameras() > 0) camId = 0;
            if (camId < 0) return;
            camera = Camera.open(camId);
            Camera.Parameters p = camera.getParameters();
            Camera.Size best = null;
            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            if (sizes != null) {
                for (Camera.Size sz : sizes) {
                    long area = (long) sz.width * sz.height;
                    if (area > 1280L * 960L) continue;
                    if (best == null || area > (long) best.width * best.height) best = sz;
                }
                if (best == null && !sizes.isEmpty()) best = sizes.get(0);
            }
            if (best != null) {
                previewW = best.width;
                previewH = best.height;
                p.setPreviewSize(previewW, previewH);
            }
            List<String> focus = p.getSupportedFocusModes();
            if (focus != null) {
                if (focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (focus.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                }
            }
            camera.setParameters(p);
            camera.setDisplayOrientation(90);
            camera.setPreviewDisplay(holder);
            int bufSize = previewW * previewH * 3 / 2;
            camera.addCallbackBuffer(new byte[bufSize]);
            camera.setPreviewCallbackWithBuffer(new Camera.PreviewCallback() {
                @Override
                public void onPreviewFrame(byte[] data, Camera cam) {
                    if (data == null || cam == null) return;
                    if (done || decoding) {
                        try { cam.addCallbackBuffer(data); } catch (Throwable ignored) {}
                        return;
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastDecodeAt < DECODE_EVERY_MS) {
                        try { cam.addCallbackBuffer(data); } catch (Throwable ignored) {}
                        return;
                    }
                    lastDecodeAt = now;
                    decoding = true;
                    final byte[] frame = data;
                    final int w = previewW, h = previewH;
                    final Camera c = cam;
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            String text = null;
                            try {
                                text = decode(frame, w, h);
                            } catch (Throwable t) {
                                Log.w(TAG, "scan decode failed", t);
                            } finally {
                                decoding = false;
                                try { c.addCallbackBuffer(frame); } catch (Throwable ignored) {}
                            }
                            if (text != null) {
                                final String found = text;
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        onFound(found);
                                    }
                                });
                            }
                        }
                    }, "dentsu-qr-scan").start();
                }
            });
            camera.startPreview();
            running = true;
            try { camera.autoFocus(null); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.w(TAG, "camera open failed", t);
            Toast.makeText(this, "Impossible d’ouvrir l’appareil photo", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private int findBackCamera() {
        int n = Camera.getNumberOfCameras();
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < n; i++) {
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return i;
        }
        return -1;
    }

    private String decode(byte[] data, int w, int h) {
        int dw = w, dh = h;
        byte[] src = data;
        // Réduit de moitié les grandes images : plus rapide, le QR reste lisible.
        if (w >= 900 && (w * h * 3 / 2) <= data.length) {
            dw = w / 2;
            dh = h / 2;
            if (smallBuf == null || smallBuf.length != dw * dh) smallBuf = new byte[dw * dh];
            for (int y = 0; y < dh; y++) {
                int srcRow = (y * 2) * w;
                int dstRow = y * dw;
                for (int x = 0; x < dw; x++) {
                    smallBuf[dstRow + x] = data[srcRow + x * 2];
                }
            }
            src = smallBuf;
        }
        PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(src, dw, dh, 0, 0, dw, dh, false);
        BinaryBitmap bmp = new BinaryBitmap(new HybridBinarizer(source));
        try {
            Result r = reader.decode(bmp, hints);
            if (r != null && r.getText() != null && !r.getText().isEmpty()) return r.getText();
        } catch (Throwable ignored) {
        } finally {
            reader.reset();
        }
        return null;
    }

    private void onFound(String text) {
        if (done) return;
        done = true;
        try {
            if (camera != null) {
                camera.setPreviewCallbackWithBuffer(null);
                camera.stopPreview();
            }
        } catch (Throwable ignored) {
        }
        Intent out = new Intent();
        out.putExtra(EXTRA_TEXT, text);
        setResult(RESULT_OK, out);
        finish();
    }

    private void toggleTorch() {
        if (camera == null) return;
        try {
            Camera.Parameters p = camera.getParameters();
            if (p.getFlashMode() == null) return;
            torchOn = !torchOn;
            p.setFlashMode(torchOn ? Camera.Parameters.FLASH_MODE_TORCH : Camera.Parameters.FLASH_MODE_OFF);
            camera.setParameters(p);
        } catch (Throwable ignored) {
        }
    }

    private void releaseCamera() {
        running = false;
        if (camera != null) {
            try { camera.setPreviewCallbackWithBuffer(null); } catch (Throwable ignored) {}
            try { camera.stopPreview(); } catch (Throwable ignored) {}
            try { camera.release(); } catch (Throwable ignored) {}
            camera = null;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (holder != null && holder.getSurface() != null && holder.getSurface().isValid()) openCamera();
    }

    @Override
    protected void onPause() {
        releaseCamera();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        releaseCamera();
        super.onDestroy();
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
        if (!running) openCamera();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        releaseCamera();
    }

    /* -------------------- Calque de visée (cadre + coins) -------------------- */

    private static class OverlayView extends View {
        private final Paint scrim = new Paint();
        private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);

        OverlayView(Context ctx) {
            super(ctx);
            scrim.setColor(0x88000000);
            scrim.setStyle(Paint.Style.FILL);
            corner.setColor(0xFF3FE0A0);
            corner.setStyle(Paint.Style.STROKE);
            corner.setStrokeWidth(dp(ctx, 4));
            corner.setStrokeCap(Paint.Cap.ROUND);
        }

        private static int dp(Context c, int v) {
            return Math.round(v * c.getResources().getDisplayMetrics().density);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth(), h = getHeight();
            int side = Math.min(w, h) * 3 / 5;
            float left = (w - side) / 2f;
            float top = (h - side) / 2f;
            float right = left + side;
            float bottom = top + side;

            // Voile sombre autour du cadre
            canvas.drawRect(0, 0, w, top, scrim);
            canvas.drawRect(0, bottom, w, h, scrim);
            canvas.drawRect(0, top, left, bottom, scrim);
            canvas.drawRect(right, top, w, bottom, scrim);

            // Coins verts
            float len = side * 0.18f;
            float r = dp(getContext(), 12);
            RectF rf = new RectF();
            // haut-gauche
            rf.set(left, top, left + len, top + len);
            canvas.drawRoundRect(rf, r, r, corner);
            // haut-droit
            rf.set(right - len, top, right, top + len);
            canvas.drawRoundRect(rf, r, r, corner);
            // bas-gauche
            rf.set(left, bottom - len, left + len, bottom);
            canvas.drawRoundRect(rf, r, r, corner);
            // bas-droit
            rf.set(right - len, bottom - len, right, bottom);
            canvas.drawRoundRect(rf, r, r, corner);
        }
    }
}
