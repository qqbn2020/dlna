package com.tvcast.ui;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.tvcast.R;
import com.tvcast.dlna.DlnaService;
import com.tvcast.dlna.UpnpHttpServer;
import com.tvcast.player.PlayerManager;
import com.tvcast.util.NetworkUtil;
import com.tvcast.util.Settings;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;

/**
 * 待机主界面：设备名/IP、网页推屏二维码、投屏服务开关与当前播放状态。
 */
public class MainActivity extends Activity {

    private TextView tvDeviceName, tvIp, tvStatus;
    private ImageView ivQrcode;
    private Button btnToggle, btnOverlay;
    private boolean serviceRunning = false;
    private String lastQrUrl = null;

    private final PlayerManager.Listener uiListener = new PlayerManager.Listener() {
        @Override
        public void onTransportStateChanged(String state, String title) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() { refreshInfo(); }
            });
        }

        @Override
        public void onLaunchPlayback() { /* 播放页由服务拉起 */ }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvDeviceName = findViewById(R.id.tv_device_name);
        tvIp = findViewById(R.id.tv_ip);
        tvStatus = findViewById(R.id.tv_status);
        ivQrcode = findViewById(R.id.iv_qrcode);
        btnToggle = findViewById(R.id.btn_toggle);
        btnOverlay = findViewById(R.id.btn_overlay);

        // 点击设备名改名
        tvDeviceName.setOnClickListener(v -> showRenameDialog());

        // 悬浮窗权限引导（Android 10+ 后台弹界面需要）
        btnOverlay.setOnClickListener(v -> {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                } catch (Exception ignored) {}
            }
        });

        PlayerManager.get().init(getApplication());
        PlayerManager.get().addListener(uiListener);

        btnToggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (serviceRunning) {
                    stopService(new Intent(MainActivity.this, DlnaService.class));
                } else {
                    startCastService();
                }
                btnToggle.postDelayed(new Runnable() {
                    @Override
                    public void run() { refreshInfo(); }
                }, 500);
            }
        });

        startCastService();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshInfo();
    }

    @Override
    protected void onDestroy() {
        PlayerManager.get().removeListener(uiListener);
        super.onDestroy();
    }

    private void startCastService() {
        Intent intent = new Intent(this, DlnaService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
        btnToggle.postDelayed(new Runnable() {
            @Override
            public void run() { refreshInfo(); }
        }, 500);
    }

    private void refreshInfo() {
        tvDeviceName.setText(Settings.getDeviceName(this));

        InetAddress ip = NetworkUtil.getLocalIp();
        tvIp.setText(ip != null ? ("IP: " + ip.getHostAddress()) : "未连接网络，请确认电视已接入 Wi-Fi 或网线");

        String state = PlayerManager.get().getTransportState();
        String title = PlayerManager.get().getCurrentTitle();
        String statusText;
        switch (state) {
            case "PLAYING": statusText = "正在投屏播放" + (title.isEmpty() ? "" : "：" + title); break;
            case "PAUSED_PLAYBACK": statusText = "投屏已暂停" + (title.isEmpty() ? "" : "：" + title); break;
            case "TRANSITIONING": statusText = "连接中…"; break;
            default: statusText = "待机中，等待手机投屏…"; break;
        }
        tvStatus.setText(statusText);

        serviceRunning = isServiceRunning();
        btnToggle.setText(serviceRunning ? "停止投屏服务" : "启动投屏服务");

        // Android 10+ 后台启动 Activity 需要悬浮窗权限
        if (Build.VERSION.SDK_INT >= 29 && !android.provider.Settings.canDrawOverlays(this)) {
            btnOverlay.setVisibility(View.VISIBLE);
        } else {
            btnOverlay.setVisibility(View.GONE);
        }

        // 网页推屏二维码（端口就绪后生成）
        if (ip != null && UpnpHttpServer.activePort > 0) {
            String url = "http://" + ip.getHostAddress() + ":" + UpnpHttpServer.activePort + "/push";
            if (!url.equals(lastQrUrl)) {
                lastQrUrl = url;
                Bitmap qr = generateQr(url, 320);
                if (qr != null) ivQrcode.setImageBitmap(qr);
            }
        }
    }

    private static Bitmap generateQr(String content, int size) {
        try {
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.MARGIN, 1);
            BitMatrix matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints);
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    if (matrix.get(x, y)) bmp.setPixel(x, y, Color.BLACK);
                }
            }
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }

    /** 点击设备名弹窗改名（参照 MiracastReceiver Issue #33 的交互）。 */
    private void showRenameDialog() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setText(Settings.getDeviceName(this));
        input.setSelection(input.getText().length());
        new android.app.AlertDialog.Builder(this)
                .setTitle("修改设备名（手机搜索时显示）")
                .setView(input)
                .setPositiveButton("确定", (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    if (!name.isEmpty() && !name.equals(Settings.getDeviceName(this))) {
                        Settings.setDeviceName(this, name);
                        // 重启服务以刷新 AirPlay/mDNS 广播名（DLNA 描述页是动态生成的，无需重启，但统一起见）
                        stopService(new Intent(this, DlnaService.class));
                        startCastService();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private boolean isServiceRunning() {
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        for (android.app.ActivityManager.RunningServiceInfo info : am.getRunningServices(64)) {
            if (DlnaService.class.getName().equals(info.service.getClassName())) return true;
        }
        return false;
    }
}
