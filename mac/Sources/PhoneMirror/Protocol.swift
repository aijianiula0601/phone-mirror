import Foundation

/**
 和手机约定的二进制协议。
 一帧是 4 字节大端长度，加 1 字节类型，再加载荷。长度包含类型那 1 字节。
 改编号时要和安卓 Protocol.kt 一起改。
 */
enum Protocol {
    static let udpPort: UInt16 = 39271
    static let tcpPort: UInt16 = 39272
    static let maxBytes = 6_000_000

    static let hello: UInt8 = 1
    static let screen: UInt8 = 2
    static let frame: UInt8 = 3
    static let ping: UInt8 = 4
    static let pong: UInt8 = 5
    static let error: UInt8 = 6
    static let info: UInt8 = 7
    static let control: UInt8 = 8
    static let clipboard: UInt8 = 9
    static let tap: UInt8 = 10
    static let swipe: UInt8 = 11
    static let text: UInt8 = 12
    static let key: UInt8 = 13
    static let button: UInt8 = 14
    /** 调手机屏幕亮度。载荷 1 个字节：0 到 100 是百分比，brightnessAuto 表示交还给手机自己管。 */
    static let brightness: UInt8 = 15
    static let brightnessAuto: UInt8 = 255
    static let fileBegin: UInt8 = 16
    static let fileChunk: UInt8 = 17
    static let fileEnd: UInt8 = 18
    /** 手机签发的本次投屏凭据和恢复秒数，UTF-8 两行。只保存在本次连接的内存里。 */
    static let session: UInt8 = 19
    /** 意外断线后的首包，UTF-8 两行：原验证码、手机签发的 UUID。 */
    static let resume: UInt8 = 20
    /** Mac 主动退出，空载荷。 */
    static let disconnect: UInt8 = 21
    /** 显示状态：首字节 0 为正常、1 为暂停并清屏、2 为只读，后面是 UTF-8 提示。 */
    static let display: UInt8 = 22
    /** 手机正服务另一条连接，文字载荷说明原因。 */
    static let busy: UInt8 = 23
    /** 连续拖动和滚轮。手机通过 control 第二字节最低位声明支持。 */
    static let touch: UInt8 = 24
    /** 手机播放声首字节必须为 1，随后为 24 kHz 单声道 PCM16LE。只有首字节时立即停播。 */
    static let audio: UInt8 = 25
    static let playbackSource: UInt8 = 1
    /** 仅在 control 同时声明音频和仅共享播放声时回复空包。 */
    static let audioSupport: UInt8 = 26
    static let audioFlag: UInt8 = 0x02
    static let playbackOnlyFlag: UInt8 = 0x04
    /** 手机检测到系统通知提示音。必须是空包，不传通知内容和原提示音。 */
    static let notificationSound: UInt8 = 27

    /** 从控制状态 payload 判断能否连续操作，返回布尔值。旧手机只有一个字节，沿用单次滑动。 */
    static func supportsLiveTouch(_ payload: Data) -> Bool {
        payload.first == 1 && (payload.dropFirst().first ?? 0) & 1 != 0
    }

    static let keyBackspace: UInt8 = 1
    static let keyEnter: UInt8 = 2
    static let keyLeft: UInt8 = 3
    static let keyRight: UInt8 = 4
    static let keyUp: UInt8 = 5
    static let keyDown: UInt8 = 6
    static let keyDelete: UInt8 = 7
    static let keyTab: UInt8 = 8
    static let keyLineStart: UInt8 = 9
    static let keyLineEnd: UInt8 = 10
    static let keyTextStart: UInt8 = 11
    static let keyTextEnd: UInt8 = 12
    static let keySelectAll: UInt8 = 13
    static let keyCopy: UInt8 = 14
    static let keyCut: UInt8 = 15
    static let keyUndo: UInt8 = 16
    static let keyRedo: UInt8 = 17
    /** 按键的修饰：modShift 是边移动边选中，modWord 是按词移动或按词删除。可以加在一起。 */
    static let modShift: UInt8 = 1
    static let modWord: UInt8 = 2
    static let buttonBack: UInt8 = 1
    static let buttonHome: UInt8 = 2
    static let buttonRecents: UInt8 = 3
    static let buttonLock: UInt8 = 4

    /**
     把一条消息打成字节。
     参数 type 是类型编号，payload 是载荷。
     返回值可以直接写进 TCP。
     */
    static func encode(type: UInt8, payload: Data = Data()) -> Data {
        var out = Data()
        var size = UInt32(1 + payload.count).bigEndian
        withUnsafeBytes(of: &size) { out.append(contentsOf: $0) }
        out.append(type)
        out.append(payload)
        return out
    }

    /** 若干个大端 float，用来表示 0 到 1 的坐标。 */
    static func floats(_ values: Float...) -> Data {
        var out = Data()
        for value in values {
            var bits = value.bitPattern.bigEndian
            withUnsafeBytes(of: &bits) { out.append(contentsOf: $0) }
        }
        return out
    }

    /**
     一次滑动的载荷。
     坐标是 0 到 1，durationMs 是手指按住的时间。
     */
    static func swipePayload(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: UInt16) -> Data {
        var out = floats(x1, y1, x2, y2)
        var duration = durationMs.bigEndian
        withUnsafeBytes(of: &duration) { out.append(contentsOf: $0) }
        return out
    }

    /**
     一段要打进手机输入框的文字。
     太长或空字符串返回 nil，调用方就别发了。
     */
    static func textPayload(_ text: String) -> Data? {
        let bytes = Array(text.utf8)
        if bytes.isEmpty || bytes.count > 4000 { return nil }
        var out = Data()
        var length = UInt16(bytes.count).bigEndian
        withUnsafeBytes(of: &length) { out.append(contentsOf: $0) }
        out.append(contentsOf: bytes)
        return out
    }

    /**
     开始传一个文件的载荷：2 字节名字长度，名字，8 字节文件大小。
     参数 name 是文件名，size 是字节数。
     */
    static func fileBeginPayload(name: String, size: Int64) -> Data {
        let bytes = Array(name.utf8)
        var out = Data()
        var length = UInt16(bytes.count).bigEndian
        withUnsafeBytes(of: &length) { out.append(contentsOf: $0) }
        out.append(contentsOf: bytes)
        var total = size.bigEndian
        withUnsafeBytes(of: &total) { out.append(contentsOf: $0) }
        return out
    }
}

/**
 一次连续触摸事件。phase 表示阶段，start 和 target 是以手机左上角为原点的比例坐标。
 滚轮的 start 表示落点，target.x 固定为 0，target.y 为手指向下的有符号位移比例。
 */
struct TouchEvent: Equatable {
    /** 与手机端共用的手势阶段编号。开始和结束都带最新位置，即使中间采样被合并也能正确落点。 */
    enum Phase: UInt8 {
        case begin = 1, move = 2, end = 3, cancel = 4, wheel = 5
    }

    let phase: Phase
    let start: CGPoint
    var target: CGPoint

    /** 编码成固定 17 字节载荷，首字节是阶段，随后为四个大端浮点数。 */
    var payload: Data {
        Data([phase.rawValue]) + Protocol.floats(Float(start.x), Float(start.y), Float(target.x), Float(target.y))
    }
}

/**
 给用户看的连接失败原因。
 failed 是网络上的问题，可以自动重试。rejected 是手机明确拒绝，比如验证码不对，重试没有意义。
 */
enum LinkError: LocalizedError {
    case failed(String)
    case rejected(String)

    var errorDescription: String? {
        switch self {
        case .failed(let message), .rejected(let message):
            return message
        }
    }
}
