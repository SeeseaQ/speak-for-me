package com.speakforme.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.speakforme.app.audio.SoundEmbedder
import com.speakforme.app.audio.WavRecorder
import com.speakforme.app.core.SoundFrames
import com.speakforme.app.core.SoundMeaning
import com.speakforme.app.core.SoundVocabulary
import com.speakforme.app.core.SoundWord
import com.speakforme.app.databinding.ActivitySoundBinding
import com.speakforme.app.databinding.ItemSoundWordBinding
import com.speakforme.app.sound.SoundStore
import java.io.File
import java.util.concurrent.Executors

/**
 * 「他自己的声音」—— 家属侧。老人屏幕上不会出现这一页。
 *
 * ══════════════════════════════════════════════════════════════════
 * ★ 这一页已经**不负责「起名字」**了 —— 那是上一版的错
 * ══════════════════════════════════════════════════════════════════
 *
 * 上一版这里有一个输入框：家属打上「疼」两个字，这一声就叫疼了。
 * 那条路对床边这个场景是断的：
 *   · 病人说不出话，也可能看不懂字 —— 名字不该由他输，也不该由别人替他编
 *   · 农村家里没有护工，家属（常常是老伴）未必会打中文
 *   · 就算打出来了，**那还是家属猜的**，病人从没确认过
 *
 * ★ 现在的分工：
 *   · 这一页（家属侧）—— 录样本、看有哪些意思、试一下认不认得出
 *   · [SoundProbeActivity]（**病人侧**）—— 设备用语音问「您这一声，是表示疼吗」，
 *     他答是或不是，一直问到确认为止
 *   名字是**问出来的**，不是打出来的。这一页只负责把「问问他」按下去。
 *
 * ══════════════════════════════════════════════════════════════════
 * 这一页在坚持的一件事：**主语是病人**
 * ══════════════════════════════════════════════════════════════════
 *
 * 界面上每一句话都在防同一个误会：家属会不会理解成「教老人该怎么哼」。
 * 一旦理解成那样，这件事就变成又一件他做不好的训练 ——
 * 而卒中后最伤人的不是做不到，是**反复被提醒自己做不到**。
 *
 * 所以：
 *   · 文案写「他平时怎么哼就那样发出来，不用改」
 *   · 录的是**家属**的手（一个按钮按一下），不是让病人反复发同一个音
 *     （依据：开源项目 Parrot.py 的文档写着「录一个短 click 声音花了我 15 分钟，非常累」）
 *   · 认不出来时说「这一声还没教过」，不说「没听懂」、不说「失败」
 *     （依据：习得性无助的成因路径就是「努力了但没有回应」）
 *
 * ★ 一次录音为什么是「按一下、他自己停」：
 *   不是按一下开始再按一下停 —— 那要求家属盯着屏幕找时机，
 *   而这次要录的恰恰是「病人自然发出来的那一声」。
 *   所以交给 [WavRecorder] 自己判断：出现过人声、之后静音 1.2 秒就收工；
 *   一直没声音就等 8 秒放弃。家属唯一要做的动作是「按一下」。
 */
class SoundActivity : AppCompatActivity() {

    private lateinit var b: ActivitySoundBinding

