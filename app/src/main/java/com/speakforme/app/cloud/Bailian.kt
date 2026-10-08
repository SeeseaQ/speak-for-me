package com.speakforme.app.cloud

import android.util.Base64
import com.speakforme.app.Config
import com.speakforme.app.audio.AudioCache
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 百炼客户端。
 *
 * 三个模型各走一条路，这一点很容易踩坑，写在最前面：
 *
 *   · 文本（提问策略 / 收敛成句）→ **OpenAI 兼容模式**，chat/completions
 *   · 语音识别 → **也是 OpenAI 兼容模式**，把音频塞进 messages 的 input_audio
 *     ★ 关键：这个接口既吃公网 URL，也吃 **Base64 data URI** ——
 *       所以手机上录完音直接编码上传就行，**不需要把音频先传到某个能公网访问的地方**。
 *       官方文档里"录音文件识别只吃公网 URL"说的是另一个异步接口（filetrans），别混。
 *   · 语音合成 → **DashScope 原生协议**，不是兼容模式，地址和请求体都不一样
 *
 * 所有方法都遵守同一条约定：**失败一律返回 null，绝不抛异常出去**。
 * 上层的兜底逻辑靠 null 触发（走本地模板 / 走系统 TTS），
 * 一个网络抖动不应该让床边设备黑屏。
 */
object Bailian {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    // 超时给得比较克制：床边设备讲究"反应快"，宁可这次不用云端，也不要让老人干等
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    // ------------------------------------------------------------ 文本

    /**
     * 调一次对话模型。
     * 用途有两处：把收敛结果说成一句人话；以及兜底时给照护者一段观察提示。
     */
    fun chat(system: String, user: String, maxTokens: Int = 400): String? {
        if (!Config.cloudEnabled) return null
        return try {
            val body = JSONObject()
                .put("model", Config.chatModel)
                .put("stream", false)
                .put("temperature", 0.3)
                .put("max_tokens", maxTokens)
                .put(
                    "messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", user))
                )

            val req = Request.Builder()
                .url(chatUrl())
                .addHeader("Authorization", "Bearer ${Config.apiKey}")
                .post(body.toString().toRequestBody(jsonMedia))
                .build()

            client.newCall(req).execute().use { r ->
                val text = r.body?.string() ?: return null
                if (!r.isSuccessful) return null
                JSONObject(text)
                    .optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                    ?.trim()
                    ?.ifBlank { null }
            }
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------ 语音识别

    /**
     * 识别一段 WAV。
     * 音频以 Base64 data URI 形式内联上传，所以**本地文件也能识别**，
     * 不需要先想办法把它放到公网上。
     */
    fun asr(wav: ByteArray): String? {
        if (!Config.cloudEnabled) return null
        // 官方硬限制：Base64 编码后的音频不超过 10MB。编码会放大约 33%，
        // 所以原始音频要控制在 7MB 以内。本程序只录几秒，正常远够用 —— 这里只是兜底，
        // 免得哪天有人把一段长录音塞进来，白等一个注定失败的请求。
        if (wav.size > 7_000_000) return null
        val b64 = try {
            Base64.encodeToString(wav, Base64.NO_WRAP)
        } catch (_: Throwable) {
            return null
        }
        return try {
            val body = JSONObject()
                .put("model", Config.asrModel)
                .put("stream", false)
                // asr_options 放在顶层（这是兼容模式对音频接口的扩展字段）
                .put(
                    "asr_options",
                    JSONObject().put("language", "zh").put("enable_itn", false)
                )
                .put(
                    "messages", JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "content", JSONArray().put(
                                    JSONObject()
                                        .put("type", "input_audio")
                                        .put(
                                            "input_audio",
                                            JSONObject().put("data", "data:audio/wav;base64,$b64")
                                        )
                                )
                            )
                    )
                )

            val req = Request.Builder()
                .url("${compatBase()}/chat/completions")
                .addHeader("Authorization", "Bearer ${Config.apiKey}")
                .post(body.toString().toRequestBody(jsonMedia))
                .build()

            client.newCall(req).execute().use { r ->
                val text = r.body?.string() ?: return null
                if (!r.isSuccessful) return null
                JSONObject(text)
                    .optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                    ?.trim()
                    ?.ifBlank { null }
            }
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------ 语音合成

