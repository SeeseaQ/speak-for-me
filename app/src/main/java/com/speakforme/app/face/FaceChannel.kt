package com.speakforme.app.face

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.speakforme.app.core.FaceChannelParams
import com.speakforme.app.core.FaceExpression
import com.speakforme.app.core.FaceGesture
import com.speakforme.app.core.FaceGestureDetector
import com.speakforme.app.core.HeadPose
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 面部通道 —— 把「摄像头 → MediaPipe → 判定层」串成一条线。
 *
 * ★ 什么时候开它（这是产品决定，不是技术决定）：
 *   **只在「等待病人应答」的那个窗口里开。**
 *   不是全天候开着 —— 原因是 ① 费电 ② 摄像头的存在感（老人会觉得被盯着）
 *   ③ 全天候看只会多出噪声，判定要的本来也只是那几秒。
 *   ⇒ 由主流程在提问后调 [startListening]，拿到应答或超时后调 [stopListening]。
 *
 * ⚠️ 三个它**不做**的事：
 *   ① 不自己决定"这算不算应答" —— 交给 [FaceGestureDetector]，它是有单测的纯逻辑
 *   ② 不弹窗、不提示 —— 界面的事归主流程
 *   ③ 不抢按钮 —— 按键永远可用是底线，这条通道只是并行的第二路
 *
 * ─── 权限 ───
 *   本类**不申请**权限，只检查。申请时机由界面决定（必须在首次初始化那个
 *   "请选择交互方式"的弹窗里，家属勾了面部通道之后才申请 —— 先讲清楚用途再要权限）。
 *   没权限时 [startListening] 直接返回 false，主流程就当这条通道不存在。
 */
