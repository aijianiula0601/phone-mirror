package com.phonemirror.app.net

import android.os.SystemClock
import com.phonemirror.app.control.MirrorAccessibilityService
import com.phonemirror.app.files.FileReceiver
import com.phonemirror.app.privacy.BankGuard
import com.phonemirror.app.util.AppLog
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 接受一台 Mac 的连接，把画面送出去，把点击、按键和拖进来的文件收回来。
 * 同时只服务一台电脑。验证码连续错 8 次会冷静 30 秒。
 * 注意：画面在验证码核对通过之后才发。close 之后不再接受新连接。
 */
class ControlServer(
    private val code: String,
    private val sizeProvider: () -> Pair<Int, Int>,
    private val files: FileReceiver,
    private val onBrightness: (Int?) -> String?,
    private val authorize: (resume: String?, prepare: Boolean, connectionOpen: () -> Boolean) -> String?,
    private val sessionInfo: () -> String?,
    private val displayStatus: () -> DisplayStatus,
    private val onSessionEnded: (intentional: Boolean) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val client = AtomicReference<Socket?>(null)
    private val epoch = AtomicLong(0)
    private val writer = Executors.newSingleThreadExecutor()
    private var serverSocket: ServerSocket? = null
    @Volatile private var active: Peer? = null

    /** 一条已接受的 TCP 连接。参数 socket 专属本次握手；发送队列和待发画面不能串到下一台电脑。 */
    private class Peer(val socket: Socket) {
        val output = DataOutputStream(socket.getOutputStream())
        val latest = AtomicReference<ByteArray?>(null)
        val draining = AtomicBoolean(false)
        val pongPending = AtomicBoolean(false)
        @Volatile var lastControl: Boolean? = null
        var lastStatus: DisplayStatus? = null
        var policy: DisplayStatus? = null
        @Volatile var captureFailed = false
    }

    private var acceptThread: Thread? = null
    private var failures = 0
    private var lockedUntil = 0L
    private var lastInfoAt = 0L

    /** 实际监听端口。还没绑定成功时是 0。 */
    @Volatile
    var port: Int = 0
        private set

    /**
     * 绑定网卡并开始等电脑。
     * 返回值是实际端口。绑定失败抛出异常，让上层停掉投屏。
     */
    fun start(): Int {
        if (!running.compareAndSet(false, true)) return port
        val server = ServerSocket()
        server.reuseAddress = true
        var bound = 0
        for (candidate in Protocol.TCP_PORT until Protocol.TCP_PORT + 8) {
            try {
                server.bind(InetSocketAddress(candidate))
                bound = candidate
                break
            } catch (error: Exception) {
                AppLog.error("端口 ${candidate} 被占用，换下一个", error)
            }
        }
        if (bound == 0) {
            server.close()
            running.set(false)
            throw IllegalStateException("没有可用端口")
        }
        port = bound
        serverSocket = server
        // ------------ 开始等待电脑连接 ---------------
        AppLog.info("------------- 等待电脑连接，端口 ${bound} -------------")
        acceptThread = Thread({
            acceptLoop(server)
        }, "pm-accept")
        acceptThread?.start()
        return bound
    }

    /**
     * 告诉电脑屏幕真实像素变了。还没通过验证码时不发。
     * 参数 width、height 是旋转之后的宽高。
     */
    fun sendScreen(width: Int, height: Int) {
        val peer = active ?: return
        if (width > 0 && height > 0) queue { writeMessage(Protocol.TYPE_SCREEN, Protocol.screenPayload(width, height), peer) }
    }

    /** 发布控制权限。参数 canControl 是辅助服务状态；只发给当前认证的电脑。 */
    fun sendControl(canControl: Boolean) {
        val peer = active ?: return
        if (peer.lastControl == canControl) return
        peer.lastControl = canControl
        queue { writeMessage(Protocol.TYPE_CONTROL, byteArrayOf(if (canControl) 1 else 0), peer) }
    }

    /** 取得当前允许操作的连接标识。无参数；无权限时返回 null，主线程据此丢弃上次连接留下的手势。 */
    fun inputSession(): Any? = active?.takeIf { !it.socket.isClosed && displayStatus() == DisplayStatus.LIVE && !it.captureFailed }

    /** 获取本次截图的会话编号；没有可共享的已认证会话时返回 null，避免后台空转。 */
    fun captureEpoch(): Long? {
        val peer = active ?: return null
        synchronized(peer) {
            val policy = syncPolicy(peer)
            return if (policy.mode != 1) epoch.get() else null
        }
    }

    /** 发布刚截的 JPEG。参数 token 对应发起截图时的会话，策略变化或断开后不再发送它。 */
    fun offerFrame(token: Long, jpeg: ByteArray) {
        val peer = active ?: return
        synchronized(peer) {
            val policy = syncPolicy(peer)
            if (token != epoch.get() || policy.mode == 1) return
            peer.captureFailed = false
            publishStatus(peer, policy)
            peer.latest.set(jpeg)
            scheduleFrame(peer)
        }
    }

    /** 截图被系统拒绝或失效时清除上一帧；参数 token 用来排除旧回调，捕获线程继续重试。 */
    fun captureFailed(token: Long) {
        val peer = active ?: return
        synchronized(peer) {
            val policy = syncPolicy(peer)
            if (token != epoch.get() || policy.mode == 1) return
            peer.captureFailed = true
            publishStatus(peer, DisplayStatus.CAPTURE_FAILED)
        }
    }

    /** 显示器、锁屏或应用共享范围有变化时立即更新当前连接，心跳和连接本身继续。 */
    fun refreshPrivacy() {
        val peer = active ?: return
        synchronized(peer) { syncPolicy(peer) }
    }

    /** 将参数 peer 的系统共享策略与最新状态对齐。调用方持有 peer 锁；变化时丢弃在途旧截图。 */
    private fun syncPolicy(peer: Peer): DisplayStatus {
        val policy = displayStatus()
        if (peer.policy != policy) {
            epoch.incrementAndGet()
            peer.policy = policy
            peer.latest.set(null)
            peer.captureFailed = false
            // 切换共享状态后先清掉旧帧，等新帧到达才显示可共享或只读。
            publishStatus(peer, if (policy.mode == 1) policy else DisplayStatus.WAITING_FRAME)
        }
        return policy
    }

    /** 把参数 status 的持续状态发给 peer；暂停时一并发黑帧，让旧版电脑也清掉上一张画面。 */
    private fun publishStatus(peer: Peer, status: DisplayStatus) {
        if (peer.lastStatus == status) return
        peer.lastStatus = status
        val payload = byteArrayOf(status.mode.toByte()) + status.reason.toByteArray(Charsets.UTF_8)
        queue { writeMessage(Protocol.TYPE_DISPLAY, payload, peer) }
        if (status.mode == 1) {
            peer.latest.set(BankGuard.blackJpeg())
            scheduleFrame(peer)
        }
    }

    /** 安排写最新画面。参数 peer 是截屏时的连接；慢网络最多积压一张待发图片。 */
    private fun scheduleFrame(peer: Peer) {
        if (!peer.draining.compareAndSet(false, true)) return
        queue {
            try {
                if (active !== peer) return@queue
                val frame = peer.latest.getAndSet(null) ?: return@queue
                val visible = if (displayStatus().mode != 1 && !peer.captureFailed) frame else BankGuard.blackJpeg()
                writeMessage(Protocol.TYPE_FRAME, visible, peer)
            } finally {
                peer.draining.set(false)
                if (active === peer && peer.latest.get() != null) scheduleFrame(peer)
            }
        }
    }

    /** 将参数 block 交给发送线程；停止后到达的截图和状态回调可直接丢弃。 */
    private fun queue(block: () -> Unit) {
        if (!running.get()) return
        try {
            writer.execute(block)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            if (running.get()) AppLog.error("投屏发送队列不可用", error)
        }
    }

    /** 服务停止时唤醒阻塞的读写线程。无参数、无返回值。 */
    private fun disconnectClient() {
        epoch.incrementAndGet()
        try {
            client.get()?.close()
        } catch (error: Exception) {
            AppLog.error("断开电脑失败", error)
        }
    }

    /** 停掉监听、断开电脑、关掉发送线程。可以重复调用。 */
    fun close(reason: String) {
        val peer = active
        if (peer != null && !peer.socket.isClosed) {
            // 网络拥塞时主线程只短暂等候，随后关闭 socket 唤醒所有读写线程。
            val sent = CountDownLatch(1)
            queue {
                try {
                    writeMessage(Protocol.TYPE_ERROR, reason.toByteArray(Charsets.UTF_8), peer)
                } finally {
                    sent.countDown()
                }
            }
            sent.await(150, TimeUnit.MILLISECONDS)
        }
        running.set(false)
        disconnectClient()
        try {
            serverSocket?.close()
        } catch (error: Exception) {
            AppLog.error("关闭监听失败", error)
        }
        writer.shutdownNow()
        acceptThread?.join(1000)
    }

    /** 等电脑连接。参数 server 为监听套接字，同时只接待一个握手或认证会话。 */
    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (error: Exception) {
                if (running.get()) AppLog.error("等待电脑时中断", error)
                break
            }
            if (!client.compareAndSet(null, socket) || !running.get()) {
                socket.use {
                    try {
                        it.getOutputStream().write(Protocol.encode(Protocol.TYPE_BUSY, "手机已有连接，正在等待".toByteArray(Charsets.UTF_8)))
                    } catch (error: Exception) {
                        AppLog.info("电脑在忙碌提示送达前退出")
                    }
                }
                continue
            }
            Thread({
                try {
                    handleClient(socket)
                } finally {
                    client.compareAndSet(socket, null)
                }
            }, "pm-client").start()
        }
    }

    /** 参数 socket 是刚接入的电脑。先验证固定码和本次手机授权，只有成功后才发送画面和接受操作。 */
    private fun handleClient(socket: Socket) {
        AppLog.info("------------- 有电脑连上来 ${socket.inetAddress?.hostAddress} -------------")
        var sessionAuthed = false
        var supportsResume = false
        var intentional = false
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = 8000
            val input = DataInputStream(socket.getInputStream())
            val peer = Peer(socket)
            val (helloType, helloPayload) = readMessage(input, 128)
            val hello = helloPayload.toString(Charsets.UTF_8)
            supportsResume = helloType == Protocol.TYPE_RESUME
            var resume = if (supportsResume) hello.substringAfter('\n', "") else null
            val given = if (supportsResume) hello.substringBefore('\n') else hello.trim()
            if ((!supportsResume && helloType != Protocol.TYPE_HELLO) || !acceptCode(given)) {
                writeMessage(Protocol.TYPE_ERROR, "验证码不对".toByteArray(Charsets.UTF_8), peer)
                return
            }
            // 新网络的握手可能早于页面收到网络变化通知。从网卡复查，地址未就绪时让 Mac 继续恢复原会话。
            if (NetAddresses.preferredIpv4() == null) {
                writeMessage(Protocol.TYPE_BUSY, "手机正在等待局域网".toByteArray(Charsets.UTF_8), peer)
                return
            }
            // 新版 HELLO 的尾随换行是能力标记，旧版手机会 trim 后照常核对验证码。
            val provisional = helloType == Protocol.TYPE_HELLO && hello == "$code\n"
            val open = { running.get() && !socket.isClosed }
            if (provisional) {
                val refusal = authorize(null, true, open)
                if (refusal != null) {
                    writeMessage(Protocol.TYPE_ERROR, refusal.toByteArray(Charsets.UTF_8), peer)
                    return
                }
                val proposal = sessionInfo() ?: return
                writeMessage(Protocol.TYPE_SESSION, proposal.toByteArray(Charsets.UTF_8), peer)
                val cutoff = SystemClock.elapsedRealtime() + 8000
                while (true) {
                    val remaining = cutoff - SystemClock.elapsedRealtime()
                    if (remaining <= 0) return
                    socket.soTimeout = remaining.toInt()
                    val (ack, data) = readMessage(input, 8)
                    if (ack == Protocol.TYPE_SESSION && data.isEmpty()) break
                    if (ack != Protocol.TYPE_PING || data.isNotEmpty()) return
                    writeMessage(Protocol.TYPE_PONG, ByteArray(0), peer)
                }
                resume = proposal.substringBefore('\n')
                supportsResume = true
            }
            val refusal = authorize(resume, false, open)
            if (refusal != null) {
                writeMessage(Protocol.TYPE_ERROR, refusal.toByteArray(Charsets.UTF_8), peer)
                return
            }
            sessionAuthed = true
            socket.soTimeout = 60_000
            epoch.incrementAndGet()
            if (!provisional) {
                val info = sessionInfo() ?: return
                writeMessage(Protocol.TYPE_SESSION, info.toByteArray(Charsets.UTF_8), peer)
            }
            val (width, height) = sizeProvider()
            if (width > 0 && height > 0) writeMessage(Protocol.TYPE_SCREEN, Protocol.screenPayload(width, height), peer)
            active = peer
            sendControl(MirrorAccessibilityService.instance != null)
            refreshPrivacy()
            AppLog.info("------------- 验证码通过，开始发送画面 -------------")
            while (running.get() && !socket.isClosed) {
                val (type, payload) = try {
                    readMessage(input)
                } catch (_: SocketTimeoutException) {
                    AppLog.info("电脑连续 60 秒没有回应，断开连接")
                    break
                }
                if (type == Protocol.TYPE_SESSION && payload.isEmpty()) {
                    supportsResume = true
                    continue
                }
                if (type == Protocol.TYPE_DISCONNECT && payload.isEmpty()) {
                    intentional = true
                    break
                }
                if (type != Protocol.TYPE_PING && inputSession() == null) {
                    files.reset()
                    report("请先在手机上亮屏并解锁")
                    continue
                }
                try {
                    when (type) {
                        Protocol.TYPE_PING -> replyPing(peer)
                        Protocol.TYPE_TAP -> handleTap(payload)
                        Protocol.TYPE_SWIPE -> handleSwipe(payload)
                        Protocol.TYPE_TEXT -> handleText(payload)
                        Protocol.TYPE_KEY -> handleKey(payload)
                        Protocol.TYPE_BUTTON -> handleButton(payload)
                        Protocol.TYPE_BRIGHTNESS -> handleBrightness(payload)
                        Protocol.TYPE_FILE_BEGIN -> handleFileBegin(payload)
                        Protocol.TYPE_FILE_CHUNK -> if (!refuseBank()) tell(files.chunk(payload)) else files.reset()
                        Protocol.TYPE_FILE_END -> if (!refuseBank()) tell(files.end(payload.firstOrNull()?.toInt() == 1)) else files.reset()
                        else -> AppLog.info("忽略未知消息类型 ${type}")
                    }
                } catch (error: RuntimeException) {
                    AppLog.error("执行电脑请求失败，类型 ${type}，保留投屏连接", error)
                    report("手机没有允许这次操作，投屏连接已保留")
                }
            }
        } catch (error: Exception) {
            if (running.get()) AppLog.info("电脑连接中断，已认证 ${sessionAuthed}，原因 ${error.javaClass.simpleName}：${error.message}")
        } finally {
            active = null
            epoch.incrementAndGet()
            try {
                socket.close()
            } finally {
                if (sessionAuthed) onSessionEnded(intentional || !supportsResume)
                files.reset()
            }
        }
    }

    /**
     * 核对验证码。错太多次就先别试，免得局域网里有人穷举。
     * 返回值 true 表示通过。
     */
    private fun acceptCode(given: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < lockedUntil) return false
        if (given == code) {
            failures = 0
            return true
        }
        failures += 1
        AppLog.info("验证码错误，第 ${failures} 次")
        if (failures >= 8) {
            lockedUntil = now + 30_000
            failures = 0
            AppLog.info("验证码错误太多，暂停 30 秒")
        }
        return false
    }

    /** 读一帧。长度异常直接断开这条连接。返回类型和载荷。 */
    private fun readMessage(input: DataInputStream, limit: Int = Protocol.MAX_BYTES): Pair<Int, ByteArray> {
        val size = input.readInt()
        if (size < 1 || size > limit) {
            throw IllegalStateException("消息长度不对 ${size}")
        }
        val body = ByteArray(size)
        input.readFully(body)
        val type = body[0].toInt() and 0xFF
        return type to body.copyOfRange(1, body.size)
    }

    /** 回应参数 peer 发来的心跳；写端阻塞时多次探活只排一条回应，不会挤占读线程或一直累积。 */
    private fun replyPing(peer: Peer) {
        if (!peer.pongPending.compareAndSet(false, true)) return
        queue {
            try {
                writeMessage(Protocol.TYPE_PONG, ByteArray(0), peer)
            } finally {
                peer.pongPending.set(false)
            }
        }
    }

    /** 给当前认证连接排队回包。参数 type、payload 是消息类型和内容，读线程可以继续等心跳和断线。 */
    private fun sendMessage(type: Int, payload: ByteArray) {
        val peer = active ?: return
        queue { writeMessage(type, payload, peer) }
    }

    /** 写一条消息。参数 type、payload 是协议内容，peer 固定为消息产生时的那条连接；写失败唤醒读线程。 */
    private fun writeMessage(type: Int, payload: ByteArray, peer: Peer) {
        if (peer.socket.isClosed) return
        try {
            synchronized(peer.output) {
                peer.output.write(Protocol.encode(type, payload))
                peer.output.flush()
            }
        } catch (error: Exception) {
            if (!peer.socket.isClosed) AppLog.error("发给电脑失败", error)
            peer.socket.close()
        }
    }

    /** 把比例坐标变成点击。辅助功能没开时告诉电脑一声，最多 5 秒说一次。 */
    private fun handleTap(payload: ByteArray) {
        if (refuseBank()) return
        val point = Protocol.readPoint(payload) ?: return
        report(MirrorAccessibilityService.tap(point.first, point.second))
    }

    /** 把比例坐标变成滑动或长按。 */
    private fun handleSwipe(payload: ByteArray) {
        if (refuseBank()) return
        val swipe = Protocol.readSwipe(payload) ?: return
        report(
            MirrorAccessibilityService.swipe(
                swipe.x1,
                swipe.y1,
                swipe.x2,
                swipe.y2,
                swipe.durationMs,
            ),
        )
    }

    /** 把文字追加进手机上正在聚焦的输入框。 */
    private fun handleText(payload: ByteArray) {
        if (refuseBank()) return
        val text = Protocol.readText(payload) ?: return
        report(MirrorAccessibilityService.insertText(text))
    }

    /**
     * 键盘上不是文字的按键：退格、回车、方向键、全选、复制这些。
     * 载荷第 1 个字节是 Protocol.KEY_ 编号，第 2 个字节是 Protocol.MOD_ 修饰，可以没有。
     * 复制和剪切会先把选中的文字发给 Mac，这样 Mac 的剪贴板里也有一份。
     */
    private fun handleKey(payload: ByteArray) {
        if (refuseBank()) return
        if (payload.isEmpty()) return
        val code = payload[0].toInt() and 0xFF
        val modifiers = if (payload.size > 1) payload[1].toInt() and 0xFF else 0
        if (code == Protocol.KEY_COPY || code == Protocol.KEY_CUT) {
            val selected = MirrorAccessibilityService.selectedText()
            if (selected != null) sendMessage(Protocol.TYPE_CLIPBOARD, selected.toByteArray(Charsets.UTF_8))
        }
        report(MirrorAccessibilityService.key(code, modifiers))
    }

    /** Mac 开始传一个文件。开头信息读不出来就不收。 */
    private fun handleFileBegin(payload: ByteArray) {
        if (refuseBank()) return
        val head = Protocol.readFileBegin(payload)
        if (head == null) {
            AppLog.error("文件开头信息格式不对")
            return
        }
        tell(files.begin(head.first, head.second))
    }

    /** Mac 拖了亮度滑块。0 到 100 是百分比，其他值表示把亮度交还给手机。 */
    private fun handleBrightness(payload: ByteArray) {
        val value = payload.firstOrNull()?.toInt()?.and(0xFF) ?: return
        tell(onBrightness(if (value <= 100) value else null))
    }

    /** 返回、主页、最近任务。 */
    private fun handleButton(payload: ByteArray) {
        if (refuseBank()) return
        if (payload.isEmpty()) return
        report(MirrorAccessibilityService.button(payload[0].toInt() and 0xFF))
    }

    /**
     * 当前应用不能共享时拒绝电脑操作。
     * 返回值 true 表示已经拒绝，调用方不要再执行。
     */
    private fun refuseBank(): Boolean {
        if (!BankGuard.blocked()) return false
        report(BankGuard.refuseMessage())
        return true
    }

    /** 把一句话发给电脑显示出来。null 表示没什么要说的。传文件的结果用它，每一句都要送到。 */
    private fun tell(message: String?) {
        if (message.isNullOrBlank()) return
        sendMessage(Protocol.TYPE_INFO, message.toByteArray(Charsets.UTF_8))
    }

    /** 把操作失败的原因发给电脑，最多 5 秒说一次，免得连续点击时刷屏。空字符串表示成功，不发。 */
    private fun report(message: String?) {
        if (message.isNullOrBlank()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastInfoAt < 5000) return
        lastInfoAt = now
        sendMessage(Protocol.TYPE_INFO, message.toByteArray(Charsets.UTF_8))
    }
}
