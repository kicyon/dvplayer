//! 三端共享的界面规格（尺寸 + 字号层级）。
//!
//! 为什么要放在 core：macOS / Windows / Android 各自写一套常量，就会出现
//! 「我的媒体 300×150 / 248×124 / 200×100」这种同一张卡三种尺寸的问题。
//! 这里给出**唯一的数值来源**，三端只做单位换算：
//!
//! - macOS 用 pt，1:1 采用；
//! - Windows 用 DIP，1:1 采用；
//! - Android 用 dp/sp，1:1 采用。
//!
//! 也就是说：**这三个数字在三端是同一个数**，不做等比缩放。
//! 屏幕更窄时（手机）由各端按「可容纳几张卡」取舍列表密度，
//! 但单张卡、hero 高度、间距必须取同一份值。
//!
//! 数值以 `docs/UI-DESIGN.md` 的层级表为准；改这里等于改三端。

use serde::Serialize;

/// 卡片 / 横幅的尺寸与间距（单位：pt = DIP = dp）。
#[derive(Clone, Copy, Serialize)]
pub struct Metrics {
    /// 首页 hero 横幅高度：视口的 58%，夹在 360–560。
    pub hero_min_height: f32,
    pub hero_max_height: f32,
    pub hero_viewport_ratio: f32,
    /// 继续观看卡：宽 × 高（16:9 画面部分）。
    pub continue_card_width: f32,
    pub continue_card_height: f32,
    /// 「我的媒体」合集卡：宽 × 高（2:1）。
    pub library_card_width: f32,
    pub library_card_height: f32,
    /// 合集卡圆角。
    pub library_card_radius: f32,
    /// 横向行内卡片间距。
    pub row_span: f32,
    /// 区块之间（竖向）的间距。
    pub section_gap: f32,
    /// 页面左右留白。
    pub page_margin: f32,
    /// 海报行里的卡片宽度（单库一行）。
    pub poster_card_width: f32,
    /// 窄屏（手机）系数：视口宽度小于 `narrow_breakpoint` 时，
    /// 卡片按这个比例缩小，否则一行只能放下一张。
    ///
    /// 2/3 让 300×150 变成 200×100——这正是手机上一屏能放 2 张的宽度。
    /// 桌面临界值以下才会用到，所以「三端同一个数」在大屏上完全成立。
    pub narrow_scale: f32,
    /// 窄屏阈值（pt / dp / DIP）。
    pub narrow_breakpoint: f32,
    /// 窄屏 hero 高度：竖屏手机没有「视口 58%」的余量，
    /// 0.58 × 914dp 会占掉整屏一半以上，所以窄屏固定一个值。
    /// 规则在 `hero_height_for(viewport_height, viewport_width)` 里统一判。
    pub hero_narrow_height: f32,
}

impl Default for Metrics {
    fn default() -> Self {
        Self {
            hero_min_height: 360.0,
            hero_max_height: 560.0,
            hero_viewport_ratio: 0.58,
            continue_card_width: 300.0,
            continue_card_height: 169.0,
            library_card_width: 300.0,
            library_card_height: 150.0,
            library_card_radius: 12.0,
            row_span: 16.0,
            section_gap: 32.0,
            page_margin: 40.0,
            poster_card_width: 160.0,
            narrow_scale: 2.0 / 3.0,
            narrow_breakpoint: 600.0,
            hero_narrow_height: 392.0,
        }
    }
}

impl Metrics {
    /// 给定视口高度，算出 hero 应该多高（宽屏规则：视口比例 + 上下限）。
    pub fn hero_height(&self, viewport: f32) -> f32 {
        (viewport * self.hero_viewport_ratio)
            .clamp(self.hero_min_height, self.hero_max_height)
    }

    /// 三端唯一入口：宽屏按视口比例，窄屏取固定高度。
    ///
    /// 只看视口**宽度**判窄屏（和卡片缩放同一条阈值），
    /// 所以同一台设备上「卡片缩小」和「hero 改固定高」永远同时发生。
    pub fn hero_height_for(&self, viewport_height: f32, viewport_width: f32) -> f32 {
        if viewport_width < self.narrow_breakpoint {
            self.hero_narrow_height
        } else {
            self.hero_height(viewport_height)
        }
    }

    /// 合集卡的宽高比（渲染封面时用同一个比例，别在渲染器里另写一份）。
    pub fn library_aspect(&self) -> f32 {
        self.library_card_width / self.library_card_height
    }

    /// 该视口宽度下，卡片实际用的缩放（窄屏 2/3，桌面 1）。
    pub fn scale(&self, viewport_width: f32) -> f32 {
        if viewport_width < self.narrow_breakpoint { self.narrow_scale } else { 1.0 }
    }

    /// 合集卡在该视口下的实际宽高。
    pub fn library_card(&self, viewport_width: f32) -> (f32, f32) {
        let k = self.scale(viewport_width);
        (self.library_card_width * k, self.library_card_height * k)
    }

    /// 继续观看卡在该视口下的实际宽高。
    pub fn continue_card(&self, viewport_width: f32) -> (f32, f32) {
        let k = self.scale(viewport_width);
        (self.continue_card_width * k, self.continue_card_height * k)
    }
}

