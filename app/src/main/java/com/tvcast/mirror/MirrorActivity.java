package com.tvcast.mirror;

import android.app.Activity;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 镜像投屏全屏页：SurfaceView 渲染手机画面。
 * 画面按手机宽高比居中等比缩放；右上角"断开"按钮结束镜像；返回键保持会话但画面暂停渲染。
 */
public class MirrorActivity extends Activity implements SurfaceHolder.Callback {

    private SurfaceView surfaceView;
    private FrameLayout container;
    private boolean surfaceReady = false;
    private int width = 1080, height = 1920;

    private final MirrorServer.Listener listener = new MirrorServer.Listener() {
        @Override
        public void onSessionStart(int w, int h) {
            runOnUiThread(() -> {
                width = w;
                height = h;
                applyAspectRatio();
            });
        }

        @Override
        public void onSessionEnd() {
            runOnUiThread(() -> finish());
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        container = new FrameLayout(this);
        container.setBackgroundColor(0xFF000000);

        surfaceView = new SurfaceView(this);
        container.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        surfaceView.getHolder().addCallback(this);

        // 顶部提示 + 断开按钮
        TextView tip = new TextView(this);
        tip.setText("手机镜像投屏中");
        tip.setTextColor(0xFFFFFFFF);
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        FrameLayout.LayoutParams tipLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        tipLp.setMargins(dp(24), dp(24), dp(24), dp(24));
        container.addView(tip, tipLp);

        Button btnDisconnect = new Button(this);
        btnDisconnect.setText("断开镜像");
        FrameLayout.LayoutParams btnLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        btnLp.setMargins(dp(16), dp(16), dp(16), dp(16));
        btnDisconnect.setOnClickListener(v -> MirrorServer.get().stopSession());
        container.addView(btnDisconnect, btnLp);

        setContentView(container);

        width = MirrorServer.get().getWidth();
        height = MirrorServer.get().getHeight();
        MirrorServer.get().setListener(listener);
        MirrorServer.get().setSurfaceProvider(this::getSurface);
    }

    private Surface getSurface() {
        return surfaceReady ? surfaceView.getHolder().getSurface() : null;
    }

    /** 按手机画面宽高比调整 SurfaceView 大小（居中等比缩放）。 */
    private void applyAspectRatio() {
        if (width <= 0 || height <= 0) return;
        int cw = container.getWidth(), ch = container.getHeight();
        if (cw <= 0 || ch <= 0) return;
        float scale = Math.min((float) cw / width, (float) ch / height);
        int w = Math.max(1, (int) (width * scale));
        int h = Math.max(1, (int) (height * scale));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        lp.width = w;
        lp.height = h;
        container.updateViewLayout(surfaceView, lp);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            container.setSystemUiVisibility(
                    android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                            | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        }
    }

    // ---------------- SurfaceHolder.Callback ----------------

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        applyAspectRatio();
        MirrorServer.get().tryAttachSurface();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        applyAspectRatio();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        MirrorServer.get().detachSurface();
    }

    @Override
    protected void onDestroy() {
        MirrorServer.get().detachSurface();
        MirrorServer.get().setSurfaceProvider(null);
        super.onDestroy();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
