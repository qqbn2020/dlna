package com.tvcast.ui;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

import androidx.media3.ui.PlayerView;

import com.tvcast.R;
import com.tvcast.player.PlayerManager;

/**
 * 全屏播放页：
 *  - PlayerView 带媒体3遥控条，遥控器 OK 键呼出，左右键快进快退，下键暂停/恢复；
 *  - 返回键退出页面但播放不中断（投屏继续，回到待机页）。
 */
public class PlayerActivity extends Activity {

    private PlayerView playerView;
    private TextView tvTitle;

    private final PlayerManager.Listener uiListener = new PlayerManager.Listener() {
        @Override
        public void onTransportStateChanged(String state, String title) {
            runOnUiThread(() -> {
                if (tvTitle != null) {
                    String t = PlayerManager.get().getCurrentTitle();
                    tvTitle.setText(t.isEmpty() ? "投屏播放中" : t);
                }
            });
        }

        @Override
        public void onLaunchPlayback() { }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_player);
        playerView = findViewById(R.id.player_view);
        tvTitle = findViewById(R.id.tv_title);
        // 播放期间保持屏幕常亮
        playerView.setKeepScreenOn(true);
        PlayerManager.get().addListener(uiListener);
    }

    @Override
    protected void onResume() {
        super.onResume();
        PlayerManager pm = PlayerManager.get();
        pm.init(getApplication());
        playerView.setPlayer(pm.getPlayer());
        String t = pm.getCurrentTitle();
        tvTitle.setText(t.isEmpty() ? "投屏播放中" : t);
    }

    @Override
    protected void onPause() {
        // 解绑视图但不停播放：后台继续投屏
        playerView.setPlayer(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        PlayerManager.get().removeListener(uiListener);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // 返回待机页，播放继续（不调用 stop）
        super.onBackPressed();
    }
}
