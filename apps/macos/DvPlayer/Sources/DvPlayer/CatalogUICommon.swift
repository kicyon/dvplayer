import SwiftUI
import AppKit
import DvCore

/// 网盘目录选择器的展示请求（同一个 sheet 复用给创建库 / 绑定目录 / 快捷入口重绑）。
struct DirectoryPickerRequest: Identifiable {
    let id = UUID()
    let title: String
    let onlySource: String?
    let onPick: (CatalogNode) -> Void
}

/// 只用 catalog `page` 浏览文件夹的选择器；不预取播放直链。
struct CatalogDirectoryPicker: View {
    @EnvironmentObject private var state: AppState
    let request: DirectoryPickerRequest
    @Environment(\.dismiss) private var dismiss

    @State private var stack: [CatalogNode] = []
    @State private var nodes: [CatalogNode] = []
    @State private var cursor: UInt64?
    @State private var loading = false
    @State private var errorText: String?
    @State private var generation = 0

    private var sources: [SourceConfig] {
        state.settings.sources.filter {
            ($0.kind == "p115" || $0.kind == "quark") &&
                (request.onlySource == nil || $0.id == request.onlySource)
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            header
            Rectangle().fill(Theme.line).frame(height: 1)
            pathRow
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 4) {
                    if stack.isEmpty {
                        ForEach(sources) { source in
                            row(icon: "folder", title: source.name) {
                                stack = [CatalogNode.root(for: source)]
                                Task { await load(reset: true) }
                            }
                        }
                        if sources.isEmpty {
                            Text("没有可用的 115 / 夸克账号")
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.faint)
                                .padding(.vertical, 24)
                                .frame(maxWidth: .infinity)
                        }
                    } else {
                        if loading && nodes.isEmpty {
                            ProgressView().controlSize(.small)
                                .padding(.vertical, 28)
                                .frame(maxWidth: .infinity)
                        } else if nodes.isEmpty && errorText == nil {
                            Text("此目录下没有子文件夹")
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.faint)
                                .padding(.vertical, 24)
                                .frame(maxWidth: .infinity)
                        }
                        ForEach(nodes) { node in
                            row(icon: "folder", title: node.name) {
                                stack.append(node)
                                Task { await load(reset: true) }
                            }
                        }
                        if cursor != nil {
                            Button("加载下一页") {
                                Task { await load(reset: false) }
                            }
                            .buttonStyle(SecondaryButtonStyle())
                            .disabled(loading)
                            .padding(.top, 8)
                        }
                    }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 10)
            }
            .frame(maxHeight: 320)
            if let errorText {
                Text(errorText)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.danger)
                    .padding(.horizontal, 20)
                    .padding(.top, 6)
            }
            Rectangle().fill(Theme.line).frame(height: 1)
            footer
        }
        .frame(width: 580, height: 480)
        .background(Theme.surface)
    }

    private var header: some View {
        HStack(spacing: 10) {
            Text(request.title)
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            Spacer()
            Button(action: { dismiss() }) {
                Image(systemName: "xmark")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 26, height: 26)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("关闭")
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 14)
    }

    private var pathRow: some View {
        Text(stack.isEmpty ? "选择要浏览的网盘账号" : stack.map(\.name).joined(separator: " / "))
            .font(.system(size: Tokens.caption))
            .foregroundStyle(Theme.muted)
            .lineLimit(2)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 20)
            .padding(.vertical, 10)
    }

    private func row(icon: String, title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Image(systemName: icon)
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.muted)
                Text(title)
                    .font(.system(size: Tokens.control))
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                Spacer(minLength: 0)
                Image(systemName: "chevron.right")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(Theme.faint)
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 7)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
    }

    private var footer: some View {
        HStack(spacing: 8) {
            Button("上一级") {
                if !stack.isEmpty {
                    stack.removeLast()
                    Task { await load(reset: true) }
                }
            }
            .buttonStyle(SecondaryButtonStyle())
            .disabled(stack.isEmpty)
            Spacer()
            Button("取消") { dismiss() }
                .buttonStyle(SecondaryButtonStyle())
            Button("选择此目录") {
                if let node = stack.last {
                    request.onPick(node)
                    dismiss()
                }
            }
            .buttonStyle(PrimaryButtonStyle())
            .disabled(stack.isEmpty)
        }
        .padding(16)
    }

    private func load(reset: Bool) async {
        guard let current = stack.last else { return }
        generation += 1
        let token = generation
        loading = true
        errorText = nil
        if reset {
            nodes = []
            cursor = nil
        }
        defer {
            if token == generation { loading = false }
        }
        do {
            let page = try await MacCatalogClient.page(
                state: state, node: current, cursor: reset ? 0 : (cursor ?? 0),
                limit: 100, sort: "name")
            guard token == generation else { return }
            let folders = page.nodes.filter { $0.kind == "folder" }
            nodes = reset ? folders : nodes + folders
            cursor = page.next
        } catch {
            guard token == generation else { return }
            errorText = error.localizedDescription
        }
    }
}

/// 账号资料头像：核心返回 base64 图片；解码失败时回退源图标。
struct CatalogProfileAvatar: View {
    let profile: CatalogProfile?
    let kind: String
    var size: CGFloat = 42

    private var image: NSImage? {
        guard let encoded = profile?.avatar, !encoded.isEmpty,
              let data = Data(base64Encoded: encoded),
              let decoded = NSImage(data: data) else { return nil }
        return decoded
    }

    var body: some View {
        Group {
            if let image {
                Image(nsImage: image)
                    .resizable()
                    .scaledToFill()
                    .frame(width: size, height: size)
                    .clipShape(Circle())
                    .overlay(Circle().stroke(Theme.hairline, lineWidth: 1))
            } else {
                SourceIcon(kind: kind, size: size)
            }
        }
        .frame(width: size, height: size)
    }
}

extension CatalogLibrary {
    /// 把 catalog 库投影成现有 LibraryCard 需要的 `MediaLibrary`。
    func mediaLibrary(ownerSourceId: String, displayTitle: String) -> MediaLibrary {
        MediaLibrary(id: "catalog:\(id)", title: displayTitle,
                     sourceId: ownerSourceId, posterPath: nil, category: "cloud")
    }
}

extension CatalogNode {
    /// 从旧的云盘目录 detail id（`sourceId:f:<raw>:<base64 name>`）还原目录节点。
    static func fromLegacyItemId(_ itemId: String, title: String) -> CatalogNode? {
        let parts = itemId.split(separator: ":", maxSplits: 2, omittingEmptySubsequences: false)
        guard parts.count == 3 else { return nil }
        let source = String(parts[0])
        let inner = String(parts[2])
        let sub = inner.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
        guard sub.count == 2, !source.isEmpty else { return nil }
        let raw = String(sub[0])
        guard !raw.isEmpty else { return nil }
        let name = title.trimmingCharacters(in: .whitespaces).isEmpty ? raw : title
        return CatalogNode(source: source, raw: raw, name: name, kind: "folder",
                           itemId: itemId, size: 0, modified: 0)
    }
}
