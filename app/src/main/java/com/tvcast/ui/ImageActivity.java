package com.tvcast.ui;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import com.tvcast.player.PlayerManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 全屏图片投屏页：接收相册/幻灯片推送（DLNA image/* 或图片扩展名 URL）。
 * 后台线程解码，按屏幕尺寸下采样；按任意键/返回键退出，播放继续不受影响。
 */
public class ImageActivity extends Activity {

    private ImageView imageView;
    private TextView tvTitle;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        imageView = new ImageView(this);
        imageView.setAdjustViewBounds(true);
        root.addView(imageView, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.CENTER_IN_PARENT));

        tvTitle = new TextView(this);
        tvTitle.setTextColor(0xFFFFFFFF);
        tvTitle.setTextSize(16);
        tvTitle.setBackgroundColor(0x66000000);
        tvTitle.setPadding(32, 16, 32, 16);
        android.widget.FrameLayout.LayoutParams titleLp = new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.TOP | android.widget.FrameLayout.LayoutParams.START);
        titleLp.setMargins(48, 48, 48, 48);
        root.addView(tvTitle, titleLp);

        setContentView(root);
        root.setKeepScreenOn(true);

        String title = PlayerManager.get().getCurrentTitle();
        tvTitle.setText(title == null || title.isEmpty() ? "图片投屏" : title);
        tvTitle.setOnClickListener(v -> tvTitle.setVisibility(View.GONE));
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadImage();
    }

    /** 重复推送时刷新图片：记录 URI，变化才重新加载。 */
    private String loadedUri = null;

    private void loadImage() {
        // 图片 URI 由 SoapActionHandler/网页推屏写入 pendingImageUri
        String uri = PlayerManager.get().getPendingImageUri();
        if (uri == null || uri.equals(loadedUri)) return;
        loadedUri = uri;
        final String u = uri;
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                byte[] bytes = fetch(u);
                if (bytes != null) {
                    // 下采样：先解码边界
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                    int sample = 1;
                    int maxSide = Math.max(o.outWidth, o.outHeight);
                    int screenMax = Math.max(
                            getResources().getDisplayMetrics().widthPixels,
                            getResources().getDisplayMetrics().heightPixels);
                    while (maxSide / (sample * 2) >= screenMax) sample *= 2;
                    BitmapFactory.Options o2 = new BitmapFactory.Options();
                    o2.inSampleSize = sample;
                    bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o2);
                }
            } catch (Exception ignored) {}
            final Bitmap result = bmp;
            runOnUiThread(() -> {
                if (result != null) {
                    imageView.setImageBitmap(result);
                    tvTitle.setVisibility(View.VISIBLE);
                } else {
                    tvTitle.setText("图片加载失败，请检查链接");
                    tvTitle.setVisibility(View.VISIBLE);
                }
            });
        }, "ImageLoader").start();
    }

    private static byte[] fetch(String uri) throws Exception {
        if (uri.startsWith("file://")) {
            InputStream is = new java.io.FileInputStream(uri.substring(7));
            return readAll(is);
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(uri).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("User-Agent", "TVCast/1.0");
        int code = conn.getResponseCode();
        if (code != 200) return null;
        return readAll(conn.getInputStream());
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int r;
        while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
        is.close();
        return bos.toByteArray();
    }
}
