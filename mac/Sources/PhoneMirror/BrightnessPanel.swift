import SwiftUI

/**
 点「亮度」弹出的小面板。
 功能：一根滑块调手机屏幕亮度，一个按钮把亮度交还给手机自己管。调的结果会记住，下次连上自动用上。
 注意：滑块拖到哪，手机马上跟到哪。亮度按整数百分比发，数字没变就不重复发。
 */
struct BrightnessPanel: View {
    @ObservedObject var session: MirrorSession
    /** 记住的亮度，0 到 100。负数表示不管，用手机自己的亮度。 */
    @AppStorage(MirrorSession.brightnessKey) private var brightness = -1.0

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("手机屏幕亮度")
                    .font(.system(size: 13, weight: .semibold))
                Spacer()
                Text(brightness < 0 ? "手机自己的亮度" : "\(Int(brightness))%")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            HStack(spacing: 8) {
                Image(systemName: "sun.min")
                Slider(value: level, in: 0...100)
                Image(systemName: "sun.max.fill")
            }
            Button("恢复手机自己的亮度") {
                brightness = -1
                session.setBrightness(nil)
            }
            .disabled(brightness < 0)
            Text("调暗只是屏幕变暗，手机没有锁，这里照样能看能操作。")
                .font(.caption)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(16)
        .frame(width: 280)
    }

    /** 滑块读写的值。还没调过时滑块先停在中间，一拖动就记下来并发给手机。 */
    private var level: Binding<Double> {
        Binding(
            get: { brightness < 0 ? 50 : brightness },
            set: { value in
                let percent = value.rounded()
                if percent == brightness { return }
                brightness = percent
                session.setBrightness(Int(percent))
            }
        )
    }
}
