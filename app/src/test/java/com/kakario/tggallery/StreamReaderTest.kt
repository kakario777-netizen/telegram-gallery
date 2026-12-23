package com.kakario.tggallery

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/** 텔레그램처럼 조각 단위로 받는 가짜 서버 (시간은 sleep으로만 흐름) */
private class Fake(val size: Int, val part: Int = 64 * 1024, val perMs: Int = 2000) : StreamSource {
    val data = ByteArray(size) { (it * 31 + it / 977).toByte() }
    val file: File = File.createTempFile("tgtest", ".bin").apply { deleteOnExit() }
    val done = BooleanArray((size + part - 1) / part)
    var active = false
    var offset = 0L
    var stuck = false
    var credit = 0L
    var now = 0L
    var requests = 0
    var cancels = 0
    var onTick: (Long) -> Unit = {}

    override fun readyFrom(pos: Long): Long {
        var p = (pos / part).toInt()
        if (p >= done.size || !done[p]) return 0
        while (p < done.size && done[p]) p++
        return minOf(p.toLong() * part, size.toLong()) - pos
    }
    fun got() = done.count { it }.toLong() * part
    override fun status() = DlStatus(active, offset, got(), done.all { it }, file.path)
    override fun request(offset: Long) { requests++; this.offset = offset; if (!done.all { it }) active = true }
    override fun cancel() { cancels++; active = false; stuck = false }
    fun tick(ms: Long) {
        now += ms
        onTick(now)
        if (!active || stuck) return
        credit += ms * perMs
        while (credit >= part) {
            val s = (offset / part).toInt()
            val i = (s until done.size).firstOrNull { !done[it] } ?: done.indices.firstOrNull { !done[it] } ?: break
            RandomAccessFile(file, "rw").use { f -> f.seek(i.toLong() * part); f.write(data, i * part, minOf(part, size - i * part)) }
            done[i] = true
            credit -= part
        }
        if (done.all { it }) active = false
    }
}

class StreamReaderTest {
    private fun reader(f: Fake, g: StreamGate = StreamGate()) = StreamReader(f, g, { f.tick(it) })
    private fun readFully(r: StreamReader, f: Fake, from: Int, n: Int) {
        val b = ByteArray(8192)
        var p = from
        while (p < from + n) {
            val got = r.read(b, 0, minOf(b.size, from + n - p))
            for (i in 0 until got) assertEquals(f.data[p + i], b[i])
            p += got
        }
    }

    @Test fun 처음부터_끝까지_내용이_같다() {
        val f = Fake(3_000_001); val r = reader(f)
        r.open(0); readFully(r, f, 0, f.size)
        assertEquals("0이 아니라 1부터 요청", 1L, f.offset)
    }

    @Test fun 끝에_있는_재생정보를_먼저_읽고_돌아온다() {
        val f = Fake(50_000_000); val r = reader(f)
        r.open(0); readFully(r, f, 0, 100); r.close()
        r.open(49_500_000); readFully(r, f, 49_500_000, 500_000); r.close()
        assertTrue("전체를 기다리면 안 됨", f.got() < 3_000_000)
        r.open(100); readFully(r, f, 100, 1_000_000)
    }

    @Test fun 받기가_중간에_꺼지면_다시_요청한다() {
        val f = Fake(5_000_000); f.onTick = { if (it in 900..1000) f.active = false }
        val r = reader(f); r.open(0); readFully(r, f, 0, f.size)
        assertTrue(f.requests >= 2)
    }

    @Test fun 다른_요청이_받는_위치를_바꿔도_되찾는다() {
        val f = Fake(60_000_000, perMs = 500); val r = reader(f)
        r.open(45_000_000); f.offset = 1
        readFully(r, f, 45_000_000, 500_000)
        assertTrue(f.now < 5_000)
    }

    @Test fun 받는중인데_멈춰_있으면_끊고_다시_받는다() {
        val f = Fake(5_000_000); f.stuck = true
        val r = reader(f); r.open(0); readFully(r, f, 0, f.size)
        assertEquals(1, f.cancels)
    }

    @Test fun 느려도_조금씩_받고_있으면_포기하지_않는다() {
        val f = Fake(20_000_000, perMs = 20)
        val r = reader(f); r.open(0); f.onTick = { f.offset = 1 }
        // 앞에서부터만 받아지는 상황: 5MB 지점까지 약 4분
        val r2 = reader(f); r2.open(5_000_000); readFully(r2, f, 5_000_000, 1000)
        assertTrue(f.now > 120_000)
    }

    @Test fun 일분간_전혀_못_받으면_오류를_낸다() {
        val f = Fake(5_000_000, perMs = 0); val r = reader(f); r.open(0)
        try { r.read(ByteArray(10), 0, 10); fail() } catch (e: InterruptedIOException) { fail() } catch (e: IOException) { }
        assertTrue(f.now in 60_000..70_000)
    }

    @Test fun 화면을_나가면_바로_멈추고_다시_요청하지_않는다() {
        val f = Fake(5_000_000, perMs = 0); val g = StreamGate(); val r = reader(f, g); r.open(0)
        f.onTick = { if (it >= 500) g.alive = false }
        try { r.read(ByteArray(10), 0, 10); fail() } catch (e: InterruptedIOException) { }
        assertTrue(f.now < 700); assertEquals(1, f.requests)
        try { r.open(0); fail() } catch (e: IOException) { }
    }

    @Test fun 앱을_내려두면_요청을_쉬고_돌아오면_이어받는다() {
        val f = Fake(3_000_000, perMs = 200); val g = StreamGate(); val r = reader(f, g); r.open(0)
        var during = -1
        f.onTick = {
            if (it in 1000..1100) { g.suspended = true; f.active = false; during = f.requests }
            if (it >= 200_000 && g.suspended) { assertEquals(during, f.requests); g.suspended = false }
        }
        readFully(r, f, 0, f.size)
        assertTrue(f.now > 200_000)
    }

    @Test fun 임시파일이_지워져도_다시_받아_이어진다() {
        val f = Fake(3_000_000); val r = reader(f); r.open(0); readFully(r, f, 0, 200_000); r.close()
        f.file.delete()
        // 텔레그램도 다시 요청을 받아야 파일이 없어진 걸 알고 새로 받음
        f.onTick = { if (!f.file.exists()) { f.active = f.requests >= 3; if (f.active) f.done.fill(false) } }
        r.open(200_000); readFully(r, f, 200_000, 500_000)
    }
}
