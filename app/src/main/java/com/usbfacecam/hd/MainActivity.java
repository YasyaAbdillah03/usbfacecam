package com.usbfacecam.hd;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

public class MainActivity extends Activity {

    private static final int USB_PORT = 4747;
    private static final int REQ_CAMERA = 1;

    private TextView statusView;
    private TextView statsView;
    private TextView hintView;

    private UsbLink link;
    private CameraEngine engine;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 0.05f; // layar redup, hemat baterai & panas
        getWindow().setAttributes(lp);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.BLACK);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("USB FaceCam HD");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        title.setGravity(Gravity.CENTER);

        statusView = new TextView(this);
        statusView.setTextColor(Color.parseColor("#9AE6B4"));
        statusView.setTextSize(16);
        statusView.setGravity(Gravity.CENTER);
        statusView.setText("Menyiapkan...");

        statsView = new TextView(this);
        statsView.setTextColor(Color.LTGRAY);
        statsView.setTextSize(14);
        statsView.setGravity(Gravity.CENTER);

        hintView = new TextView(this);
        hintView.setTextColor(Color.GRAY);
        hintView.setTextSize(12);
        hintView.setGravity(Gravity.CENTER);
        hintView.setText("Biarkan aplikasi ini terbuka dan layar menyala.\nResolusi & kualitas diatur dari aplikasi di PC.");

        root.addView(title);
        root.addView(statusView);
        root.addView(statsView);
        root.addView(hintView);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            setStatus("Menunggu izin kamera...");
            return;
        }
        startStreaming();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopStreaming();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startStreaming();
            } else {
                setStatus("Izin kamera ditolak. Aktifkan di Pengaturan > Aplikasi.");
            }
        }
    }

    private void startStreaming() {
        if (engine != null) return;

        final CameraEngine.Callback cb = new CameraEngine.Callback() {
            @Override
            public void onStats(final String text) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        statsView.setText(text);
                    }
                });
            }

            @Override
            public void onMessage(String text) {
                setStatus(text);
            }
        };

        link = new UsbLink(USB_PORT, new UsbLink.Listener() {
            @Override
            public void onConnectionChanged(boolean connected) {
                setStatus(connected ? "Terhubung ke PC" : "Menunggu PC (colok USB & buka aplikasi PC)");
                if (connected && engine != null) engine.sendState();
            }

            @Override
            public void onCommand(JSONObject command) {
                CameraEngine e = engine;
                if (e != null) e.handleCommand(command);
            }
        });

        engine = new CameraEngine(this, link, new CameraEngine.RotationSource() {
            @Override
            public int displayRotation() {
                return getWindowManager().getDefaultDisplay().getRotation();
            }
        }, cb);

        setStatus("Menunggu PC (colok USB & buka aplikasi PC)");
        engine.start();
        link.start();
    }

    private void stopStreaming() {
        if (link != null) link.stop();
        if (engine != null) engine.stop();
        link = null;
        engine = null;
    }

    private void setStatus(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                statusView.setText(text);
            }
        });
    }
}
