package io.github.mangi.eta.agent.accessibility

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android 13（API < 34）下的 Root 整屏截图回退。
 *
 * 逐窗口截图 API（takeScreenshotOfWindow）是 Android 14 才有的；在 13 上若设备已 Root，
 * 可以用 `screencap` 拿到 SurfaceFlinger 合成后的整屏画面，再把"必须排除的浮层窗口"
 * （Eta 入口浮层与 excludedPackages 覆盖的窗口）区域涂黑——模型看到的与实际接收
 * 坐标手势的窗口保持一致，仍然满足 [ScreenshotWindowPolicy] 的排除合同：
 * - 未知第三方相关浮窗已在调用方被 [ScreenshotWindowPolicy.Decision.BLOCK_UNKNOWN]
 *   阻断，不会走到这里；
 * - EXCLUDE 决策的窗口区域全部涂黑，不会向模型泄露浮层内容；
 * - 其余窗口正常出现在截图中，与手势路由一致。
 *
 * 无 Root 的设备（su 执行失败一次即记忆）退回"截图不可用"，与旧行为一致。
 */
internal object RootScreenshotFallback {

    private const val SCREENCAP_TIMEOUT_MS = 8_000L

    private val noRootMemo = AtomicBoolean(false)

    fun usable(): Boolean = !noRootMemo.get()

    /** 整屏截图并把 [excludeBounds]（逻辑像素）区域涂黑，失败返回 null。 */
    fun capture(screenBounds: Rect, excludeBounds: List<Rect>): Bitmap? {
        if (noRootMemo.get()) return null
        if (screenBounds.width() <= 0 || screenBounds.height() <= 0) return null
        val result = runSuBytes("screencap -p", SCREENCAP_TIMEOUT_MS)
        if (result.exitCode != 0 || result.output.isEmpty()) {
            // su 不存在或被拒绝：记住结果，后续直接判不可用，避免每次截图都试 su。
            noRootMemo.set(true)
            return null
        }
        val raw = BitmapFactory.decodeByteArray(result.output, 0, result.output.size) ?: return null
        val output = try {
            // screencap 输出物理分辨率，无障碍窗口 bounds 是逻辑像素，按比例换算遮罩区域。
            val scaleX = raw.width.toFloat() / screenBounds.width()
            val scaleY = raw.height.toFloat() / screenBounds.height()
            val canvas = Canvas(raw)
            val maskPaint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.FILL
            }
            excludeBounds.forEach { bounds ->
                canvas.drawRect(
                    RectF(
                        bounds.left * scaleX,
                        bounds.top * scaleY,
                        bounds.right * scaleX,
                        bounds.bottom * scaleY,
                    ),
                    maskPaint,
                )
            }
            raw
        } catch (_: Throwable) {
            raw.takeUnless { it.isRecycled }?.recycle()
            return null
        }
        return output
    }

    private class ShellBytesResult(val exitCode: Int, val output: ByteArray)

    private fun runSuBytes(command: String, timeoutMs: Long): ShellBytesResult {
        return try {
            val process = ProcessBuilder("su", "-c", command).start()
            val output = process.inputStream.readBytes()
            val done = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done) {
                process.destroy()
                ShellBytesResult(-1, ByteArray(0))
            } else {
                ShellBytesResult(process.exitValue(), if (process.exitValue() == 0) output else ByteArray(0))
            }
        } catch (_: Throwable) {
            ShellBytesResult(-1, ByteArray(0))
        }
    }
}
