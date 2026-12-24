import AppKit
import XCTest
@testable import PhoneMirror

/**
 用不同宽度的 JPEG 区分新旧帧。无构造参数，每个测试使用独立的串行解码队列。
 主线程先让后台完成指定操作，再统一处理显示回调，不依赖机器速度或定时等待。
 */
final class FrameDecoderTests: XCTestCase {
    private let queue = DispatchQueue(label: "test.phonemirror.decode")

    /** 生成参数 width 指定宽度的测试 JPEG 并返回字节，失败时抛出测试错误，不访问屏幕。 */
    private func jpeg(_ width: Int) throws -> Data {
        let context = try XCTUnwrap(CGContext(data: nil, width: width, height: 16, bitsPerComponent: 8, bytesPerRow: 0,
                                             space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
        let image = try XCTUnwrap(context.makeImage())
        return try XCTUnwrap(NSBitmapImageRep(cgImage: image).representation(using: .jpeg, properties: [:]))
    }

    /** 等待已经提交的解码和显示任务完成，无参数和返回值。只在测试主线程使用。 */
    @MainActor private func waitForDisplay() {
        queue.sync {}
        let finished = expectation(description: "已处理所有显示回调")
        DispatchQueue.main.async { finished.fulfill() }
        wait(for: [finished], timeout: 2)
    }

    /** 验证解码和显示积压时都只保留最新一张。无参数和返回值，测试图生成失败时抛错。 */
    @MainActor func testKeepsOnlyLatestFrame() throws {
        var widths: [Int] = []
        let decoder = FrameDecoder(queue: queue) { widths.append($0.width) }
        let old = try jpeg(16)
        // 同一串行任务内提交两次，后来的坏帧应覆盖旧帧，旧帧不能送去显示。
        queue.sync {
            decoder.submit(old)
            decoder.submit(Data())
        }
        waitForDisplay()
        XCTAssertTrue(widths.isEmpty)

        // 两次解码都在主线程处理画面前完成，应该只收到第二帧。
        decoder.submit(old)
        queue.sync {}
        decoder.submit(try jpeg(32))
        waitForDisplay()
        XCTAssertEqual(widths, [32])
    }

    /** 验证待显示旧帧被清理，暂停时旋转屏幕也不会解除遮挡。无参数和返回值，测试图生成失败时抛错。 */
    @MainActor func testPrivacySurvivesScreenChange() throws {
        var widths: [Int] = []
        let decoder = FrameDecoder(queue: queue) { widths.append($0.width) }
        decoder.submit(try jpeg(16))
        queue.sync {}
        decoder.reset(paused: true)
        decoder.reset()
        decoder.submit(try jpeg(32))
        waitForDisplay()
        XCTAssertTrue(widths.isEmpty)
        decoder.reset(paused: false)
        decoder.submit(try jpeg(48))
        waitForDisplay()
        XCTAssertEqual(widths, [48])
    }
}
