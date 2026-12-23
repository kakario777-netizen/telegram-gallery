package com.kakario.tggallery

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.drinkless.tdlib.TdApi
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.coroutines.coroutineContext

enum class Kind { PHOTO, VIDEO, GIF }

class MediaItem(
    val chatId: Long,
    val msgId: Long,
    val date: Int,
    val kind: Kind,
    val duration: Int,
    val width: Int,
    val height: Int,
    val size: Long,
    val mini: ByteArray?,
    val thumb: TdApi.File?,
    val main: TdApi.File,
    val caption: String,
    val fileName: String = "",
    val mime: String = "",
) {
    val key get() = "$chatId/$msgId"
    /** 같은 파일이면 어느 방에 올라와도 같은 값 */
    val uid: String get() = main.remote?.uniqueId?.takeIf { it.isNotEmpty() } ?: key
}

private fun TdApi.File.fsize() = if (size > 0) size else expectedSize

private fun TdApi.Thumbnail?.usable(): TdApi.File? =
    this?.takeIf { it.format !is TdApi.ThumbnailFormatMpeg4 && it.format !is TdApi.ThumbnailFormatWebm }?.file

fun TdApi.Message.toMedia(): MediaItem? = when (val c = content) {
    is TdApi.MessagePhoto -> {
        val sizes = c.photo.sizes
        if (sizes.isEmpty()) null else {
            val big = sizes.maxBy { it.width.toLong() * it.height }
            val th = sizes.filter { it.width >= 240 || it.height >= 240 }
                .minByOrNull { it.width.toLong() * it.height } ?: big
            MediaItem(
                chatId, id, date, Kind.PHOTO, 0, big.width, big.height, big.photo.fsize(),
                c.photo.minithumbnail?.data, th.photo, big.photo, c.caption?.text ?: ""
            )
        }
    }
    is TdApi.MessageVideo -> {
        val v = c.video
        MediaItem(
            chatId, id, date, Kind.VIDEO, v.duration, v.width, v.height, v.video.fsize(),
            v.minithumbnail?.data, v.thumbnail.usable(), v.video, c.caption?.text ?: "", v.fileName ?: "", v.mimeType ?: ""
        )
    }
    is TdApi.MessageAnimation -> {
        val a = c.animation
        MediaItem(
            chatId, id, date, Kind.GIF, a.duration, a.width, a.height, a.animation.fsize(),
            a.minithumbnail?.data, a.thumbnail.usable(), a.animation, c.caption?.text ?: "", a.fileName ?: "", a.mimeType ?: ""
        )
    }
    else -> null
}

/** 한 채팅방(또는 전체 채팅)의 사진·영상 목록을 끝까지 불러옴 */
class MediaLoader(private val scope: CoroutineScope, private val chatId: Long?, private val chatList: TdApi.ChatList?) {
    val items = MutableStateFlow<List<MediaItem>>(emptyList())
    val loading = MutableStateFlow(true)
    val total = MutableStateFlow(0)
    val error = MutableStateFlow<String?>(null)
    private val seen = HashSet<String>()
    private var job: Job? = null
    private val buf = ArrayList<MediaItem>()
    private var lastEmit = 0L

    /** 화면 갱신은 0.7초에 한 번만 (자료가 많은 방에서 버벅이지 않게) */
    private fun emit(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && buf.size > 300 && now - lastEmit < 700) return
        lastEmit = now
        if (items.value.size != buf.size) items.value = ArrayList(buf)
    }

    /** 요청이 너무 잦다는 응답이면 알려준 시간만큼 쉬고 다시 */
    private suspend fun <T : TdApi.Object> ask(f: TdApi.Function<T>): T {
        repeat(5) {
            try {
                return Td.send(f)
            } catch (e: TdError) {
                if (e.code != 429) throw e
                val sec = Regex("\\d+").find(e.message ?: "")?.value?.toLongOrNull() ?: 5
                kotlinx.coroutines.delay((sec + 1).coerceAtMost(120) * 1000)
            }
        }
        return Td.send(f)
    }

    fun start() {
        if (job != null) return
        job = scope.launch {
            try {
                for (filter in listOf(TdApi.SearchMessagesFilterPhotoAndVideo(), TdApi.SearchMessagesFilterAnimation())) {
                    if (chatId != null) loadChat(chatId, filter) else loadAll(filter)
                }
            } catch (e: TdError) {
                error.value = e.message
            } finally {
                emit(true)
                loading.value = false
            }
        }
    }

    private fun add(msgs: Array<TdApi.Message>) {
        val add = msgs.mapNotNull { it.toMedia() }.filter { seen.add(it.key) }
        buf += add
        emit(false)
    }

    private suspend fun loadChat(id: Long, filter: TdApi.SearchMessagesFilter) {
        var from = 0L
        var first = true
        while (coroutineContext.isActive) {
            val r = ask(TdApi.SearchChatMessages(id, null, "", null, from, 0, 100, filter))
            if (first) { total.value += r.totalCount; first = false }
            add(r.messages)
            if (r.nextFromMessageId == 0L || r.messages.isEmpty()) break
            from = r.nextFromMessageId
        }
    }

    private suspend fun loadAll(filter: TdApi.SearchMessagesFilter) {
        var offset = ""
        var first = true
        while (coroutineContext.isActive && buf.size < 20000) {
            val r = ask(TdApi.SearchMessages(chatList, "", offset, 100, filter, null, 0, 0))
            if (first) { total.value += r.totalCount; first = false }
            add(r.messages)
            if (r.nextOffset.isNullOrEmpty() || r.messages.isEmpty()) break
            offset = r.nextOffset
        }
    }
}

