package com.tvcast.phone;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * 手机端主界面：输入电视 IP → 申请录屏权限 → 启动推流服务。
 */
public class MainActivity extends Activity {

    private static final int REQ_CAPTURE = 1001;
    private static final int REQ_NOTIF = 1002;

    private EditText etIp;
    private TextView tvStatus;
    private static String statusSnapshot = "未投屏";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private int pendingResultCode;
    private Intent pendingResultData;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        etIp = findViewById(R.id.et_ip);
        tvStatus = findViewById(R.id.tv_status);
        Button btnStart = findViewById(R.id.btn_start);
        Button btnPause = findViewById(R.id.btn_pause);
        Button btnResume = findViewById(R.id.btn_resume);
        Button btnStop = findViewById(R.id.btn_stop);

        SharedPreferences sp = getSharedPreferences("tvcast_phone", Context.MODE_PRIVATE);
        etIp.setText(sp.getString("host", ""));

        tvStatus.setText(statusSnapshot);

        // 自动发现电视（UDP 广播）
        Button btnDiscover = findViewById(R.id.btn_discover);
        btnDiscover.setOnClickListener(v -> {
            notifyStatus("正在搜索电视…");
            new Thread(() -> {
                List<DiscoverClient.Device> devices = DiscoverClient.discover(2500);
                runOnUiThread(() -> {
                    if (devices.isEmpty()) {
                        notifyStatus("未发现电视，请确认 TV 端已打开且与手机同一 Wi-Fi");
                        return;
                    }
                    showDevicePicker(devices);
                });
            }, "Discover").start();
        });

        btnStart.setOnClickListener(v -> {
            String host = etIp.getText().toString().trim();
            if (host.isEmpty()) {
                Toast.makeText(this, "请输入电视 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            sp.edit().putString("host", host).apply();
            // Android 13+ 通知权限
            if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
            requestCapture(host);
        });

        btnPause.setOnClickListener(v -> sendAction(ProjectionService.ACTION_PAUSE));
        btnResume.setOnClickListener(v -> sendAction(ProjectionService.ACTION_RESUME));
        btnStop.setOnClickListener(v -> {
            Intent intent = new Intent(this, ProjectionService.class);
            intent.setAction(ProjectionService.ACTION_STOP);
            startService(intent);
        });
    }

    private void requestCapture(String host) {
        this.pendingHost = host;
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    private String pendingHost;

    private void sendAction(String action) {
        Intent intent = new Intent(this, ProjectionService.class);
        intent.setAction(action);
        startService(intent);
    }

    /** 搜索结果多台电视时弹窗选择。 */
    private void showDevicePicker(List<DiscoverClient.Device> devices) {
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            DiscoverClient.Device d = devices.get(i);
            labels[i] = d.name + "  (" + d.ip + ")";
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("选择电视")
                .setItems(labels, (dialog, which) -> {
                    DiscoverClient.Device d = devices.get(which);
                    etIp.setText(d.ip);
                    notifyStatus("已选择: " + d.name);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            Intent intent = new Intent(this, ProjectionService.class);
            intent.putExtra(ProjectionService.EXTRA_RESULT_CODE, resultCode);
            intent.putExtra(ProjectionService.EXTRA_RESULT_DATA, data);
            intent.putExtra(ProjectionService.EXTRA_HOST, pendingHost);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
            notifyStatus("连接中…");
        } else if (requestCode == REQ_CAPTURE) {
            notifyStatus("已取消录屏授权");
        }
    }

    static void notifyStatus(String text) {
        statusSnapshot = text;
        MAIN.post(() -> {
            // 广播给当前活动的 Activity 实例
            if (instance != null && !instance.isFinishing()) {
                instance.tvStatus.setText(text);
            }
        });
    }

    private static MainActivity instance;

    @Override
    protected void onResume() {
        super.onResume();
        instance = this;
        tvStatus.setText(statusSnapshot);
    }

    @Override
    protected void onPause() {
        if (instance == this) instance = null;
        super.onPause();
    }
}
