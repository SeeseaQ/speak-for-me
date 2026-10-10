package com.speakforme.app.face

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import com.speakforme.app.core.FaceExpression

/**
 * MediaPipe Face Landmarker 的薄封装。
 *
 * ★ 这一层只干一件事：**把一帧画面变成 (头部姿态, 眼睛闭合分)**。
 *   它不做任何判定 —— "点头还是摇头"是 `core/FaceGestureDetector` 的事。
 *   分开的好处是：判定逻辑能在 JVM 上测（见 FacePoseMathTest / FaceGestureDetectorTest），
 *   而这一层只有真机能验，代码越薄越好。
 *
 * ⚠️ 生命周期很硬：这一层持有 MediaPipe 的原生资源，
 *    **必须**在退出时调 [close]，否则下一次创建会报 "already initialized"。
 *   所以它由 [FaceChannel] 持有，生命周期跟着摄像头的开关走。
 *
 * ─── 为什么用 LIVE_STREAM 模式 ───
 *   IMAGE / VIDEO 模式是**阻塞**的（调一次算一次，算完才返回）。
 *   床边设备要连续看着病人，阻塞会把相机线程卡死。
 *   LIVE_STREAM 是异步回调，丢帧也无所谓 —— 我们要的是"最近的姿态"，
 *   不是"每一帧都算到"。
 */
