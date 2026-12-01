package com.example.screengemini

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.ai.client.generativeai.GenerativeModel
import com.google.ai.client.generativeai.type.content
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        // ここにGoogle AI Studioで取得したAPIキーを貼り付ける
        private const val GEMINI_API_KEY = "YOUR_GEMINI_API_KEY"
        private const val GEMINI_MODEL = "gemini-2.5-flash"
    }

    private lateinit var tvResult: TextView
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                startCaptureServiceAndCapture(result.resultCode, result.data!!)
            } else {
                tvResult.text = "画面キャプチャの許可がキャンセルされました。"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvResult = findViewById(R.id.tvResult)
        val btnCapture: Button = findViewById(R.id.btnCaptureAndAnalyze)

        mediaProjectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        btnCapture.setOnClickListener {
            if (GEMINI_API_KEY == "YOUR_GEMINI_API_KEY" || GEMINI_API_KEY.isBlank()) {
                tvResult.text = "MainActivity.kt の GEMINI_API_KEY を設定してください。"
                return@setOnClickListener
            }
            tvResult.text = "画面共有の許可を要求中..."
            screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
        }
    }

    private fun startCaptureServiceAndCapture(resultCode: Int, data: Intent) {
        val serviceIntent = Intent(this, ScreenCaptureService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        Handler(Looper.getMainLooper()).postDelayed({
            captureOnceAndSend(resultCode, data)
        }, 500)
    }

    private fun captureOnceAndSend(resultCode: Int, data: Intent) {
        try {
            val projection = mediaProjectionManager.getMediaProjection(resultCode, data)
            mediaProjection = projection

            val metrics: DisplayMetrics = resources.displayMetrics
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val density = metrics.densityDpi

            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader = reader

            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    cleanupCapture()
                }
            }, Handler(Looper.getMainLooper()))

            virtualDisplay = projection.createVirtualDisplay(
                "ScreenGeminiDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )

            reader.setOnImageAvailableListener({ ir ->
                val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                val bitmap = imageToBitmap(image, width, height)
                image.close()

                // 1枚取得したらリソースを解放してGeminiへ送信
                cleanupCapture()
                sendBitmapToGemini(bitmap)
            }, Handler(Looper.getMainLooper()))

        } catch (e: Exception) {
            cleanupCapture()
            tvResult.text = "キャプチャエラー: ${e.message}"
        }
    }

    private fun imageToBitmap(image: android.media.Image, width: Int, height: Int): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width

        val rawBitmap = Bitmap.createBitmap(
            width + rowPadding / pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        rawBitmap.copyPixelsFromBuffer(buffer)
        val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
        if (cropped != rawBitmap) {
            rawBitmap.recycle()
        }
        return cropped
    }

    private fun sendBitmapToGemini(bitmap: Bitmap) {
        tvResult.text = "画像をGeminiに送信中..."

        lifecycleScope.launch {
            try {
                val responseText = withContext(Dispatchers.IO) {
                    val model = GenerativeModel(
                        modelName = GEMINI_MODEL,
                        apiKey = GEMINI_API_KEY
                    )
                    val response = model.generateContent(
                        content {
                            image(bitmap)
                            text("この画面の内容を簡潔に説明してください。")
                        }
                    )
                    response.text ?: "テキスト応答が空でした。"
                }
                tvResult.text = responseText
            } catch (e: Exception) {
                tvResult.text = "Gemini APIエラー: ${e.message}"
            } finally {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }
    }

    private fun cleanupCapture() {
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            virtualDisplay?.release()
            virtualDisplay = null
            imageReader?.close()
            imageReader = null
            mediaProjection?.stop()
            mediaProjection = null
            stopService(Intent(this, ScreenCaptureService::class.java))
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        cleanupCapture()
        super.onDestroy()
    }
}
