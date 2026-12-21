import Foundation
import DvCore

/// 范围条 / 源胶囊共用的库条目：服务端库或网盘媒体库（catalog:编号）。
struct ScopeLibrary: Identifiable, Hashable {
    let sourceId: String
    let sourceName: String
    let libraryId: String
    let title: String
    let cloud: Bool
    var id: String { "\(sourceId)|\(libraryId)" }
}

/// 网盘固定快捷文件夹：直接对应 catalog 节点的快照。
struct ScopeShortcut: Identifiable, Hashable {
    let sourceId: String
    let sourceName: String
    let title: String
    let node: CatalogNode
    var id: String { "\(sourceId)|\(node.raw)" }
}

/// 库清单的唯一来源：服务端库问核心（Emby / 飞牛），网盘库问 catalog home。
/// 两个来源都可能没连上，失败时返回空清单，界面提示「还没有媒体库」即可。
@MainActor
enum ScopeCatalog {
    static func libraries(state: AppState) async -> (libraries: [ScopeLibrary], shortcuts: [ScopeShortcut]) {
        var libraries = await serverLibraries(state: state)
        let cloud = await cloudEntries(state: state)
        libraries.append(contentsOf: cloud.libraries)
        return (libraries, cloud.shortcuts)
    }

    static func serverLibraries(state: AppState) async -> [ScopeLibrary] {
        var out: [ScopeLibrary] = []
        guard let core = state.core else { return out }
        guard let rows = try? await core.libraries() else { return out }
        for library in rows where library.category != "cloud" {
            out.append(ScopeLibrary(sourceId: library.sourceId,
                                    sourceName: sourceName(state, library.sourceId),
                                    libraryId: library.id,
                                    title: library.title,
                                    cloud: false))
        }
        return out
    }

    static func cloudEntries(state: AppState) async -> (libraries: [ScopeLibrary], shortcuts: [ScopeShortcut]) {
        var libraries: [ScopeLibrary] = []
        var shortcuts: [ScopeShortcut] = []
        let hasCloud = state.settings.sources.contains { $0.kind == "p115" || $0.kind == "quark" }
        guard hasCloud else { return ([], []) }
        guard let home = try? await MacCatalogClient.home(state: state) else { return ([], []) }
        for library in home.libraries {
            let title = state.settings.catalogAlias(for: library.id) ?? library.name
            let reference = "catalog:\(library.id)"
            for root in library.roots {
                let owner = root.source
                if libraries.contains(where: { $0.libraryId == reference && $0.sourceId == owner }) { continue }
                libraries.append(ScopeLibrary(sourceId: owner,
                                              sourceName: sourceName(state, owner),
                                              libraryId: reference,
                                              title: title,
                                              cloud: true))
            }
        }
        for shortcut in home.shortcuts {
            shortcuts.append(ScopeShortcut(sourceId: shortcut.node.source,
                                           sourceName: sourceName(state, shortcut.node.source),
                                           title: shortcut.node.name,
                                           node: shortcut.node))
        }
        return (libraries, shortcuts)
    }

    private static func sourceName(_ state: AppState, _ id: String) -> String {
        let name = state.settings.sources.first { $0.id == id }?.name ?? ""
        return name.isEmpty ? "媒体源" : name
    }
}
