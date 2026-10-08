package com.speakforme.app

import android.app.Application
import android.util.Log
import com.speakforme.app.audio.AudioCache

/**
 * 应用入口。做两件事，都必须**在任何 Activity 之前**完成：
 *
 *   ① 把配置从 SharedPreferences 读进内存 —— 前台服务可能在 Activity 之前就被系统拉起来
 *      （比如开机自启），那种情况下 Activity 还没建，配置必须先到位。
 *   ② **把内置语音包铺到本地目录** —— 见 [AudioCache.releaseBundled]。
 *
 * ⚠️ ② 是**同步**做的，这一点是刻意的：它必须在第一句播报之前完成，
 *    否则首问会查不到缓存、白白回退成系统 TTS（也就是普通话）。
 *    代价是**首次安装**会多花不到一秒（400 多个小文件），
 *    之后每次启动都只是读一个版本标记文件、立刻返回。
 *    这个产品是床边常驻设备，「装一次用很久」，把成本放在首次是划算的。
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Config.load(this)
        val released = AudioCache.releaseBundled(this)
        if (released > 0) {
            Log.i(TAG, "内置语音包已铺好：$released 句（之后不再重复）")
        }
    }

    private companion object {
        const val TAG = "speak_for_me"
    }
}