class FaceChannel(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onGesture: (FaceGesture) -> Unit,
    /** 通道可用性变化（比如中途相机被别的 App 抢走），给界面提示用。 */
    private val onAvailabilityChanged: (available: Boolean, reason: String?) -> Unit = { _, _ -> },
    /**
     * 每一帧看见的整张脸（52 项表情系数 + 姿态）。
     *
     * ★ 它和 [onGesture] 是**两种粒度**：
     *   [onGesture] 报的是「他做出了四种约定动作里的哪一个」（离散、我们定的）；
     *   这一条报的是「他的脸此刻是什么样」（连续、不预设任何意思）。
     *   对做不出那四种动作的病人，只有后者能用。
     *
     * ⚠️ 回调在**相机线程**，不是主线程 —— 与 `VoiceAnswer.listen` 不同
     *    （那边保证主线程）。调用方要碰界面必须自己 post。
     *
     * ⚠️ 带默认值 ⇒ 已有调用方一行都不用改。
     */
    private val onExpression: (FaceExpression) -> Unit = { _ -> },
) {

    companion object {
        private const val TAG = "FaceChannel"

        /**
         * 分析帧的目标分辨率。
         * ⚠️ 刻意用 640×480 而不是相机默认的高分辨率：
         *    MediaPipe 内部会把图像缩到 192×192 / 256×256 再推理，
         *    给再大的图只是白白多花转换与内存的时间。480p 对"看清一张脸"绰绰有余。
         */
        private val TARGET_RESOLUTION = Size(640, 480)

        /** 没权限时的说法（给家属看的人话，不是系统提示）。 */
        fun missingPermissionReason(): String = "还没有允许使用摄像头"
    }

    private val detector = FaceGestureDetector(FaceChannelParams())

    private var landmarker: FaceLandmarkerHelper? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** 这一轮是否在听。 */
    private var listening = false

    /** 上一次真正把帧送进模型的时间 —— 用来限流。 */
    private var lastForwardedAtMs = 0L

    /**
     * 帧限流间隔。
     * ★ 为什么限流：摄像头能出 30fps，但"点头"这个动作持续几百毫秒，
     *   10fps（每 100ms 一帧）完全够用。不加限流的话，CPU 全被推理吃掉，
     *   而床边设备还要同时跑语音、TTS、界面。
     */
    private val frameIntervalMs = 100L

    private var cachedBitmap: Bitmap? = null

    /** 相机绑定必须回主线程（CameraX 的硬要求）。 */
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // ------------------------------------------------------------ 权限

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    // ------------------------------------------------------------ 生命周期

    /**
     * 开始听（在提问之后调）。
     *
     * @return 是否真的开始听了。false = 这条通道此刻用不了（没权限 / 初始化失败），
     *         主流程应当静默继续 —— **不要**弹错误框打断老人，按钮永远是兜底。
     */
    fun startListening(): Boolean {
        if (listening) return true

        if (!hasCameraPermission()) {
            onAvailabilityChanged(false, missingPermissionReason())
            return false
        }

        val helper = landmarker ?: FaceLandmarkerHelper(
            context = context,
            onResult = ::onFrameResult,
            // 荣耀等机型会把 App 自己的日志滤掉 —— 错误必须能在界面上看到，见「认识您」页的诊断栏
            onError = { lastError = it },
            onExpression = ::forwardExpression,
        ).also { landmarker = it }

        if (!helper.init()) {
            // 模型起不来 —— 明确告诉上层这条通道没了，但**不影响**其它通道
            onAvailabilityChanged(false, helper.failureReason)
            return false
        }

        // ★ 每一轮开始前必须重置判定器：
        //   上一问残留的姿态/眨眼时间会算进这一问，
        //   典型症状是「刚问完就立刻收到一个应答」，而老人根本没动。
        detector.reset()

        // ⚠️ listening 必须在 bindCamera **之前**置真：
        //    相机绑定是异步的（见 bindCamera），回调里靠 listening 判断
        //    "这一问还在不在听"。后置的话回调会以为已经取消，永远绑不上。
        listening = true

        return try {
            bindCamera(helper)
            onAvailabilityChanged(true, null)
            true
        } catch (e: Exception) {
            Log.e(TAG, "打开摄像头失败", e)
            listening = false
            onAvailabilityChanged(false, "摄像头打不开，可能被别的应用占着")
            false
        }
    }

    /** 停止听（拿到应答 / 超时后调）。幂等。 */
    fun stopListening() {
        if (!listening) return
        listening = false
        try {
            analysis?.clearAnalyzer()
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            Log.w(TAG, "关闭摄像头时出错", e)
        }
        analysis = null
        detector.reset()
    }

    private fun bindCamera(helper: FaceLandmarkerHelper) {
        // ★ ProcessCameraProvider 的获取是**异步**的。
        //   `future.get()` 在主线程上会阻塞相机初始化（几十到几百毫秒），
        //   这一问的音频已经在放了，阻塞会让提示音卡住。
        //   ⇒ 用官方回调：拿到 provider 之后再在主线程绑定。
        val cached = cameraProvider
        if (cached != null) {
            attach(cached)
            return
        }

        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                // 回调不一定在主线程，绑定必须回主线程
                mainHandler.post {
                    // 期间用户可能已经取消了这一问 —— 那就别再绑相机的占用
                    if (listening) {
                        try {
                            attach(provider)
                        } catch (e: Exception) {
                            Log.e(TAG, "绑定相机失败", e)
                            listening = false
                            onAvailabilityChanged(false, "摄像头打不开，可能被别的应用占着")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "取相机服务失败", e)
                listening = false
                onAvailabilityChanged(false, "摄像头打不开")
            }
        }, ContextCompat.getMainExecutor(context))

        // 绑定是异步完成的，这里先把 listening 立起来，
        // 否则回调里的 `if (listening)` 会立刻返回、永远绑不上。
        analysisUseCaseFor(helper)?.let { analysis = it }
    }

    private fun attach(provider: ProcessCameraProvider) {
        val useCase = analysis ?: return
        provider.unbindAll()
        provider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_FRONT_CAMERA,
            useCase,
        )
    }

    private fun analysisUseCaseFor(helper: FaceLandmarkerHelper): ImageAnalysis? {
        val analysisUseCase = ImageAnalysis.Builder()
            // 分辨率用 ResolutionSelector（新的官方方式）。
            // 旧的 setTargetResolution(Size) 在 1.3 起已废弃：
            // 它按"最接近的尺寸"匹配，有些机型会挑一个很大的尺寸导致帧转换变慢。
            // 这里改成"目标就是 640×480 这一档"。
            .setResolutionSelector(
                androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        androidx.camera.core.resolutionselector.ResolutionStrategy(
                            TARGET_RESOLUTION,
                            androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        )
                    )
                    .build()
            )
            // 只留最新的帧：推理来不及就丢帧，绝不排队 ——
            // 排队会让"识别结果"落后画面几百毫秒，等于用旧姿态判当前动作。
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            // 🔴 关键：让 CameraX 直接给 RGBA_8888，而不是默认的 YUV_420_888。
            //    原因（2026-10-09 实测踩到）：CameraX 1.3.4 **没有** `ImageProxy.toBitmap()`
            //    扩展（那是 1.4.0 才加的），而自己写 YUV→RGB 是个经典坑 ——
            //    不同机型 stride 对不齐、UV 交错顺序不同，在一台机器上跑得好、
            //    换台机器就出条纹，而识别质量下降是**看不出来**的。
            //    让 CameraX 自己做转换是唯一省事且跨机型可靠的路。
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()

        analysisUseCase.setAnalyzer(analysisExecutor) { imageProxy ->
            try {
                forwardFrame(imageProxy, helper)
            } catch (e: Exception) {
                Log.w(TAG, "处理这一帧出错，跳过", e)
            } finally {
                imageProxy.close()
            }
        }
        return analysisUseCase
    }

    private fun forwardFrame(imageProxy: ImageProxy, helper: FaceLandmarkerHelper) {
        if (!listening) return

        val now = SystemClock.uptimeMillis()
        if (now - lastForwardedAtMs < frameIntervalMs) return
        lastForwardedAtMs = now

        val bitmap = imageProxy.toBitmapCompat() ?: return
        // 前置摄像头是镜像的。姿态解算对镜像**不敏感**（yaw 的正负号会翻，
        // 但判定层只关心"左右各摆了多少度"，取的是绝对值 —— 见
        // FaceGestureDetector.resolveHeadGesture）。所以这里不做额外翻转，
        // 少一次像素操作。
        framesSent++
        helper.detect(bitmap, now)
    }

    /** MediaPipe 回调 → 判定层 → 上层。 */
    private fun onFrameResult(pose: HeadPose?, eyeClosure: Float) {
        if (!listening) return

        if (pose == null) {
            // 没看到脸（转头了 / 光线太暗 / 摄像头被挡）。
            // ⚠️ 必须显式告诉判定层，不能让它自己超时 ——
            //    "看不到脸"和"看到一张静止的脸"在数据上都是"没变化"，含义完全相反。
            detector.onFaceLost()
            return
        }

        val gesture = detector.onFrame(SystemClock.uptimeMillis(), pose, eyeClosure)
        if (gesture != null) {
            // ⚠️ 只**上报**，不在这里停止监听 ——
            //    因为面部通道要做回显确认（"您是点头了吗？"再确认一次），
            //    由主流程决定是结束还是继续。这里擅自停掉会让确认环节拿不到第二下。
            onGesture(gesture)
        }
    }

    /**
     * 整张脸 → 上层。
     *
     * ⚠️ 这一路**不经过判定器**：`FaceGestureDetector` 要的是"四种动作里有没有做出来"，
     *    而这里要的是"脸上现在是什么样"，两者互不干涉。
     *    所以它既不调 `detector.onFrame`，也不受 `detector` 的冷却影响 ——
     *    冷却期是给"一次动作不许被算两次"用的，不该顺手把观察也掐掉。
     */
    private fun forwardExpression(e: FaceExpression) {
        if (!listening) return
        onExpression(e)
    }

    /** 彻底释放。Activity/Service 销毁时调。 */
    fun release() {
        stopListening()
        landmarker?.close()
        landmarker = null
        analysisExecutor.shutdown()
        cachedBitmap = null
    }

    // ------------------------------------------------------- ImageProxy → Bitmap

    /**
     * RGBA_8888 的 [ImageProxy] → Bitmap。
     *
     * ★ 为什么不用 MediaPipe 的 MPImage 直吃 YUV：
     *   那条路要在创建时就精确知道格式、stride、旋转，任何一个对不上都表现为
     *   "识别率变差"而不是报错 —— 属最难查的一类问题。
     *   走 Bitmap 虽然多一次拷贝（480p 约 1ms），但行为完全确定。
     *
     * ⚠️ 输出格式已在 [bindCamera] 里设成 RGBA_8888，所以这里**只需要**把
     *    唯一那个平面拷进 bitmap。不要再判断 pixelStride == 4 之类的 ——
     *    格式是我们自己指定的，那种"防御性代码"只会掩盖真正的错误。
     *
     * ⚠️ 旋转：按 `imageInfo.rotationDegrees` 照实摆正（见函数体内 2026-10-10 的说明）。
     *    是 0 时一行不多做；不是 0 时只转这一次 —— CameraX 没开 setOutputImageRotationEnabled，
     *    像素本身没被转过，不会「转两次」。
     */
    private fun ImageProxy.toBitmapCompat(): Bitmap? {
        val plane = planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        buffer.rewind()

        val w = width
        val h = height
        lastFrameInfo = FrameInfo(w, h, imageInfo.rotationDegrees, plane.rowStride)
        // 复用同一张 bitmap —— 10fps × 640×480 每帧新建会让 GC 频繁触发，床边设备会卡
        val bmp = cachedBitmap?.takeIf { it.width == w && it.height == h && !it.isRecycled }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { cachedBitmap = it }

        // 🔴 2026-10-10 真机：面部通道开着、摄像头也确实在用，点头却毫无反应。
        //    下面两处原先都是「假设成立就不处理」，而两个假设**都没在真机上核过**：
        //    ① 行宽：有的机型每行末尾有对齐填充（rowStride > w×4），整块拷会让每一行错位 ——
        //       画面变成斜条纹，模型找不到脸，**不报错**。
        //    ② 旋转：CameraX 的 ImageAnalysis **默认不旋转**像素（rotationDegrees 只是告知），
        //       竖屏前置镜头给出的通常是横躺的脸（270°）。原注释说「这里是 0」—— 没量过。
        //    两处都改成「照实读、需要才处理」：假设成立时一行不多做，不成立时把画面摆正。
        //    读数显示在「认识您」页的诊断栏里，以后不用再猜。
        val rowBytes = w * 4
        if (plane.rowStride == rowBytes) {
            bmp.copyPixelsFromBuffer(buffer)
        } else {
            val packed = java.nio.ByteBuffer.allocate(rowBytes * h)
            val row = ByteArray(rowBytes)
            for (y in 0 until h) {
                buffer.position(y * plane.rowStride)
                buffer.get(row, 0, rowBytes)
                packed.put(row)
            }
            packed.rewind()
            bmp.copyPixelsFromBuffer(packed)
        }

        val rot = imageInfo.rotationDegrees
        if (rot == 0) return bmp
        val m = android.graphics.Matrix().apply { postRotate(rot.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, w, h, m, false)
    }

    /** 最近一帧的原始读数 —— 只给诊断栏看。 */
    class FrameInfo(val width: Int, val height: Int, val rotation: Int, val rowStride: Int)

    @Volatile
    var lastFrameInfo: FrameInfo? = null
        private set

    /** MediaPipe 最近一次运行时报的错。null = 没报过。 */
    @Volatile
    var lastError: String? = null
        private set

    /** 送进模型的帧数（累计）。诊断栏拿它和「看到脸的帧数」比。 */
    @Volatile
    var framesSent: Long = 0
        private set
}
