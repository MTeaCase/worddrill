package com.worddrill.app.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.worddrill.app.R

/**
 * 离线语音包卸载结束的回调。
 *
 * PackageInstaller.uninstall 需要给一个「状态接收者」IntentSender，系统在卸载流程结束
 * （成功、失败或用户取消）时发这条广播。这里先看包还在不在：不在了才算卸成功，
 * 顺手把「使用离线语音」关掉并丢掉旧引擎，免得下一次朗读去绑一个已经没了的包。
 */
class TtsPackUninstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (TtsPack.isInstalled(app)) return // 用户取消或系统拒绝，保持原样

        Settings.setOfflineTtsEnabled(app, false)
        Tts.refreshEngine()
        Toast.makeText(app, app.getString(R.string.tts_pack_uninstalled), Toast.LENGTH_SHORT).show()
    }
}