/** 저장해 둔 "채팅ID/메시지ID" 목록(즐겨찾기·무시 목록)을 메시지에서 다시 불러옴 */
class KeyLoader(private val scope: CoroutineScope, private val keysFlow: kotlinx.coroutines.flow.Flow<List<String>>) {
    val items = MutableStateFlow<List<MediaItem>>(emptyList())
    val loading = MutableStateFlow(true)
    private val cache = HashMap<String, MediaItem>()
    private val missing = HashSet<String>()

    fun start() {
        scope.launch {
            keysFlow.collect { keys ->
                loading.value = true
                for (k in keys) {
                    if (k in cache || k in missing) continue
                    val (c, m) = k.split('/').map { it.toLong() }
                    val item = try { Td.send(TdApi.GetMessage(c, m)).toMedia() } catch (e: TdError) { null }
                    if (item != null) cache[k] = item else missing += k
                    items.value = keys.mapNotNull { cache[it] }
                }
                items.value = keys.mapNotNull { cache[it] }
                loading.value = false
            }
        }
    }
}

/**
 * 영상을 내려받으면서 바로 재생(스트리밍)하기 위한 연결 고리.
 * 실제 읽기는 StreamReader가 하고, 여기서는 플레이어와 텔레그램을 이어줌
 */
@OptIn(UnstableApi::class)
class TdDataSource(private val session: Streams.Session) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var remaining = 0L
    private var started = false
    private val id = session.item.main.id

    private fun <T : TdApi.Object> call(f: TdApi.Function<T>): T =
        try {
            runBlocking { Td.send(f) }
        } catch (e: TdError) {
            throw IOException(e.message)
        } catch (e: InterruptedException) {
            throw InterruptedIOException("재생 종료됨")
        }

    private val reader = StreamReader(object : StreamSource {
        override fun readyFrom(pos: Long) = call(TdApi.GetFileDownloadedPrefixSize(id, pos)).size
        override fun status(): DlStatus {
            val l = call(TdApi.GetFile(id)).local
            return DlStatus(l.isDownloadingActive, l.downloadOffset, l.downloadedSize, l.isDownloadingCompleted, l.path ?: "")
        }
        override fun request(offset: Long) = Td.sendLogged(TdApi.DownloadFile(id, 32, offset, 0, false), "받기 요청")
        override fun cancel() = Td.sendAsync(TdApi.CancelDownloadFile(id, false))
    }, session, log = { Diag.log("[$id] $it") })

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val size = session.item.size
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else size - dataSpec.position
        if (remaining < 0) throw IOException("파일 크기를 벗어난 위치")
        Diag.log("[$id] 읽기 시작 위치=${dataSpec.position} / $size")
        reader.open(dataSpec.position)
        started = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val got = reader.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        remaining -= got
        bytesTransferred(got)
        return got
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        reader.close()
        if (started) {
            started = false
            transferEnded()
        }
    }
}

/**
 * 스트리밍 관리: 한 번에 한 영상만 받음.
 * 새 영상을 열면 이전 영상은 끊고, 화면을 나가면 받기 중지 + 임시 파일 삭제.
 * 같은 파일(반복해서 올라온 영상)이거나 다운로드를 요청한 파일이면 지우지 않음.
 */
object Streams {
    class Session(val item: MediaItem) : StreamGate()

    private val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    @Volatile private var current: Session? = null

    fun isStreaming(uid: String) = current?.item?.uid == uid

    @Synchronized
    fun start(m: MediaItem): Session {
        val old = current
        val s = Session(m)
        old?.alive = false
        current = s
        Diag.log("[${m.main.id}] 재생 ${m.kind} ${m.width}x${m.height} ${m.duration}초 ${m.size}바이트 ${m.mime}")
        if (old != null) {
            if (old.item.uid != m.uid) cut(old.item)
            else if (old.item.main.id != m.main.id) Td.sendAsync(TdApi.CancelDownloadFile(old.item.main.id, false))
        }
        return s
    }

    @Synchronized
    fun stop(s: Session) {
        s.alive = false
        if (current === s) {
            current = null
            cut(s.item)
        }
    }

    /** 앱을 내려둠: 받기를 쉼 (받아둔 부분은 유지) */
    fun suspend(s: Session) {
        s.suspended = true
        if (!Downloader.requested(s.item.uid)) Td.sendAsync(TdApi.CancelDownloadFile(s.item.main.id, false))
        Diag.log("[${s.item.main.id}] 앱 내려둠")
    }

    fun resume(s: Session) { s.suspended = false }

    private fun cut(m: MediaItem) {
        scope.launch {
            repeat(2) {
                if (isStreaming(m.uid) || Downloader.requested(m.uid)) return@launch
                Td.sendAsync(TdApi.CancelDownloadFile(m.main.id, false))
                Td.sendAsync(TdApi.DeleteFile(m.main.id))
                kotlinx.coroutines.delay(1200)
            }
        }
    }
}