/// 五级字号层级（单位：pt = DIP = sp）。
///
/// 只允许用这五档 + hero 的显示级标题。卡片标题**永远取 `card`**，
/// 不随字数缩放、不因两字变大——这是用户反复强调的一条。
#[derive(Clone, Copy, Serialize)]
pub struct TypeScale {
    /// 页面标题（「服务器」「记录」这类整页标题）。
    pub page: f32,
    /// 区块标题（「继续观看」「我的媒体」）。
    pub section: f32,
    /// 卡片标题（海报名、合集库名、继续观看的标题）。
    pub card: f32,
    /// 副标题（卡片第二行「还剩 1:23:51」、简介）。
    pub subtitle: f32,
    /// 元信息（年份 / 集数 / 分辨率这类）。
    pub meta: f32,
    /// 徽章 / 小标签。
    pub badge: f32,
}

impl Default for TypeScale {
    fn default() -> Self {
        Self {
            page: 27.0,
            section: 16.0,
            card: 14.0,
            subtitle: 12.5,
            meta: 12.5,
            badge: 11.5,
        }
    }
}

/// hero 上的显示级字号：只由横幅高度决定，同样不随字数变化。
pub fn hero_title_size(hero_height: f32) -> f32 {
    (hero_height * 0.125).clamp(40.0, 64.0)
}

/// 英文原名 = 中文标题 × 0.34。
pub fn hero_subtitle_size(hero_height: f32) -> f32 {
    (hero_title_size(hero_height) * 0.34).round()
}

/// 整份界面规格，一次返回给三端。
#[derive(Clone, Copy, Serialize)]
pub struct Layout {
    pub metrics: Metrics,
    pub type_scale: TypeScale,
}

impl Default for Layout {
    fn default() -> Self {
        Self { metrics: Metrics::default(), type_scale: TypeScale::default() }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn metrics_are_single_sourced_for_every_platform() {
        let layout = Layout::default();
        // 这三个数字就是三端要用的同一个值：改这里必须同时是「三端一致」。
        assert_eq!(layout.metrics.library_card_width, 300.0);
        assert_eq!(layout.metrics.library_card_height, 150.0);
        assert_eq!(layout.metrics.continue_card_width, 300.0);
        // 合集卡是 2:1：渲染封面时也用这个比例，避免卡片和画布对不上。
        assert!((layout.metrics.library_aspect() - 2.0).abs() < f32::EPSILON);
    }

    #[test]
    fn narrow_screens_scale_cards_by_the_same_factor() {
        let metrics = Metrics::default();
        // 桌面：原尺寸。
        assert_eq!(metrics.library_card(1440.0), (300.0, 150.0));
        assert_eq!(metrics.continue_card(1440.0), (300.0, 169.0));
        // 手机（< 600）：按 2/3，得到 200×100 —— 一屏两张。
        assert_eq!(metrics.library_card(411.0), (200.0, 100.0));
        assert!((metrics.continue_card(411.0).0 - 200.0).abs() < 0.01);
        // 比例不因缩放而变：合集卡永远是 2:1。
        let (w, h) = metrics.library_card(411.0);
        assert!((w / h - 2.0).abs() < 1e-5);
    }

    #[test]
    fn narrow_screens_use_one_rule_for_cards_and_hero() {
        let metrics = Metrics::default();
        // 手机（411×914dp）：hero 固定 392，卡片按 2/3。
        assert_eq!(metrics.hero_height_for(914.0, 411.0), 392.0);
        assert_eq!(metrics.library_card(411.0), (200.0, 100.0));
        // 桌面（1440×900）：hero 走比例，卡片原尺寸。
        assert_eq!(metrics.hero_height_for(900.0, 1440.0), 522.0_f32.min(560.0));
        assert_eq!(metrics.library_card(1440.0), (300.0, 150.0));
        // 判定只看宽度：宽视口（914）即使高度只有 411，也走宽屏规则（比例后夹到下限 360）。
        assert_eq!(metrics.hero_height_for(411.0, 914.0), 360.0);
    }

    #[test]
    fn hero_height_is_clamped() {
        let metrics = Metrics::default();
        assert_eq!(metrics.hero_height(400.0), 360.0);   // 400*0.58=232 → 抬到下限
        assert_eq!(metrics.hero_height(800.0), 464.0);   // 中间段按比例
        assert_eq!(metrics.hero_height(2000.0), 560.0);  // 上限
    }

    #[test]
    fn type_scale_is_ordered() {
        let t = TypeScale::default();
        assert!(t.page > t.section && t.section > t.card);
        assert!(t.card > t.subtitle && t.subtitle >= t.meta);
        assert!(t.meta > t.badge);
    }

    #[test]
    fn hero_titles_never_scale_with_text_length() {
        // 只由横幅高度决定：同一个高度永远得到同一个字号。
        assert_eq!(hero_title_size(464.0), 58.0);
        assert_eq!(hero_title_size(464.0), hero_title_size(464.0));
        // 夹在 40–64：极窄 / 极宽的窗口都不会跑出层级。
        assert_eq!(hero_title_size(100.0), 40.0);
        assert_eq!(hero_title_size(2000.0), 64.0);
        assert_eq!(hero_subtitle_size(464.0), 20.0);
    }
}
