//! 不执行网页脚本的 HTML 解析与 CSS 选择器前导。
//!
//! 解析和选择器都在嵌入的 JS 前导（`dom_prelude.js`）里实现，运行在 QuickJS
//! 受限上下文；网页脚本、内联事件和 `javascript:` 链接从不执行。

pub const PRELUDE: &str = include_str!("dom_prelude.js");

/// 提取 HTML 文本里的 `<title>`（诊断用，不执行脚本）。
pub fn title_of(html: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let start = lower.find("<title")?;
    let open_end = html[start..].find('>')? + start + 1;
    let end = lower[open_end..].find("</title")? + open_end;
    let text = html[open_end..end].trim();
    (!text.is_empty()).then(|| text.chars().take(200).collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_title_without_scripts() {
        assert_eq!(
            title_of("<!doctype html><html><head><title> 站点配置 </title></head></html>").as_deref(),
            Some("站点配置")
        );
        assert_eq!(title_of("<script>document.title='x'</script>"), None);
    }
}
