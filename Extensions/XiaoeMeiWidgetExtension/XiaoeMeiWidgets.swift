import SwiftUI
import WidgetKit

struct SharedWidgetSnapshot: Codable {
    struct UnreadPreview: Codable, Identifiable {
        var id: String { peerID }
        let peerID: String
        let title: String
        let unreadCount: Int
        let preview: String
        let timestamp: TimeInterval
    }

    let account: String
    let totalUnread: Int
    let recentUnreads: [UnreadPreview]
    let todaySteps: Int
    let updatedAt: TimeInterval

    static let placeholder = SharedWidgetSnapshot(
        account: "offline",
        totalUnread: 0,
        recentUnreads: [],
        todaySteps: 0,
        updatedAt: Date().timeIntervalSince1970
    )

    static func load() -> SharedWidgetSnapshot {
        let appGroupID = "group.dev.agentwechat.xiaomei"
        var candidates: [URL] = []
        if let groupURL = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupID) {
            candidates.append(groupURL.appendingPathComponent("widget_snapshot.json"))
        }
        if let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first {
            candidates.append(appSupport.appendingPathComponent("XiaoeMeiSharedBridge/widget_snapshot.json"))
        }
        for url in candidates {
            if let data = try? Data(contentsOf: url),
               let decoded = try? JSONDecoder().decode(SharedWidgetSnapshot.self, from: data) {
                return decoded
            }
        }
        return .placeholder
    }
}

struct LiteTalkWidgetEntry: TimelineEntry {
    let date: Date
    let snapshot: SharedWidgetSnapshot
}

struct LiteTalkWidgetProvider: TimelineProvider {
    func placeholder(in context: Context) -> LiteTalkWidgetEntry {
        LiteTalkWidgetEntry(date: Date(), snapshot: .placeholder)
    }

    func getSnapshot(in context: Context, completion: @escaping (LiteTalkWidgetEntry) -> Void) {
        completion(LiteTalkWidgetEntry(date: Date(), snapshot: SharedWidgetSnapshot.load()))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<LiteTalkWidgetEntry>) -> Void) {
        let entry = LiteTalkWidgetEntry(date: Date(), snapshot: SharedWidgetSnapshot.load())
        let refresh = Calendar.current.date(byAdding: .minute, value: 15, to: Date()) ?? Date().addingTimeInterval(900)
        completion(Timeline(entries: [entry], policy: .after(refresh)))
    }
}

struct LiteTalkQuickWidgetView: View {
    @Environment(\.widgetFamily) private var family
    let entry: LiteTalkWidgetEntry

    var body: some View {
        Group {
            if family == .systemSmall {
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        Image(systemName: "message.badge.filled.fill")
                            .foregroundStyle(.green)
                        Text("小而美")
                            .font(.caption.weight(.semibold))
                        Spacer()
                        if entry.snapshot.totalUnread > 0 {
                            Text("\(entry.snapshot.totalUnread)")
                                .font(.caption2.bold())
                                .foregroundStyle(.white)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Color.red, in: Capsule())
                        }
                    }
                    Spacer()
                    if let first = entry.snapshot.recentUnreads.first {
                        Text(first.title)
                            .font(.subheadline.weight(.semibold))
                            .lineLimit(1)
                        Text(first.preview.isEmpty ? "新消息" : first.preview)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    } else {
                        Text("暂无未读消息")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    HStack(spacing: 10) {
                        Link(destination: URL(string: "xiaomei://scan")!) {
                            Label("扫一扫", systemImage: "qrcode.viewfinder")
                                .font(.caption2.weight(.medium))
                        }
                        Link(destination: URL(string: "xiaomei://myqr")!) {
                            Label("二维码", systemImage: "qrcode")
                                .font(.caption2.weight(.medium))
                        }
                    }
                    .foregroundStyle(.green)
                }
            } else {
                HStack(spacing: 14) {
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Image(systemName: "message.badge.filled.fill")
                                .foregroundStyle(.green)
                            Text("未读 \(entry.snapshot.totalUnread)")
                                .font(.subheadline.weight(.semibold))
                        }
                        if entry.snapshot.recentUnreads.isEmpty {
                            Text("打开小而美查看最新消息与联系人")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        } else {
                            ForEach(entry.snapshot.recentUnreads.prefix(3)) { item in
                                Link(destination: URL(string: "xiaomei://chat?id=\(item.peerID.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? item.peerID)")!) {
                                    HStack(spacing: 6) {
                                        Text(item.title)
                                            .font(.caption.weight(.medium))
                                            .lineLimit(1)
                                        Text(item.preview)
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                        Spacer()
                                        Text("\(item.unreadCount)")
                                            .font(.caption2.bold())
                                            .foregroundStyle(.red)
                                    }
                                }
                            }
                        }
                        Spacer(minLength: 0)
                    }
                    Divider()
                    VStack(alignment: .leading, spacing: 8) {
                        Link(destination: URL(string: "xiaomei://scan")!) {
                            Label("扫一扫", systemImage: "qrcode.viewfinder")
                        }
                        Link(destination: URL(string: "xiaomei://myqr")!) {
                            Label("我的二维码", systemImage: "qrcode")
                        }
                        Link(destination: URL(string: "xiaomei://desktop")!) {
                            Label("小程序桌面", systemImage: "app.dashed")
                        }
                    }
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.green)
                }
            }
        }
        .containerBackground(.fill.tertiary, for: .widget)
    }
}

struct LiteTalkWeRunWidgetView: View {
    @Environment(\.widgetFamily) private var family
    let entry: LiteTalkWidgetEntry

    private let stepGoal = 10_000

    var body: some View {
        let steps = entry.snapshot.todaySteps
        let progress = min(1.0, Double(steps) / Double(stepGoal))

        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Image(systemName: "figure.walk")
                    .foregroundStyle(.green)
                Text("微信运动")
                    .font(.caption.weight(.semibold))
                Spacer()
                if family == .systemMedium {
                    Text("目标 \(stepGoal) 步")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 2)
            Text("\(steps)")
                .font(.system(size: family == .systemSmall ? 28 : 34, weight: .bold, design: .rounded))
                .monospacedDigit()
                .foregroundStyle(.primary)
            Text("今日步数 · 完成 \(Int(progress * 100))%")
                .font(.caption2)
                .foregroundStyle(.secondary)
            ProgressView(value: progress)
                .tint(.green)
        }
        .widgetURL(URL(string: "xiaomei://werun"))
        .containerBackground(.fill.tertiary, for: .widget)
    }
}

struct LiteTalkQuickWidget: Widget {
    let kind: String = "LiteTalkQuickWidget"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: LiteTalkWidgetProvider()) { entry in
            LiteTalkQuickWidgetView(entry: entry)
        }
        .configurationDisplayName("小而美快捷入口")
        .description("查看未读消息，并一键打开扫一扫、我的二维码与小程序桌面。")
        .supportedFamilies([.systemSmall, .systemMedium])
    }
}

struct LiteTalkWeRunWidget: Widget {
    let kind: String = "LiteTalkWeRunWidget"

    var body: some WidgetConfiguration {
        StaticConfiguration(kind: kind, provider: LiteTalkWidgetProvider()) { entry in
            LiteTalkWeRunWidgetView(entry: entry)
        }
        .configurationDisplayName("微信运动今日步数")
        .description("在主屏幕查看今日微信运动步数并一键进入排行榜。")
        .supportedFamilies([.systemSmall, .systemMedium])
    }
}

@main
struct XiaoeMeiWidgetBundle: WidgetBundle {
    var body: some Widget {
        LiteTalkQuickWidget()
        LiteTalkWeRunWidget()
    }
}