    /**
     * 合成一句语音，返回音频字节。
     *
     * 🔴 这个接口是**两步走**，第二步踩过一个很隐蔽的坑（2026-10-07 真机抓出来的）：
     *
     *   ① POST 请求合成 → 返回的不是音频本身，而是一个 **24 小时有效的音频下载地址**
     *   ② 再去 GET 那个地址，才拿到字节
     *
     *   坑在②：服务端返回的地址是 **`http://dashscope-result-bj.oss-...`**，
     *   而 Android 从 9 开始**默认禁止明文 HTTP**（本项目的 Manifest 里还显式写了
     *   `android:usesCleartextTraffic="false"`）。于是①成功、②被系统拒，
     *   异常被下面的 `catch` 吞成 null，上层静默回退系统 TTS ——
     *   现象就是「缓存永远是 0 个文件，而且用户听到的是普通话，全程零报错」。
     *
     *   ⇒ 修法是**把地址改写成 https**（实测同一份文件、同样 200、字节完全一致），
     *     而不是去放开 `usesCleartextTraffic`。后者会让整个 App 都能走明文，
     *     为了一个下载地址不值得。
     *
     * 之所以不用流式：一次几十字的句子，非流式拿到文件更方便做本地缓存
     * （缓存下来就能永久离线播放）。
     */
    fun tts(text: String): ByteArray? {
        if (!Config.cloudEnabled) return null
        if (text.isBlank()) return null
        return try {
            val input = JSONObject()
                .put("text", text)
                .put("voice", Config.ttsVoice)
                // 🔴 必须是 mp3，且必须和 AudioCache.FMT 一致 —— 缓存的**文件名后缀**是它决定的，
                //    这里若返回 wav 字节却存成 .mp3，等于「容器和扩展名对不上」。
                //    还有第二个理由：`format=wav` 返回的是**流式 WAV**，
                //    RIFF/data 长度字段全是占位符 0x7FFFFFFF，按标准头解析会算出 6 万多秒，
                //    MediaPlayer 遇到这种头可能直接报错。mp3 没有这个问题，体积还只有一半。
                .put("format", AudioCache.FMT)
                .put("sample_rate", SAMPLE_RATE)
                .put("rate", Config.speechRate.coerceIn(0.5f, 2.0f).toDouble())

            // 方言指令：只在设了方言时才带，而且**原样发、不加任何修饰**。
            //
            // 🔴 实测（2026-10-07，见 EXPERIMENTS.md §7.2）：
            //   这里以前会在后面拼一句「，用平缓陈述的语气念出来，不要用疑问语调」。
            //   本意是落实 PAS 的平调要求（NHS partner-assisted scanning：
            //   念选项不能用升调，否则变成暗示，患者会顺着语调答「是」）。
            //   但拼完之后**每一次都被服务端拒**（400 / Engine return error code: 428），
            //   也就是说「系统音色 + 方言指令」这条路从来没生效过 —— 而且外面看不出来，
            //   因为 tts() 失败返 null，上层静默回退系统 TTS，界面不显示任何错误。
            //   ⇒ 平调要求改由文本层保证：Speaker.flattenIntonation() 把句尾问号换成句号。
            //     那一层对云端合成 / 离线缓存 / 系统引擎三条路全覆盖，不会漏。
            //   规范化的「请用<方言>表达。」由 Config.dialectInstruction 拼好，这里只负责发。
            if (Config.dialectInstruction.isNotBlank()) {
                input.put("instruction", Config.dialectInstruction.take(100))
            }

            val body = JSONObject()
                .put("model", Config.ttsModel)
                .put("input", input)

            val req = Request.Builder()
                .url(Config.ttsUrl)
                .addHeader("Authorization", "Bearer ${Config.apiKey}")
                .post(body.toString().toRequestBody(jsonMedia))
                .build()

            val url = client.newCall(req).execute().use { r ->
                val text2 = r.body?.string() ?: return null
                if (!r.isSuccessful) return null
                JSONObject(text2)
                    .optJSONObject("output")?.optJSONObject("audio")
                    ?.optString("url")
                    ?.ifBlank { null }
            } ?: return null

            // 🔴 服务端给的是 http 地址，Android 9+ 默认禁明文 → 必须改写成 https。
            //    不改的话这里会抛异常、被下面的 catch 吞掉，外面只看到「缓存写不进去」。
            val safeUrl =
                if (url.startsWith("http://")) "https://" + url.removePrefix("http://") else url

            val get = Request.Builder().url(safeUrl).build()
            client.newCall(get).execute().use { a ->
                if (!a.isSuccessful) null else a.body?.bytes()
            }
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------ 工具

    /** 设置页的「测试云端」按钮用：一次最小的文本往返。 */
    fun ping(): String {
        if (!Config.cloudEnabled) return "没有填 API Key —— 当前是纯本地模式，功能完整、只是不上云。"
        val t0 = System.currentTimeMillis()
        val r = chat("你只需要回答一个词。", "说「通了」。", maxTokens = 16)
        val ms = System.currentTimeMillis() - t0
        return if (r == null) {
            "文本模型没通（${ms}ms）。检查 Key、地域、模型名。注意 Key 不跨地域。"
        } else {
            "文本模型通了（${ms}ms）：$r"
        }
    }

    private const val SAMPLE_RATE = 16000

    private fun compatBase(): String = Config.baseUrl.trimEnd('/')

    private fun chatUrl(): String = "${compatBase()}/chat/completions"
}