class FaceLandmarkerHelper(
    private val context: Context,
    private val onResult: (pose: com.speakforme.app.core.HeadPose?, eyeClosure: Float) -> Unit,
    private val onError: (String) -> Unit = {},
    /**
     * 每一帧看见的**整张脸**（52 项表情系数 + 当时的姿态）。
     *
     * ★ 为什么要多这一条出口：[onResult] 只吐「姿态 + 眼睛闭合度」两个数 ——
     *   那是为「判四种约定动作」准备的。而**按不了键、也做不出那四种动作**的病人
     *   （这个群里占相当一部分），我们只有把脸上的**全部读数**留下来，
     *   才谈得上去认「他是怎么表示是 / 不是的」。
     *
     * ⚠️ 这 52 项本来就已经算出来了（[FaceLandmarker.FaceLandmarkerOptions]
     *    里 `setOutputFaceBlendshapes(true)`），在此之前它们算完就被丢掉。
     *    所以这一路**不增加任何推理开销**，只是把已经在手里的东西送出去。
     *
     * ⚠️ 带默认值 ⇒ **已有调用方一行都不用改**。
     */
    private val onExpression: (FaceExpression) -> Unit = {},
) {

    companion object {
        private const val TAG = "FaceLandmarker"

        /** assets 里的模型文件名（见 tools/fetch_face_model.py）。 */
        const val MODEL_ASSET = "face_landmarker.task"

        /**
         * 检测阈值。
         * ⚠️ 都调高到 0.7（官方默认 0.5）：宁可不检测，
         *    也别在光线不好时把枕头褶皱认成一张脸。
         */
        private const val MIN_FACE_DETECTION_CONFIDENCE = 0.7f
        private const val MIN_FACE_PRESENCE_CONFIDENCE = 0.7f
        private const val MIN_TRACKING_CONFIDENCE = 0.7f

        /** 只认一张脸 —— 床边场景里本来就只该有一个病人。 */
        private const val NUM_FACES = 1
    }

    private var landmarker: FaceLandmarker? = null

    /** 是否已成功初始化（初始化失败时上层要能知道，好回退到按钮通道）。 */
    var isReady: Boolean = false
        private set

    /** 初始化失败的原因，给家属看的一句人话。 */
    var failureReason: String? = null
        private set

    /**
     * 初始化。失败**不抛异常**，而是把 [isReady] 置 false 并回 [failureReason] ——
     * 面部通道是一条**附加**通道，它起不来不该让整个 App 挂掉。
     */
    fun init(): Boolean {
        if (isReady) return true

        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                // CPU 优先：荣耀那台是骁龙，GPU delegate 在部分驱动上会 init 失败，
                // 而面部通道只要 10~20ms/帧就够用（我们不是 60fps 渲染场景）。
                .setDelegate(Delegate.CPU)
                .build()

            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setMinFaceDetectionConfidence(MIN_FACE_DETECTION_CONFIDENCE)
                .setMinFacePresenceConfidence(MIN_FACE_PRESENCE_CONFIDENCE)
                .setMinTrackingConfidence(MIN_TRACKING_CONFIDENCE)
                .setNumFaces(NUM_FACES)
                // 这两个必须都开 —— 我们的全部输入都来自它们
                .setOutputFaceBlendshapes(true)
                .setOutputFacialTransformationMatrixes(true)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setResultListener { result, _ -> handleResult(result) }
                .setErrorListener { e ->
                    Log.w(TAG, "MediaPipe 回调报错", e)
                    onError(e.message ?: "面部识别出错")
                }
                .build()

            landmarker = FaceLandmarker.createFromOptions(context, options)
            isReady = true
            failureReason = null
            Log.i(TAG, "面部模型加载成功")
            true
        } catch (e: IllegalStateException) {
            // 模型文件缺失或损坏 —— 最常见的就是忘了跑 fetch_face_model.py
            fail("面部模型没准备好，可能是安装包不完整")
            Log.e(TAG, "模型加载失败（assets 里有 face_landmarker.task 吗？）", e)
            false
        } catch (e: RuntimeException) {
            fail("这台手机不支持面部识别")
            Log.e(TAG, "模型加载失败（可能是 GPU/驱动不支持）", e)
            false
        } catch (e: Exception) {
            fail("面部功能启动失败")
            Log.e(TAG, "模型加载失败", e)
            false
        }
    }

    private fun fail(msg: String) {
        isReady = false
        failureReason = msg
    }

    /**
     * 喂一帧进去（异步，立刻返回）。
     *
     * @param bitmap 已转成 ARGB_8888 的帧图 —— CameraX 默认给的是 YUV，
     *               调用方负责转（见 FaceChannel）
     * @param timestampMs 帧时间戳（毫秒，必须**单调递增**）。
     *                    ⚠️ MediaPipe 对时间戳有硬要求：同一时间戳喂两次会抛异常，
     *                    倒退也会。所以这里统一用 SystemClock 而不是帧自带的时间。
     */
    fun detect(bitmap: Bitmap, timestampMs: Long = SystemClock.uptimeMillis()) {
        val lm = landmarker ?: return
        if (!isReady) return
        try {
            lm.detectAsync(BitmapImageBuilder(bitmap).build(), timestampMs)
        } catch (e: Exception) {
            // 单帧失败不该打断整条通道 —— 记一笔就过，下一帧继续
            Log.w(TAG, "这一帧送去识别时出错，跳过", e)
        }
    }

    private fun handleResult(result: FaceLandmarkerResult) {
        val faces = result.faceLandmarks()
        if (faces.isEmpty()) {
            // 没看到脸 —— 这一帧的信息不是"病人静止"，而是"我们不知道"
            onResult(null, 0f)
            return
        }

        // 姿态：变换矩阵 → 欧拉角（纯函数，在 FacePoseMath 里测过）
        // ⚠️ API 实测（2026-10-09，javap 核过）：
        //    facialTransformationMatrixes() 返回 `Optional<List<float[]>>`，
        //    元素**直接就是 float[16]**，没有 `.data()` 那一层。
        //    （网上不少示例写的是 `.data()` —— 那是 Web/JS 版或旧版 API。）
        val matrixData: FloatArray? = result
            .facialTransformationMatrixes()
            .orElse(null)
            ?.firstOrNull()

        val pose = FacePoseMath.poseFromMatrix(matrixData)

        // 眼睛：blendshape 里取左右眼较大者（不区分左右，见 FacePoseMath 注释）
        // ⚠️ 同样是 `Optional<List<List<Category>>>` —— 外层按"第几张脸"分组，
        //    我们没有脸（上面已判空）时外层拿不到，所以要 orElse(null)。
        val shapes: List<Pair<String, Float>>? = result
            .faceBlendshapes()
            .orElse(null)
            ?.firstOrNull()
            ?.map { it.categoryName() to it.score() }

        val eye = FacePoseMath.eyeClosureFrom(shapes)

        // 万向锁 / 姿态不可信 → 当作"没看到脸"，不往下传垃圾数据
        val usable = pose != null &&
            !FacePoseMath.isNearGimbalLock(pose) &&
            FacePoseMath.isRotationPlausible(pose)

        // ★ 表情这一路**只要看到脸就报**，不受上面那个 usable 约束。
        //   姿态和系数是两笔独立的读数：万向锁毁掉的是姿态，52 项系数照样有效。
        //   因为姿态不可信就把整张脸一起丢掉，是白白丢信息。
        //   （姿态本身不可信时传 null，让下游知道"这一帧的头角度不能用"。）
        if (shapes != null) {
            onExpression(FaceExpression.of(shapes, if (usable) pose else null))
        }

        if (usable) {
            onResult(pose, eye)
        } else {
            onResult(null, 0f)
        }
    }

    /** 释放原生资源。**必须调**，否则再次创建会失败。 */
    fun close() {
        try {
            landmarker?.close()
        } catch (e: Exception) {
            Log.w(TAG, "释放面部模型时出错", e)
        } finally {
            landmarker = null
            isReady = false
        }
    }
}
