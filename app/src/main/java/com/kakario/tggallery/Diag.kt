package com.kakario.tggallery

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 재생 기록 (폰 메모리에만 최근 400줄). 채팅방 이름·글·파일명은 남기지 않음 */
object Diag {
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun log(s: String) {
        lines.addLast(SimpleDateFormat("HH:mm:ss.SSS", Locale.KOREA).format(Date()) + " " + s)
        while (lines.size > 400) lines.removeFirst()
    }

    @Synchronized
    private fun text(ctx: Context): String {
        val v = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
        return "텔레그램 갤러리 $v · ${Build.MODEL} · 안드로이드 ${Build.VERSION.RELEASE}\n" + lines.joinToString("\n")
    }

    fun copy(ctx: Context) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("재생 기록", text(ctx)))
        Toast.makeText(ctx, "재생 기록을 복사했어요. 채팅에 붙여넣어 주세요", Toast.LENGTH_LONG).show()
    }
}
