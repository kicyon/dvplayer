import SwiftUI
import DvCore

/// 网盘目录浏览：一层层进文件夹，视频点开走现有详情 / 播放。
///
/// 复用库内网格（筛选 / 排序 / 分页都在 `BrowseView`），只多维护一条父链，
/// 让「返回」先回上一层目录，而不是直接退出详情。
struct CloudFolderBrowser: View {
    let itemId: String
    let title: String
    let onBack: () -> Void

    @EnvironmentObject private var state: AppState
    @State private var stack: [(id: String, title: String)] = []
    @State private var refresh = 0

    private var current: (id: String, title: String) {
        stack.last ?? (itemId, title)
    }

    var body: some View {
        BrowseView(
            scopeId: current.id,
            title: current.title,
            isLibrary: false,
            refreshToken: refresh,
            onBack: {
                if !stack.isEmpty {
                    stack.removeLast()
                    refresh &+= 1
                } else {
                    onBack()
                }
            },
            onOpen: { id in
                state.homeDetailId = id
            },
            onOpenFolder: { item in
                stack.append((item.id, item.title))
                refresh &+= 1
            }
        )
        .id(current.id)
    }
}
