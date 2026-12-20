package com.phonemirror.app.net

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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onSessionEnded: () -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val authed = AtomicBoolean(false)
    /** 正在接待一台电脑。第二台连上来时直接拒掉，避免把已经连上的那台挤掉。 */
    private val serving = AtomicBoolean(false)
    private val latestFrame = AtomicReference<ByteArray?>(null)
    private val writer = Executors.newSingleThreadExecutor()
    private var serverSocket: ServerSocket? = null
    private var clientSocket: Socket? = null
    @Volatile private var clientOutput: DataOutputStream? = null
    @Volatile private var lastFrame: ByteArray? = null
    @Volatile private var lastControl: Boolean? = null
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
        if (!authed.get() || width <= 0 || height <= 0) return
        try {
            writer.execute { writeMessage(Protocol.TYPE_SCREEN, Protocol.screenPayload(width, height)) }
        } catch (error: Exception) {
            AppLog.error("发送屏幕尺寸失败", error)
        }
    }

    /**
     * 告诉电脑现在能不能操作这台手机。状态没变就不重复发。
     * 参数 canControl 为 true 表示手机上已经允许电脑操作。
     */
    fun sendControl(canControl: Boolean) {
        if (!authed.get() || lastControl == canControl) return
        lastControl = canControl
        try {
            writer.execute { writeMessage(Protocol.TYPE_CONTROL, byteArrayOf(if (canControl) 1 else 0)) }
        } catch (error: Exception) {
            AppLog.error("发送控制状态失败", error)
        }
    }

    /**
     * 放入最新一帧画面。旧的还没发出去就丢掉，避免越积越延迟。
     * 参数 jpeg 是一帧完整 JPEG。验证码没通过时只留着，不发。
     */
    fun offerFrame(jpeg: ByteArray) {
        lastFrame = jpeg
        if (!authed.get() || !running.get()) return
        latestFrame.set(visibleFrame(jpeg))
        try {
            writer.execute { drainFrames() }
        } catch (error: Exception) {
            AppLog.error("画面发送队列已关闭", error)
        }
    }

    /**
     * 当前应用不能共享时，马上换电脑上看到的画面。
     * 挡住就发黑屏。放开就把刚才留下的真实画面补回去，免得屏幕不动时一直黑着。
     */
    fun refreshPrivacy() {
        if (!authed.get() || !running.get()) return
        val real = lastFrame
        val frame = if (BankGuard.blocked()) BankGuard.blackJpeg() else real ?: return
        latestFrame.set(frame)
        try {
            writer.execute { drainFrames() }
        } catch (error: Exception) {
            AppLog.error("刷新隐私画面失败", error)
        }
        if (BankGuard.blocked()) tell(BankGuard.refuseMessage())
    }

    /** 当前应用不能共享时给电脑黑屏，否则给真实画面。 */
    private fun visibleFrame(jpeg: ByteArray): ByteArray {
        return if (BankGuard.blocked()) BankGuard.blackJpeg() else jpeg
    }

    /** 从队列里把最新画面写进当前连接。没有连接或没有新画面就返回。 */
    private fun drainFrames() {
        while (true) {
            val frame = latestFrame.getAndSet(null) ?: return
            writeMessage(Protocol.TYPE_FRAME, frame)
        }
    }

    /** 停掉监听、断开电脑、关掉发送线程。可以重复调用。 */
    fun close() {
        running.set(false)
        authed.set(false)
        try {
            clientSocket?.close()
        } catch (error: Exception) {
            AppLog.error("断开电脑失败", error)
        }
        try {
            serverSocket?.close()
        } catch (error: Exception) {
            AppLog.error("关闭监听失败", error)
        }
        writer.shutdownNow()
        acceptThread?.join(1000)
    }

    /** 等电脑连上来。已经连上过的电脑断开后，由上层停掉投屏，不再继续等下一台。 */
    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (error: Exception) {
                if (running.get()) AppLog.error("等待电脑时中断", error)
                break
            }
            if (!serving.compareAndSet(false, true)) {
                AppLog.info("已经有电脑连着，拒绝另一条连接")
                try {
                    socket.close()
                } catch (error: Exception) {
                    AppLog.error("拒绝多余连接失败", error)
                }
                continue
            }
            // 接待放在单独线程，这边才能继续 accept，把多出来的连接立刻拒掉
            Thread({
                try {
                    handleClient(socket)
                } finally {
                    serving.set(false)
                }
            }, "pm-client").start()
        }
    }

    /**
     * 处理一台电脑的整段连接：先对验证码，再收点击、发画面。
     * 参数 socket 是刚 accept 到的连接。函数返回时连接已经关掉。
     */
    private fun handleClient(socket: Socket) {
        AppLog.info("------------- 有电脑连上来 ${socket.inetAddress?.hostAddress} -------------")
        var sessionAuthed = false
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = 8000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            clientSocket = socket
            clientOutput = output
            val hello = readMessage(input)
            val given = hello.second.toString(Charsets.UTF_8).trim()
            if (hello.first != Protocol.TYPE_HELLO || !acceptCode(given)) {
                writeMessage(Protocol.TYPE_ERROR, "验证码不对".toByteArray(Charsets.UTF_8))
                return
            }
            socket.soTimeout = 15000
            authed.set(true)
            sessionAuthed = true
            try {
                onConnectionChanged(true)
            } catch (error: Exception) {
                AppLog.error("通知电脑已连上失败", error)
            }
            val (width, height) = sizeProvider()
            if (width > 0 && height > 0) {
                writeMessage(Protocol.TYPE_SCREEN, Protocol.screenPayload(width, height))
            }
            sendControl(MirrorAccessibilityService.instance != null)
            // 屏幕不动的时候手机不会出新画面，把手头最新的一帧补给刚连上的电脑
            val pending = lastFrame?.let { visibleFrame(it) } ?: if (BankGuard.blocked()) BankGuard.blackJpeg() else null
            if (pending != null && latestFrame.compareAndSet(null, pending)) {
                writer.execute { drainFrames() }
            }
            if (BankGuard.blocked()) tell(BankGuard.refuseMessage())
            AppLog.info("------------- 验证码通过，开始发送画面 -------------")
            while (running.get()) {
                val (type, payload) = try {
                    readMessage(input)
                } catch (_: SocketTimeoutException) {
                    AppLog.info("电脑长时间没有回应，断开")
                    break
                }
                when (type) {
                    Protocol.TYPE_PING -> writeMessage(Protocol.TYPE_PONG, ByteArray(0))
                    Protocol.TYPE_TAP -> handleTap(payload)
                    Protocol.TYPE_SWIPE -> handleSwipe(payload)
                    Protocol.TYPE_TEXT -> handleText(payload)
                    Protocol.TYPE_KEY -> handleKey(payload)
                    Protocol.TYPE_BUTTON -> {
                        handleButton(payload)
                        // 锁屏会中断这次连接，投屏必须马上停，不能继续等电脑自己连回来
                        if (payload.firstOrNull()?.toInt() == Protocol.BUTTON_LOCK) {
                            AppLog.info("电脑要求锁屏，结束这次投屏")
                            break
                        }
                    }
                    Protocol.TYPE_BRIGHTNESS -> handleBrightness(payload)
                    Protocol.TYPE_FILE_BEGIN -> handleFileBegin(payload)
                    Protocol.TYPE_FILE_CHUNK -> if (!refuseBank()) tell(files.chunk(payload)) else files.reset()
                    Protocol.TYPE_FILE_END -> if (!refuseBank()) tell(files.end(payload.firstOrNull()?.toInt() == 1)) else files.reset()
                    else -> AppLog.info("忽略未知消息类型 ${type}")
                }
            }
        } catch (error: Exception) {
            if (running.get()) AppLog.info("电脑断开了：${error.message}")
        } finally {
            authed.set(false)
            latestFrame.set(null)
            lastControl = null
            clientOutput = null
            clientSocket = null
            files.reset()
            onConnectionChanged(false)
            try {
                socket.close()
            } catch (error: Exception) {
                AppLog.error("关闭电脑连接失败", error)
            }
            if (sessionAuthed) {
                AppLog.info("------------- 电脑连接已结束，停止投屏 -------------")
                onSessionEnded()
            }
        }
    }

    /**
     * 核对验证码。错太多次就先别试，免得局域网里有人穷举。
     * 返回值 true 表示通过。
     */
    private fun acceptCode(given: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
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
    private fun readMessage(input: DataInputStream): Pair<Int, ByteArray> {
        val size = input.readInt()
        if (size < 1 || size > Protocol.MAX_BYTES) {
            throw IllegalStateException("消息长度不对 ${size}")
        }
        val body = ByteArray(size)
        input.readFully(body)
        val type = body[0].toInt() and 0xFF
        return type to body.copyOfRange(1, body.size)
    }

    /** 写一帧。没有连接时静默跳过。画面必须等验证码通过之后才写，避免和握手挤在一起。 */
    private fun writeMessage(type: Int, payload: ByteArray) {
        if ((type == Protocol.TYPE_FRAME || type == Protocol.TYPE_SCREEN) && !authed.get()) return
        val output = clientOutput ?: return
        try {
            synchronized(output) {
                output.write(Protocol.encode(type, payload))
                output.flush()
            }
        } catch (error: Exception) {
            AppLog.error("发给电脑失败", error)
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
            if (selected != null) writeMessage(Protocol.TYPE_CLIPBOARD, selected.toByteArray(Charsets.UTF_8))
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
        writeMessage(Protocol.TYPE_INFO, message.toByteArray(Charsets.UTF_8))
    }

    /** 把操作失败的原因发给电脑，最多 5 秒说一次，免得连续点击时刷屏。空字符串表示成功，不发。 */
    private fun report(message: String?) {
        if (message.isNullOrBlank()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastInfoAt < 5000) return
        lastInfoAt = now
        writeMessage(Protocol.TYPE_INFO, message.toByteArray(Charsets.UTF_8))
    }
}
