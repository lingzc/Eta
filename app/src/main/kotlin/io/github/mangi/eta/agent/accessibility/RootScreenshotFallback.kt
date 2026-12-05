package io.github.mangi.eta.agent.accessibility

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import io.github.mangi.eta.core.AndroidAgentLogger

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
 * Root 命令由调用方通过 [RootBytesRunner] 注入，复用 App 已验证可用的 Root 通道
 * （进程管理、Root 确认信封、并发排空 stderr）；不在这里另起裸 `su` 进程——两条通道
 * 的环境与行为并不等价，各自为政会让失败原因无法定位。是否可用由调用方判断，
 * 本类不缓存任何"没有 Root"的结论，避免一次瞬时失败被永久记住。
 */
internal object RootScreenshotFallback {

    private const val SCREENCAP_TIMEOUT_MS = 8_000L

    /** 调用方注入的 Root 命令执行器。只执行 App 内部构造的固定命令。 */
    fun interface RootBytesRunner {
        /**
         * 返回退出码与 stdout 字节。失败时 [exitCode] 非 0 或 [output] 为空；
         * 超时按非 0 退出码上报，不得抛出模型可控的数据。
         */
        fun run(command: String, timeoutMs: Long): Outcome
    }

    data class Outcome(val exitCode: Int, val output: ByteArray)

    /**
     * 整屏截图并把 [excludeBounds]（逻辑像素）区域涂黑。
     * 失败返回 null，并以 warn 级别记录具体原因，供 logcat（tag=Eta）排查。
     */
    fun capture(screenBounds: Rect, excludeBounds: List<Rect>, runner: RootBytesRunner): Bitmap? {
        if (screenBounds.width() <= 0 || screenBounds.height() <= 0) {
            fail("reason=invalid_screen_bounds screen=${screenBounds.width()}x${screenBounds.height()}")
            return null
        }
        val result = try {
            runner.run("screencap -p", SCREENCAP_TIMEOUT_MS)
        } catch (throwable: Throwable) {
            fail("reason=runner_threw type=${throwable.javaClass.simpleName}")
            return null
        }
        if (result.exitCode != 0 || result.output.isEmpty()) {
            fail("reason=screencap_failed exit=${result.exitCode} outputBytes=${result.output.size}")
            return null
        }
        val raw = try {
            BitmapFactory.decodeByteArray(result.output, 0, result.output.size)
        } catch (throwable: Throwable) {
            fail("reason=decode_threw type=${throwable.javaClass.simpleName} inputBytes=${result.output.size}")
            null
        }
        if (raw == null) {
            fail("reason=decode_failed inputBytes=${result.output.size}")
            return null
        }
        // 没有需要涂黑的区域：直接返回原图，不做整屏位图拷贝。
        if (excludeBounds.isEmpty()) {
            AndroidAgentLogger.debug {
                "Agent accessibility action=root_screenshot outcome=completed " +
                    "image=${raw.width}x${raw.height} excludedBounds=0 masked=false"
            }
            return raw
        }
        // screencap 解码出的位图不可变，Canvas 构造函数对其会抛 IllegalStateException，
        // 必须先复制为可变副本再涂黑。
        var working: Bitmap? = null
        return try {
            val scaleX = raw.width.toFloat() / screenBounds.width()
            val scaleY = raw.height.toFloat() / screenBounds.height()
            val mutable = raw.copy(Bitmap.Config.ARGB_8888, true)
            working = mutable
            if (!raw.isRecycled) raw.recycle()
            val canvas = Canvas(mutable)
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
            AndroidAgentLogger.debug {
                "Agent accessibility action=root_screenshot outcome=completed " +
                    "image=${mutable.width}x${mutable.height} excludedBounds=${excludeBounds.size} " +
                    "scale=$scaleX,$scaleY masked=true"
            }
            mutable
        } catch (throwable: Throwable) {
            working?.takeUnless { it.isRecycled }?.recycle()
            raw.takeUnless { it.isRecycled }?.recycle()
            fail("reason=mask_failed type=${throwable.javaClass.simpleName} excludedBounds=${excludeBounds.size}")
            null
        }
    }

    private fun fail(detail: String) {
        AndroidAgentLogger.warn("Agent accessibility action=root_screenshot outcome=failed $detail")
    }
}