    /** 算嵌入、落盘都在这个线程上 —— 主线程只画界面。 */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sound-activity").apply { isDaemon = true }
    }

    private val embedder by lazy { SoundEmbedder(applicationContext) }

    /** 词条表。**内存里这份就是最新的** —— 落盘是异步的（见 SoundStore.save）。 */
    private val words = mutableListOf<SoundWord>()

    private var embeddingReady = false
    private var busy = false

    private companion object {
        /** 还没破译出来的词条叫什么。**只是一个占位**，不是名字。 */
        const val PLACEHOLDER_LABEL = "还没问出来"

        /**
         * 从破译页回来之后，隔多久再重读一次盘。
         *
         * ⚠️ 这不是「猜一个时间」，是补一个**已知的窗口**：
         *    破译页用 [SoundStore.save] 落盘，而它是**异步**的（排队走单线程）。
         *    刚 finish 回来那一瞬间，那个几 KB 的写可能还没排到。
         *    400ms 是个宽松值 —— 正常几十毫秒就好了。
         */
        const val RELOAD_AFTER_MS = 400L
    }

    private val askMic = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) showStatus("没给麦克风权限，就录不了。改主意了在手机设置里打开就行。")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySoundBinding.inflate(layoutInflater)
        setContentView(b.root)

        words.clear()
        words.addAll(SoundStore.load(this))

        b.btnAddWord.setOnClickListener { promptNewWord() }
        b.btnTryOnce.setOnClickListener { onTryOnce() }

        renderWords()
        showStatus("正在准备…")

        // 12.9 MB 的模型，加载要一两秒 —— 不能在主线程做，也不能拖慢这一页的画出来
        io.execute {
            val ok = embedder.init()
            runOnUiThread {
                embeddingReady = ok
                showStatus(
                    if (ok) "准备好了。先教它一个新声音吧 —— 让他发一声，然后按「问问他」。"
                    else (embedder.failureReason ?: "这台手机暂时用不了这个功能。按键和「应一声」都照常能用。")
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从破译页回来时，label 和意思可能已经被病人确认过了 —— 重读一次。
        // ⚠️ 必须重读，不能靠内存里那份：破译是**另一个 Activity** 改的盘。
        reload()
        b.root.postDelayed({
            if (!isFinishing && !isDestroyed) reload()
        }, RELOAD_AFTER_MS)
    }

    override fun onDestroy() {
        super.onDestroy()
        // 释放 MediaPipe 的原生资源 —— 不释放，下次再进来会报 "already initialized"
        try {
            io.execute { embedder.close() }
        } catch (_: Throwable) {
            // 线程池已经关了就算了，进程退出时本来也会回收
        }
        io.shutdown()
    }

    // ============================================================ 词条表

    private fun reload() {
        val fresh = SoundStore.load(this)
        if (fresh.isEmpty()) return
        words.clear()
        words.addAll(fresh)
        renderWords()
    }

    private fun renderWords() {
        b.listWords.removeAllViews()
        b.tvEmpty.visibility = if (words.isEmpty()) View.VISIBLE else View.GONE

        val p = SoundVocabulary.Params()
        for (w in words) {
            val item = ItemSoundWordBinding.inflate(layoutInflater, b.listWords, false)
            item.tvName.text = w.label
            item.tvState.text = stateOf(w, p)
            item.btnAsk.text = if (w.meaning is SoundMeaning.Unknown) "问问他" else "再问"
            item.btnAsk.setOnClickListener { onAskTapped(w) }
            item.btnRecord.setOnClickListener { onRecordForWord(w) }
            item.btnMore.setOnClickListener { showWordMenu(w) }
            b.listWords.addView(item.root)
        }
    }

    /**
     * 卡片上那行状态。
     *
     * 🔴 它必须说清「现在能不能用」。少了它，家属录了两遍没反应，
     *    只会以为设备坏了 —— 而其实是样本还不够。
     *
     * ★ 还没破译的时候，这一行**先说要紧的那件事**（去问），
     *   而不是报「还差 2 遍」—— 否则家属会一路录到够数，
     *   然后发现设备仍然不知道这一声是什么意思。
     */
    private fun stateOf(w: SoundWord, p: SoundVocabulary.Params): String {
        if (w.meaning is SoundMeaning.Unknown) {
            return "还不知道这一声是什么意思。点「问问他」—— 他会应一声是或不是。"
        }

        val n = w.samples.size
        val left = p.minSamplesPerWord - n
        return when {
            left > 0 -> "已录 $n 遍 · 还差 $left 遍才能用"
            n < p.recommendedSamplesPerWord -> "已录 $n 遍 · 能用了（再多录几遍更稳）"
            else -> "已录 $n 遍 · 能用了"
        }
    }

    /**
     * 教一个新声音。
     *
     * ★ 这里**不再问家属「这一声是什么意思」** —— 那个问题只有病人能回答，
     *   而且不是用打字回答。
     *   流程：先录一声 → 建一个「还不知道意思」的词条 → 进破译页去问病人。
     */
    private fun promptNewWord() {
        val p = SoundVocabulary.Params()
        if (words.size >= p.maxWords) {
            showStatus("最多教 ${p.maxWords} 个。先把已经能用的整理一下 —— 能稳稳分清几个，比含糊地分清一大堆有用。")
            return
        }
        if (!embeddingReady) {
            showStatus("声音功能还在准备，稍等一下下。")
            return
        }

        // ★ 先录一声，录到了才建词条。
        //   没录到就什么都没建 —— 不留一堆空词条让家属去猜哪个是哪个。
        recordOnce { pcm, runs ->
            if (pcm == null) {
                showStatus("这一遍没听到声音。让他再发一声，然后你按一下。")
                return@recordOnce
            }
            if (runs > 1) {
                // 不是错误，是「这一遍录进了两次发声」。不说清的话，
                // 家属会以为设备坏了，其实只是录法要改一下。
                showStatus("这一遍里有 $runs 次发声。设备要的是「单独的那一声」——让他发一次、停一下，再录。")
                return@recordOnce
            }
            embed(pcm) { emb ->
                if (emb == null) {
                    showStatus("这一声太轻或者太短，没抓住。让他再发一声试试。")
                    return@embed
                }
                val w = SoundWord(
                    id = newId(),
                    label = PLACEHOLDER_LABEL,
                    samples = listOf(emb),
                )
                words.add(w)
                SoundStore.save(this, words)
                renderWords()
                openProbe(w)
            }
        }
    }

    /** 卡片上的「问问他」/「再问」。 */
    private fun onAskTapped(w: SoundWord) {
        if (w.meaning is SoundMeaning.Unknown) {
            // 还没破译过：`sound_teach.wav` 里正好是**这一声**（刚录完就进来的），
            // 直接去问就行，不用再录一遍。
            openProbe(w)
        } else {
            // 已经有意思了 —— 重问要先让他再发一声，
            // 否则破译页回放的是上一次那个文件，病人听到的不是「这一声」。
            reprobe(w)
        }
    }

    /** 去问病人：这一声是什么意思。 */
    private fun openProbe(w: SoundWord) {
        startActivity(
            Intent(this, SoundProbeActivity::class.java)
                .putExtra(SoundProbeActivity.EXTRA_WORD_ID, w.id)
        )
    }

    /**
     * 重新问一遍意思。
     *
     * ★ 为什么要先再录一声：破译页第一问之前，会把「他刚发的那一声」放给他听
     *   （「您这一声」这几个字得有指代对象）。而那个音频文件是**上一次**录的，
     *   不重新录，病人听到的就是别的一声 —— 整段问答从第一句起就是错的。
     */
    private fun reprobe(w: SoundWord) {
        if (!embeddingReady) {
            showStatus("声音功能还在准备，稍等一下下。")
            return
        }
        recordOnce { pcm, runs ->
            if (pcm == null) {
                showStatus("这一遍没听到声音。让他再发一声，然后你按一下。")
                return@recordOnce
            }
            if (runs > 1) {
                showStatus("这一遍里有 $runs 次发声。设备要的是「单独的那一声」——让他发一次、停一下，再录。")
                return@recordOnce
            }
            embed(pcm) { emb ->
                if (emb == null) {
                    showStatus("这一声太轻或者太短，没抓住。让他再发一声试试。")
                    return@embed
                }
                val i = words.indexOfFirst { it.id == w.id }
                if (i < 0) return@embed
                // 顺手把这一遍也收成样本（同一类的又一个例子），但不强求 ——
                // 它可能和已有的几乎一样，那就只是白录一遍，不该因此卡住重问。
                var next = words[i]
                if (!SoundVocabulary.isDuplicate(next, emb)) next = next.withSample(emb)
                next = next.withMeaning(SoundMeaning.Unknown)
                words[i] = next
                SoundStore.save(this, words)
                renderWords()
                openProbe(next)
            }
        }
    }

    private fun showWordMenu(w: SoundWord) {
        AlertDialog.Builder(this)
            .setTitle(w.label)
            .setItems(arrayOf("重新问一遍是什么意思", "删掉这个意思")) { _, which ->
                when (which) {
                    0 -> reprobe(w)
                    1 -> confirmDeleteWord(w)
                }
            }
            .show()
    }

    private fun confirmDeleteWord(w: SoundWord) {
        AlertDialog.Builder(this)
            .setTitle("删掉「${w.label}」？")
            .setMessage("录过的 ${w.samples.size} 遍会一起删掉，以后要重新录。")
            .setPositiveButton("删掉") { _, _ ->
                words.removeAll { it.id == w.id }
                SoundStore.save(this, words)
                renderWords()
                showStatus("已经删掉了。")
            }
            .setNegativeButton("留着", null)
            .show()
    }

    // ============================================================ 录音与判定

    private fun onRecordForWord(word: SoundWord) {
        if (!embeddingReady) {
            showStatus("声音功能还在准备，稍等一下下。")
            return
        }
        recordOnce { pcm, runs ->
            if (pcm == null) {
                showStatus("这一遍没听到声音。让他再发一声，然后你按一下。")
                return@recordOnce
            }
            if (runs > 1) {
                // 不是错误，是「这一遍录进了两次发声」。不说清的话，
                // 家属会以为设备坏了，其实只是录法要改一下。
                showStatus("这一遍里有 $runs 次发声。设备要的是「单独的那一声」——让他发一次、停一下，再录。")
                return@recordOnce
            }
            embed(pcm) { emb ->
                if (emb == null) {
                    showStatus("这一声太轻或者太短，没抓住。让他再发一声试试。")
                    return@embed
                }
                addSample(word, emb)
            }
        }
    }

    private fun addSample(word: SoundWord, emb: FloatArray) {
        val i = words.indexOfFirst { it.id == word.id }
        if (i < 0) return

        if (SoundVocabulary.isDuplicate(words[i], emb)) {
            // ★ 专门提示这件事：老人连着哼同一声、家属连着按五次，
            //   表里会多出五个几乎一样的样本 —— 家属看到「已录 5 遍」就以为够了，
            //   真正缺的是「他状态不一样时的那一声」。
            showStatus("这一声和刚才录的几乎一样。换个时候再录 —— 设备要的是「不一样的那几遍」，一样的不算。")
            return
        }

        words[i] = words[i].withSample(emb)
        SoundStore.save(this, words)
        renderWords()

        val p = SoundVocabulary.Params()
        val left = p.minSamplesPerWord - words[i].samples.size
        showStatus(
            if (left > 0) "录到了。再录 $left 遍就能用了。"
            else "录到了。「${words[i].label}」现在能认出来了。"
        )
    }

    private fun onTryOnce() {
        if (!embeddingReady) {
            showStatus("声音功能还在准备，稍等一下下。")
            return
        }
        val prepared = SoundVocabulary.prepare(words)
        if (prepared.none { it.usable }) {
            val short = SoundVocabulary.notEnoughSamples(words)
            showStatus(
                if (short.isEmpty()) "还没有教过任何声音。先教一个再来试。"
                else "「${short[0].first.label}」还差 ${short[0].second} 遍才能用。先录够再来试。"
            )
            return
        }

        recordOnce { pcm, _ ->
            if (pcm == null) {
                showStatus("这一遍没听到声音。让他再发一声，然后你按一下。")
                return@recordOnce
            }
            embed(pcm) { emb ->
                if (emb == null) {
                    showStatus("这一声太轻或者太短，没抓住。让他再发一声试试。")
                    return@embed
                }
                val m = SoundVocabulary.match(emb, prepared)
                showStatus(
                    if (m == null) {
                        // 🔴 认不出来时**不能说「失败」**。这不是他的错，
                        //    也不该让他看到任何「你没做对」的暗示。
                        "这一声还不像教过的任何一个。没关系 —— 那说明它是个新声音，可以再教一个意思给它。"
                    } else {
                        SoundVocabulary.describe(m) + "。"
                    }
                )
            }
        }
    }

    /**
     * 录一遍。
     *
     * @param onDone 在主线程回调：(PCM 采样, 这一遍里有几次发声)。没录到声音时 PCM 为 null。
     */
    private fun recordOnce(onDone: (ShortArray?, Int) -> Unit) {
        if (busy) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            // 先讲用途再要权限，不在启动时无声地弹框
            showStatus("要录他的声音，需要麦克风权限。")
            askMic.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        busy = true
        setButtonsEnabled(false)
        showStatus("正在听… 让他发一声。")

        // 🔴 文件名由 [SoundProbeActivity.TEACH_WAV] 定义 —— 破译页要拿这个文件
        //    把他刚发的那一声放回给他听。两边必须指向同一个文件，
        //    所以只在一处写字面量。
        val file = File(cacheDir, SoundProbeActivity.TEACH_WAV)
        val r = WavRecorder(file)
        val started = r.start(
            maxMillis = 4000,
            // 应答很短：出现过人声之后静音 1.2 秒就收工（比主流程的 0.9 秒宽松一点，
            // 因为这里多等一会儿不会花任何钱，而少等会把音尾切掉）
            silenceStopMillis = 1200,
            // 一直没声音就等 8 秒 —— 家属按完按钮还要招呼老人，不能催
            noSpeechMillis = 8000,
        )
        if (!started) {
            busy = false
            setButtonsEnabled(true)
            showStatus("这台手机现在开不了麦克风。可能被别的应用占着。")
            return
        }

        io.execute {
            var waited = 0L
            while (r.isRecording && waited < 12_000) {
                Thread.sleep(60)
                waited += 60
            }
            val out = try {
                r.stop()
            } catch (_: Throwable) {
                null
            }
            val pcm = out?.let { WavRecorder.readPcm16(it) }
            val runs = if (pcm == null) 0 else SoundFrames.voiceRuns(SoundFrames.toFloat(pcm)).size

            runOnUiThread {
                busy = false
                setButtonsEnabled(true)
                onDone(pcm, runs)
            }
        }
    }

    /** 把「他实际出声的那一段」送去算嵌入。切段是这里做的 —— 见 SoundFrames 的注释。 */
    private fun embed(pcm: ShortArray, onDone: (FloatArray?) -> Unit) {
        io.execute {
            val samples = SoundFrames.toFloat(pcm)
            val run = SoundFrames.longestRun(samples)
            val segment = run?.let { pcm.copyOfRange(it.first, it.last + 1) }
            val emb = segment?.let { embedder.embed(it) }
            runOnUiThread { onDone(emb) }
        }
    }

    // ============================================================ 界面小工具

    private fun setButtonsEnabled(enabled: Boolean) {
        b.btnAddWord.isEnabled = enabled
        b.btnTryOnce.isEnabled = enabled
        for (i in 0 until b.listWords.childCount) {
            val row = b.listWords.getChildAt(i)
            row.findViewById<View>(R.id.btnAsk)?.isEnabled = enabled
            row.findViewById<View>(R.id.btnRecord)?.isEnabled = enabled
            row.findViewById<View>(R.id.btnMore)?.isEnabled = enabled
        }
    }

    private fun showStatus(text: String) {
        b.tvStatus.visibility = View.VISIBLE
        b.tvStatus.text = text
    }

    /** 新词条的 id。只需要在本机唯一 —— 它是「这个意思」的身份，不参与任何展示。 */
    private fun newId(): String =
        "w" + System.currentTimeMillis().toString(36) + (0..999).random().toString(36)
}
