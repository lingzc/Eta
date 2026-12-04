package io.github.mangi.eta.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 负责无障碍整屏截图（虚拟屏回退）、按窗口去浮层合图截图，以及
 * Android 13 + Root 下的整屏涂黑回退（[RootScreenshotFallback]）。
 * 保持在工作线程等待回调、在有界后台线程复制硬件位图，避免阻塞主线程。
 */
internal class AccessibilityScreenshotCapturer(
    private val service: AccessibilityService,
    private val screenshotExecutor: ExecutorService,
) {

    fun captureDisplayScreenshot(displayId: Int): AgentAccessibilityService.ScreenshotCaptureResult {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return AgentAccessibilityService.ScreenshotCaptureResult.unavailable()
        }
        val latch = CountDownLatch(1)
        var bitmap: Bitmap? = null
        var failureCode: Int? = null
        runCatching {
            service.takeScreenshot(
                displayId,
                screenshotExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            bitmap = convertToSoftwareBitmap(screenshot)
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        failureCode = errorCode
                        latch.countDown()
                    }
                },
            )
        }.onFailure {
            failureCode = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
            latch.countDown()
        }
        val completed = try {
            latch.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        val captured = bitmap
        return AgentAccessibilityService.ScreenshotCaptureResult(
            bitmap = captured,
            complete = completed && captured != null,
            expectedWindows = 1,
            capturedWindows = if (captured != null) 1 else 0,
            missingWindowIds = if (captured != null) emptyList() else listOf(displayId),
            failureCodes = failureCode?.let { mapOf(displayId to it) }.orEmpty(),
            timedOut = !completed,
            criticalWindowMissing = captured == null,
        )
    }

    fun captureScreenshotExcludingOverlays(
        excludedPackages: Set<String> = emptySet(),
        // Android 13 的 Root 整屏回退所需的 Root 通道，由调用方在 Root 可用时注入；为空即不截图。
        // 必须排在 onWindowsSubmitted 之前：调用方以尾随 lambda 传入该回调。
        rootRunner: RootScreenshotFallback.RootBytesRunner? = null,
        onWindowsSubmitted: (() -> Unit)? = null,
    ): AgentAccessibilityService.ScreenshotCaptureResult {
        val windowsSubmitted = AtomicBoolean(false)
        fun signalWindowsSubmitted() {
            if (windowsSubmitted.compareAndSet(false, true)) {
                runCatching { onWindowsSubmitted?.invoke() }
            }
        }
        // Android 13 没有逐窗口截图 API；若有 Root，走 [RootScreenshotFallback] 整屏截图
        // 并把必须排除的浮层区域涂黑，同样满足排除合同；无 Root 才返回不可用。
        val legacyRootPath = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        if (!legacyRootPath && Looper.myLooper() == Looper.getMainLooper()) {
            return AgentAccessibilityService.ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        }
        val startedAt = SystemClock.elapsedRealtime()
        val allWindows = service.windows
            ?: return AgentAccessibilityService.ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return AgentAccessibilityService.ScreenshotCaptureResult.unavailable().also {
                allWindows.forEach { window -> runCatching { window.recycle() } }
                signalWindowsSubmitted()
            }
        val point = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(point)
        val screenW = point.x
        val screenH = point.y
        if (screenW <= 0 || screenH <= 0) {
            allWindows.forEach { window -> runCatching { window.recycle() } }
            return AgentAccessibilityService.ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        }
        val screenBounds = Rect(0, 0, screenW, screenH)

        // 只过滤能确认属于 Eta 的无障碍 overlay；第三方 overlay 必须保留，
        // 否则截图与实际接收坐标手势的窗口会不一致。
        val windowPackages = allWindows.associate { window ->
            window.id to window.root?.packageName?.toString()
        }
        val windowDecisions = allWindows.associate { window ->
            window.id to ScreenshotWindowPolicy.decide(
                isAccessibilityOverlay =
                    window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                isApplicationWindow = window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                active = window.isActive,
                focused = window.isFocused,
                resolvedPackage = windowPackages[window.id],
                ownPackage = service.packageName,
                excludedPackages = excludedPackages,
            )
        }
        val unknownRelevantWindowIds = windowDecisions
            .filterValues { decision ->
                decision == ScreenshotWindowPolicy.Decision.BLOCK_UNKNOWN
            }
            .keys
            .toList()
        if (unknownRelevantWindowIds.isNotEmpty()) {
            val expectedWindows = allWindows.size
            allWindows.forEach { window -> runCatching { window.recycle() } }
            AndroidAgentLogger.warn(
                "Agent accessibility action=capture_screenshot outcome=failed " +
                    "reason=unknown_relevant_window_during_exclusion " +
                    "windows=${unknownRelevantWindowIds.size}",
            )
            return AgentAccessibilityService.ScreenshotCaptureResult.blockedByUnknownWindow(
                expectedWindows = expectedWindows,
                windowIds = unknownRelevantWindowIds,
            ).also { signalWindowsSubmitted() }
        }
        val captureWindows = allWindows.mapNotNull { window ->
            if (windowDecisions[window.id] == ScreenshotWindowPolicy.Decision.EXCLUDE) {
                return@mapNotNull null
            }
            val bounds = Rect().also(window::getBoundsInScreen)
            if (
                bounds.width() <= 0 ||
                bounds.height() <= 0 ||
                !Rect.intersects(bounds, screenBounds)
            ) {
                return@mapNotNull null
            }
            ScreenshotWindow(
                id = window.id,
                layer = window.layer,
                type = window.type,
                bounds = bounds,
                active = window.isActive,
                focused = window.isFocused,
            )
        }.distinctBy { window -> window.id }.sortedBy { window -> window.layer }
        if (captureWindows.isEmpty()) {
            allWindows.forEach { window -> runCatching { window.recycle() } }
            return AgentAccessibilityService.ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        }
        if (legacyRootPath) {
            val excludeBounds = allWindows.mapNotNull { window ->
                if (windowDecisions[window.id] != ScreenshotWindowPolicy.Decision.EXCLUDE) {
                    return@mapNotNull null
                }
                val bounds = Rect().also(window::getBoundsInScreen)
                if (bounds.isEmpty || !Rect.intersects(bounds, screenBounds)) null else bounds
            }
            val bitmap = if (rootRunner != null) {
                RootScreenshotFallback.capture(screenBounds, excludeBounds, rootRunner)
            } else {
                null
            }
            // 截图完成后才允许恢复 Eta 浮层，避免把入口浮层拍进画面。
            signalWindowsSubmitted()
            allWindows.forEach { window -> runCatching { window.recycle() } }
            AndroidAgentLogger.debug {
                "Agent accessibility action=capture_screenshot outcome=legacy_root " +
                    "allWindows=${allWindows.size} validWindows=${captureWindows.size} " +
                    "excludedBounds=${excludeBounds.size} rootRunner=${rootRunner != null} " +
                    "captured=${bitmap != null}"
            }
            return AgentAccessibilityService.ScreenshotCaptureResult(
                bitmap = bitmap,
                complete = bitmap != null,
                expectedWindows = captureWindows.size,
                capturedWindows = if (bitmap != null) captureWindows.size else 0,
                missingWindowIds = if (bitmap != null) emptyList() else listOf(-1),
                failureCodes = if (bitmap != null) {
                    emptyMap()
                } else {
                    mapOf(-1 to AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                },
                timedOut = false,
                criticalWindowMissing = bitmap == null,
            )
        }
        val topApplicationWindowId = captureWindows
            .filter { window -> window.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .maxByOrNull(ScreenshotWindow::layer)
            ?.id
            ?: captureWindows.maxByOrNull(ScreenshotWindow::layer)?.id
        val criticalWindowIds = captureWindows
            .asSequence()
            .filter { window ->
                window.id == topApplicationWindowId || window.active || window.focused
            }
            .map(ScreenshotWindow::id)
            .toSet()

        val latch = CountDownLatch(captureWindows.size)
        val screenshots = mutableMapOf<Int, Pair<Bitmap, Rect>>()
        val failures = mutableMapOf<Int, Int>()
        val lock = Any()
        val acceptingResults = AtomicBoolean(true)

        for (window in captureWindows) {
            runCatching {
                service.takeScreenshotOfWindow(
                    window.id,
                    screenshotExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            try {
                                val sw = convertToSoftwareBitmap(screenshot)
                                    ?: throw IllegalStateException("screenshot bitmap unavailable")
                                var retained = false
                                synchronized(lock) {
                                    if (acceptingResults.get()) {
                                        screenshots[window.id] = sw to Rect(window.bounds)
                                        retained = true
                                    }
                                }
                                if (!retained && !sw.isRecycled) sw.recycle()
                            } catch (_: Exception) {
                                synchronized(lock) {
                                    if (acceptingResults.get()) {
                                        failures[window.id] = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
                                    }
                                }
                            } finally {
                                latch.countDown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            synchronized(lock) {
                                if (acceptingResults.get()) failures[window.id] = errorCode
                            }
                            latch.countDown()
                        }
                    },
                )
            }.onFailure {
                synchronized(lock) {
                    if (acceptingResults.get()) {
                        failures[window.id] = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
                    }
                }
                latch.countDown()
            }
        }
        // 窗口 ID 已固定并全部提交后即可显示 Eta；后续合并和编码不会再把入口浮层拍进去。
        signalWindowsSubmitted()
        val completed = try {
            latch.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        acceptingResults.set(false)
        val captured = synchronized(lock) {
            screenshots.toMap().also { screenshots.clear() }
        }
        val capturedIds = captured.keys
        val missingIds = captureWindows.map(ScreenshotWindow::id).filterNot(capturedIds::contains)
        val criticalWindowMissing = missingIds.any(criticalWindowIds::contains)
        val merged = if (captured.isEmpty() || criticalWindowMissing) {
            null
        } else {
            mergeScreenshots(captured, captureWindows, screenW, screenH)
        }
        val failureCodes = synchronized(lock) { failures.toMap() }
        val complete = completed && missingIds.isEmpty() && merged != null
        AndroidAgentLogger.debug {
            "Agent accessibility action=capture_screenshot outcome=merged " +
                "allWindows=${allWindows.size} validWindows=${captureWindows.size} " +
                "excludedPackages=${excludedPackages.size} " +
                "completed=$completed screenshots=${captured.size} " +
                "complete=$complete criticalMissing=$criticalWindowMissing " +
                "screen=${screenW}x${screenH} merged=${merged?.width}x${merged?.height} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}"
        }
        captured.values.forEach { (bitmap, _) ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        allWindows.forEach { window -> runCatching { window.recycle() } }
        return AgentAccessibilityService.ScreenshotCaptureResult(
            bitmap = merged,
            complete = complete,
            expectedWindows = captureWindows.size,
            capturedWindows = captured.size,
            missingWindowIds = missingIds,
            failureCodes = failureCodes,
            timedOut = !completed,
            criticalWindowMissing = criticalWindowMissing,
        )
    }

    private fun convertToSoftwareBitmap(screenshot: AccessibilityService.ScreenshotResult): Bitmap? =
        screenshot.hardwareBuffer.use { hardwareBuffer ->
            val wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                ?: return@use null
            try {
                if (wrapped.config == Bitmap.Config.HARDWARE) {
                    wrapped.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    wrapped
                }
            } finally {
                if (wrapped.config == Bitmap.Config.HARDWARE && !wrapped.isRecycled) {
                    wrapped.recycle()
                }
            }
        }

    private fun mergeScreenshots(
        screenshots: Map<Int, Pair<Bitmap, Rect>>,
        sortedWindows: List<ScreenshotWindow>,
        screenWidth: Int,
        screenHeight: Int,
    ): Bitmap? {
        var merged: Bitmap? = null
        return try {
            val output = Bitmap.createBitmap(screenWidth, screenHeight, Bitmap.Config.ARGB_8888)
            merged = output
            val canvas = Canvas(output)
            canvas.drawColor(Color.BLACK)
            val occlusionPaint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.FILL
            }
            for (window in sortedWindows) {
                val pair = screenshots[window.id]
                if (pair == null) {
                    // 上层窗口抓取失败时必须遮住其区域，不能向模型暴露实际已被遮挡的底层界面。
                    canvas.drawRect(RectF(window.bounds), occlusionPaint)
                } else {
                    val (bmp, bounds) = pair
                    if (bmp.isRecycled) continue
                    // 把窗口 bitmap 缩放到其 bounds 尺寸绘制，处理 takeScreenshotOfWindow
                    // 返回尺寸与 bounds 不一致（逻辑像素 vs 物理像素）的情况。
                    val src = Rect(0, 0, bmp.width, bmp.height)
                    canvas.drawBitmap(bmp, src, RectF(bounds), null)
                }
            }
            output
        } catch (_: Exception) {
            merged?.takeUnless(Bitmap::isRecycled)?.recycle()
            null
        }
    }

    private data class ScreenshotWindow(
        val id: Int,
        val layer: Int,
        val type: Int,
        val bounds: Rect,
        val active: Boolean,
        val focused: Boolean,
    )
}
