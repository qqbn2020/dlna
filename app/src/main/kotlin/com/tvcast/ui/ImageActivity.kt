package com.tvcast.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.tvcast.R
import com.tvcast.player.PlayerManager
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 全屏图片投屏页：接收相册/幻灯片推送（DLNA image 类型或图片扩展名 URL）。
 * 后台线程解码，按屏幕尺寸下采样；按任意键/返回键退出，播放继续不受影响。
 */
class ImageActivity : Activity() {

    private lateinit var imageView: ImageView
    private lateinit var tvTitle: TextView

    /** 重复推送时刷新图片：记录 URI，变化才重新加载。 */
    private var loadedUri: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        root.setBackgroundColor(0xFF000000.toInt())

        imageView = ImageView(this)
        imageView.adjustViewBounds = true
        root.addView(
            imageView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        tvTitle = TextView(this)
        tvTitle.setTextColor(0xFFFFFFFF.toInt())
        tvTitle.textSize = 16f
        tvTitle.setBackgroundColor(0x66000000)
        tvTitle.setPadding(32, 16, 32, 16)
        val titleLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        )
        titleLp.setMargins(48, 48, 48, 48)
        root.addView(tvTitle, titleLp)

        setContentView(root)
        root.keepScreenOn = true

        val title = PlayerManager.get().currentTitle
        tvTitle.text = if (title.isEmpty()) getString(R.string.image_title) else title
        tvTitle.setOnClickListener { tvTitle.visibility = View.GONE }
    }

    /** 兑现"按任意键退出"的说明；音量键交给系统处理，不拦截。 */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return super.onKeyDown(keyCode, event)
        }
        finish()
        return true
    }

    override fun onResume() {
        super.onResume()
        loadImage()
    }

    private fun loadImage() {
        // 图片 URI 由 SoapActionHandler/网页推屏写入 pendingImageUri
        val uri = PlayerManager.get().pendingImageUri
        if (uri == loadedUri) return
        loadedUri = uri
        tvTitle.text = getString(R.string.image_loading)
        tvTitle.visibility = View.VISIBLE
        Thread({
            var bmp: Bitmap? = null
            try {
                val bytes = fetch(uri)
                if (bytes != null) {
                    // 下采样：先解码边界
                    val o = BitmapFactory.Options()
                    o.inJustDecodeBounds = true
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                    var sample = 1
                    val maxSide = maxOf(o.outWidth, o.outHeight)
                    val screenMax = maxOf(
                        resources.displayMetrics.widthPixels,
                        resources.displayMetrics.heightPixels
                    )
                    while (maxSide / (sample * 2) >= screenMax) sample *= 2
                    val o2 = BitmapFactory.Options()
                    o2.inSampleSize = sample
                    bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
                }
            } catch (ignored: Exception) {
            }
            val result = bmp
            runOnUiThread {
                if (result != null) {
                    imageView.setImageBitmap(result)
                    val t = PlayerManager.get().currentTitle
                    tvTitle.text = if (t.isEmpty()) getString(R.string.image_title) else t
                    tvTitle.visibility = View.VISIBLE
                } else {
                    tvTitle.text = getString(R.string.image_failed)
                    tvTitle.visibility = View.VISIBLE
                }
            }
        }, "ImageLoader").start()
    }

    companion object {
        @Throws(Exception::class)
        private fun fetch(uri: String): ByteArray? {
            if (uri.startsWith("file://")) {
                return readAll(FileInputStream(uri.substring(7)))
            }
            val conn = URL(uri).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.setRequestProperty("User-Agent", "TVCast/1.0")
            if (conn.responseCode != 200) return null
            return readAll(conn.inputStream)
        }

        @Throws(Exception::class)
        private fun readAll(input: InputStream): ByteArray {
            val bos = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                bos.write(buf, 0, r)
            }
            input.close()
            return bos.toByteArray()
        }
    }
}
