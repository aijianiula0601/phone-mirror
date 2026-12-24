import AVFAudio
import AudioToolbox
import Foundation

/** 单声道播放出口。由同一个后台队列负责启停，测试可替换成内存输出，不打开声卡。 */
protocol PhoneAudioOutput: AnyObject {
    /** 默认输出设备改变造成播放器中断时通知调用方，不能直接在系统通知线程销毁播放器。 */
    var onRouteChange: (() -> Void)? { get set }
    /** 启动播放，无返回值。render 填充系统提供的输出缓冲并返回是否有数据，设备不可用时抛错。 */
    func start(render: @escaping (UnsafeMutableBufferPointer<Float>) -> Bool) throws
    /** 停止并释放设备，无参数和返回值。允许重复调用。 */
    func stop()
}

/** 只向 Mac 默认输出设备播放，不连接本机输入节点，不改变系统音量。无构造参数，首次实际播放才创建引擎。 */
final class SpeakerOutput: PhoneAudioOutput {
    var onRouteChange: (() -> Void)?
    private var engine: AVAudioEngine?
    private var changes: NSObjectProtocol?

    /** 将参数 render 提供的单声道浮点采样交给系统混音和重采样，无返回值。启动失败时保留原始错误。 */
    func start(render: @escaping (UnsafeMutableBufferPointer<Float>) -> Bool) throws {
        if engine?.isRunning == true { return }
        stop()
        let output = AVAudioEngine()
        let device = output.outputNode.outputFormat(forBus: 0)
        guard let format = AVAudioFormat(standardFormatWithSampleRate: Double(AudioChannel.sampleRate), channels: 1),
              device.channelCount > 0, device.sampleRate > 0 else { throw CocoaError(.featureUnsupported) }
        let source = AVAudioSourceNode(format: format) { silence, _, frames, buffers in
            let list = UnsafeMutableAudioBufferListPointer(buffers)
            guard list.count == 1, let data = list[0].mData,
                  list[0].mDataByteSize >= Int(frames) * MemoryLayout<Float>.size else { return kAudio_ParamError }
            let samples = UnsafeMutableBufferPointer(start: data.assumingMemoryBound(to: Float.self), count: Int(frames))
            silence.pointee = ObjCBool(!render(samples))
            return noErr
        }
        output.attach(source)
        output.connect(source, to: output.mainMixerNode, format: format)
        try output.start()
        engine = output
        changes = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange, object: output, queue: nil) { [onRouteChange] _ in
            onRouteChange?()
        }
    }

    /** 停止本应用的音频引擎，无参数和返回值。保留系统及其他应用的音量设置。 */
    func stop() {
        if let changes { NotificationCenter.default.removeObserver(changes) }
        changes = nil
        engine?.stop()
        engine = nil
    }
}
