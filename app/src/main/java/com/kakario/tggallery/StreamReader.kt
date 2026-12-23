package com.kakario.tggallery

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/** 받는 중인 파일의 상태 */
class DlStatus(val active: Boolean, val offset: Long, val downloaded: Long, val completed: Boolean, val path: String)

/** 텔레그램 파일 받기 기능 중 스트리밍에 필요한 것만 (시험할 때는 가짜로 바꿔 끼움) */
interface StreamSource {
    /** pos부터 끊김 없이 받아진 크기 */
    fun readyFrom(pos: Long): Long
    fun status(): DlStatus
    fun request(offset: Long)
    fun cancel()
}

/** 재생 한 건. alive=false면 바로 멈추고, suspended면 받기를 쉼(앱을 내려둔 상태) */
open class StreamGate {
    @Volatile var alive = true
    @Volatile var suspended = false
}

/** 받으면서 읽기. 화면·텔레그램 라이브러리와 분리돼 있어 따로 시험할 수 있음 */
class StreamReader(
    private val src: StreamSource,
    private val gate: StreamGate,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val log: (String) -> Unit = {},
) {
    private var pos = 0L
    private var want = 1L
    private var readyEnd = 0L
    private var raf: RandomAccessFile? = null

    /**
     * 위치 0 대신 1부터 요청함. 0이면 텔레그램이 인기 채널 영상을 "앞에서부터 순서대로만" 받는
     * 배포 서버로 돌릴 수 있어서, 재생 정보가 끝에 있는 영상은 다 받을 때까지 재생이 안 됨.
     * (조각 단위로 받으므로 1을 요청해도 0번 바이트까지 함께 받아짐)
     */
    private fun ask(at: Long) {
        want = at.coerceAtLeast(1)
        src.request(want)
    }

    fun open(at: Long) {
        if (!gate.alive) throw IOException("재생 종료됨")
        pos = at
        readyEnd = 0
        if (!gate.suspended) ask(at)
    }

    /** 최소 1바이트를 읽을 때까지 기다림 */
    fun read(buffer: ByteArray, offset: Int, max: Int): Int {
        var waited = 0L
        var lastCheck = 0L
        var lastGrow = 0L
        var lastKick = 0L
        var lastSize = -1L
        var missing = false
        while (true) {
            if (!gate.alive || Thread.currentThread().isInterrupted) throw InterruptedIOException("재생 종료됨")
            if (readyEnd <= pos) readyEnd = pos + src.readyFrom(pos)
            if (readyEnd > pos) {
                val got = readFile(buffer, offset, minOf(max.toLong(), readyEnd - pos).toInt())
                if (got > 0) {
                    pos += got
                    if (waited >= 3000) log("이어짐 위치=$pos 기다림=${waited / 1000}초")
                    return got
                }
                readyEnd = 0
                missing = true
            }
            if (gate.suspended) {
                pause(200)
                waited = 0; lastCheck = 0; lastGrow = 0; lastKick = 0
                continue
            }
            val step = if (waited < 1000) 30L else 100L
            pause(step)
            waited += step
            if (waited - lastCheck >= 1000) {
                lastCheck = waited
                val s = src.status()
                if (s.downloaded != lastSize) { lastSize = s.downloaded; lastGrow = waited }
                when {
                    missing || !s.active && !s.completed -> {
                        log("다시 요청 위치=$pos 받는중=${s.active} 파일없음=$missing 받은양=${s.downloaded}")
                        missing = false
                        ask(pos)
                    }
                    s.active && s.offset != want -> {
                        log("받는 위치가 바뀌어 있음 ${s.offset} → $pos")
                        ask(pos)
                    }
                    waited - lastGrow >= 15_000 && waited - lastKick >= 15_000 -> {
                        lastKick = waited
                        log("15초간 진전 없음, 끊고 다시 요청 위치=$pos 받은양=${s.downloaded}")
                        src.cancel()
                        ask(pos)
                    }
                }
                if (waited - lastGrow >= 60_000) throw IOException("영상을 1분 동안 전혀 받지 못했어요")
            }
        }
    }

    private fun pause(ms: Long) {
        try { sleep(ms) } catch (e: InterruptedException) { throw InterruptedIOException("재생 종료됨") }
    }

    private fun readFile(buffer: ByteArray, offset: Int, n: Int): Int {
        return try {
            val r = raf ?: run {
                val p = src.status().path
                if (p.isEmpty()) return 0
                RandomAccessFile(p, "r").also { raf = it }
            }
            r.seek(pos)
            val got = r.read(buffer, offset, n)
            if (got <= 0) closeFile()
            got
        } catch (e: FileNotFoundException) {
            closeFile()
            0
        }
    }

    private fun closeFile() {
        try { raf?.close() } catch (_: IOException) {}
        raf = null
    }

    fun close() {
        readyEnd = 0
        closeFile()
    }
}
