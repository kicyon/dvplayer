//! EPG 节目单解析：XMLTV（含 gzip）与 DIYP 文本。
//!
//! 纯函数，和 `parse.rs` 一样不发请求、不写盘。XMLTV 只取节目表需要的字段
//! （channel / start / stop / title / desc），不做 DTD / 实体扩展，避免 XXE。

use std::collections::BTreeMap;
use std::io::Read;

use serde::{Deserialize, Serialize};
use time::{Date, Month, PrimitiveDateTime, Time, UtcOffset};

const MAX_XML_BYTES: usize = 64 * 1024 * 1024;
const MAX_PROGRAMMES: usize = 100_000;
const MAX_FIELD_BYTES: usize = 16 * 1024;
const INFER_LIMIT_MS: i64 = 12 * 60 * 60 * 1000;

/// 一条节目。
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Programme {
    pub title: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    pub start_ms: i64,
    /// 解析不到 stop 时用下一条的开始时间补；没有下一条就为空。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub end_ms: Option<i64>,
}

/// 一份节目单：按 XMLTV channel id（或 DIYP 频道名）分组。
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Guide {
    pub by_id: BTreeMap<String, Vec<Programme>>,
    /// `<channel><display-name>` → channel id，用小写名索引。
    pub id_by_name: BTreeMap<String, String>,
}

impl Guide {
    pub fn is_empty(&self) -> bool {
        self.by_id.is_empty()
    }

    /// 按频道可能的名字依次查（tvg-id、tvg-name、频道名），返回排序后的节目。
    pub fn lookup(&self, keys: &[&str]) -> Vec<Programme> {
        for key in keys {
            let key = key.trim();
            if key.is_empty() {
                continue;
            }
            if let Some(items) = self.by_id.get(key) {
                return items.clone();
            }
            if let Some(id) = self.id_by_name.get(&key.to_lowercase()) {
                if let Some(items) = self.by_id.get(id) {
                    return items.clone();
                }
            }
        }
        Vec::new()
    }

    /// 去掉过老 / 太远的数据，并限制每频道条数（写盘前调用）。
    pub fn trim(&mut self, now_ms: i64) {
        let oldest = now_ms - 24 * 60 * 60 * 1000;
        let newest = now_ms + 3 * 24 * 60 * 60 * 1000;
        for items in self.by_id.values_mut() {
            items.retain(|item| item.start_ms >= oldest && item.start_ms <= newest);
            if items.len() > 200 {
                items.truncate(200);
            }
        }
        self.by_id.retain(|_, items| !items.is_empty());
    }
}

/// 自动识别格式：gzip / `<?xml` / `<tv` 走 XMLTV，否则按 DIYP 文本。
pub fn parse(body: &[u8], utc_offset_minutes: i32) -> Result<Guide, String> {
    let decoded = if body.starts_with(&[0x1f, 0x8b]) {
        gunzip(body)?
    } else {
        body.to_vec()
    };
    if decoded.len() > MAX_XML_BYTES {
        return Err("节目单超过 64 MB".into());
    }
    let text = std::str::from_utf8(&decoded).map_err(|_| "节目单不是 UTF-8 文本".to_string())?;
    let head = text.trim_start();
    if head.starts_with("<?xml") || head.starts_with("<tv") || head.contains("<programme") {
        parse_xmltv(text)
    } else {
        parse_diyip(text, utc_offset_minutes)
    }
}

fn gunzip(body: &[u8]) -> Result<Vec<u8>, String> {
    let mut decoder = flate2::read::MultiGzDecoder::new(body);
    let mut out = Vec::new();
    let mut chunk = [0u8; 64 * 1024];
    loop {
        let count = decoder.read(&mut chunk).map_err(|_| "节目单 gzip 解压失败".to_string())?;
        if count == 0 {
            break;
        }
        if out.len() + count > MAX_XML_BYTES {
            return Err("节目单解压后超过 64 MB".into());
        }
        out.extend_from_slice(&chunk[..count]);
    }
    Ok(out)
}

// —— XMLTV ——

fn parse_xmltv(text: &str) -> Result<Guide, String> {
    let mut guide = Guide::default();
    let mut aliases: BTreeMap<String, String> = BTreeMap::new();

    // 频道名：`<channel id="x"><display-name>名</display-name></channel>`
    let mut cursor = 0usize;
    while let Some(offset) = find_tag(text, cursor, "<channel") {
        let tag_end = match text[offset..].find('>') {
            Some(end) => offset + end,
            None => break,
        };
        let attrs = parse_attributes(&text[offset + "<channel".len()..tag_end]);
        if let Some(id) = attrs.get("id") {
            if let Some(content_end) = text[tag_end..].find("</channel>") {
                let content = &text[tag_end + 1..tag_end + content_end];
                if let Some(name) = inner_text(content, "display-name") {
                    let name = decode_entities(&name);
                    if !name.is_empty() {
                        aliases.entry(name.to_lowercase()).or_insert_with(|| id.clone());
                    }
                }
                cursor = tag_end + content_end + "</channel>".len();
                continue;
            }
        }
        cursor = tag_end + 1;
    }
    guide.id_by_name = aliases;

    let mut programmes: Vec<(String, Programme)> = Vec::new();
    let mut cursor = 0usize;
    while let Some(offset) = find_tag(text, cursor, "<programme") {
        if programmes.len() >= MAX_PROGRAMMES {
            break;
        }
        let tag_end = match text[offset..].find('>') {
            Some(end) => offset + end,
            None => break,
        };
        let self_closing = text[..tag_end].ends_with('/');
        let attrs = parse_attributes(&text[offset + "<programme".len()..tag_end]);
        let channel = attrs.get("channel").cloned().unwrap_or_default();
        let start_raw = attrs.get("start").cloned().unwrap_or_default();
        let stop_raw = attrs.get("stop").cloned();
        if self_closing || channel.is_empty() {
            cursor = tag_end + 1;
            continue;
        }
        let Some(content_end) = text[tag_end..].find("</programme>") else {
            break;
        };
        let content = &text[tag_end + 1..tag_end + content_end];
        let title = inner_text(content, "title").map(|text| decode_entities(&text)).unwrap_or_default();
        let description = inner_text(content, "desc")
            .map(|text| decode_entities(&text))
            .filter(|text| !text.is_empty());
        cursor = tag_end + content_end + "</programme>".len();
        if title.is_empty() {
            continue;
        }
        let Ok(start_ms) = parse_xmltv_stamp(&start_raw) else {
            continue;
        };
        let end_ms = stop_raw.as_deref().and_then(|raw| parse_xmltv_stamp(raw).ok());
        programmes.push((
            channel.clone(),
            Programme { title: truncate(title, MAX_FIELD_BYTES), description: description.map(|text| truncate(text, MAX_FIELD_BYTES)), start_ms, end_ms },
        ));
    }

    for (channel, programme) in programmes {
        guide.by_id.entry(channel).or_default().push(programme);
    }
    if guide.by_id.is_empty() {
        return Err("节目单里没有可用的节目".into());
    }
    normalise(&mut guide);
    Ok(guide)
}

/// 找到 `<tag` 且后面是空白或 `>`（避免把 `<programmeX` 当成节目）。
fn find_tag(text: &str, from: usize, tag: &str) -> Option<usize> {
    let mut cursor = from;
    while let Some(offset) = text[cursor..].find(tag) {
        let absolute = cursor + offset;
        let next = text[absolute + tag.len()..].chars().next();
        if matches!(next, Some(ch) if ch.is_whitespace() || ch == '>') {
            return Some(absolute);
        }
        cursor = absolute + tag.len();
    }
    None
}

fn inner_text(content: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}");
    let close = format!("</{tag}>");
    let start = find_tag(content, 0, &open)?;
    let open_end = content[start..].find('>')? + start;
    let end = content[open_end..].find(&close)? + open_end;
    let mut inner = content[open_end + 1..end].to_owned();
    if let Some(cdata) = inner.trim().strip_prefix("<![CDATA[") {
        inner = cdata.strip_suffix("]]>").unwrap_or(cdata).to_owned();
    } else {
        // 节目名里偶尔带 `<span>` 之类的标记：只留文本。
        inner = strip_tags(&inner);
    }
    Some(inner)
}

fn strip_tags(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    let mut in_tag = false;
    for ch in value.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => out.push(ch),
            _ => {}
        }
    }
    out
}

fn parse_attributes(input: &str) -> BTreeMap<String, String> {
    let bytes = input.as_bytes();
    let mut index = 0usize;
    let mut result = BTreeMap::new();
    while index < bytes.len() {
        while index < bytes.len() && bytes[index].is_ascii_whitespace() {
            index += 1;
        }
        if index >= bytes.len() {
            break;
        }
        let key_start = index;
        while index < bytes.len() && bytes[index] != b'=' && !bytes[index].is_ascii_whitespace() {
            index += 1;
        }
        if index >= bytes.len() || bytes[index] != b'=' {
            break;
        }
        let key = input[key_start..index].to_ascii_lowercase();
        index += 1;
        while index < bytes.len() && bytes[index] == b' ' {
            index += 1;
        }
        let value = if index < bytes.len() && bytes[index] == b'"' {
            index += 1;
            let start = index;
            while index < bytes.len() && bytes[index] != b'"' {
                index += 1;
            }
            let value = &input[start..index.min(bytes.len())];
            index = (index + 1).min(bytes.len());
            value
        } else {
            let start = index;
            while index < bytes.len() && !bytes[index].is_ascii_whitespace() {
                index += 1;
            }
            &input[start..index]
        };
        result.insert(key, decode_entities(value));
    }
    result
}

fn decode_entities(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    let mut rest = value;
    while let Some(index) = rest.find('&') {
        out.push_str(&rest[..index]);
        let after = &rest[index..];
        let Some(end) = after.find(';') else {
            out.push_str(after);
            return out;
        };
        let entity = &after[1..end];
        let decoded = match entity {
            "amp" => Some('&'),
            "lt" => Some('<'),
            "gt" => Some('>'),
            "quot" => Some('"'),
            "apos" => Some('\''),
            _ if entity.starts_with("#x") || entity.starts_with("#X") => {
                u32::from_str_radix(&entity[2..], 16).ok().and_then(char::from_u32)
            }
            _ if entity.starts_with('#') => entity[1..].parse::<u32>().ok().and_then(char::from_u32),
            _ => None,
        };
        match decoded {
            Some(ch) => out.push(ch),
            None => out.push_str(&after[..end + 1]),
        }
        rest = &after[end + 1..];
    }
    out.push_str(rest);
    out
}

fn normalise(guide: &mut Guide) {
    for items in guide.by_id.values_mut() {
        items.sort_by(|a, b| a.start_ms.cmp(&b.start_ms));
        let mut seen = std::collections::HashSet::new();
        items.retain(|item| !item.title.is_empty() && seen.insert((item.start_ms, item.title.clone())));
        for index in 0..items.len() {
            if items[index].end_ms.is_none() {
                if let Some(next) = items.get(index + 1).map(|item| item.start_ms) {
                    if next > items[index].start_ms && next - items[index].start_ms <= INFER_LIMIT_MS {
                        items[index].end_ms = Some(next);
                    }
                }
            }
        }
    }
}

/// XMLTV 时间：`202612042330 +0800` / `20261204233000 UTC`。
fn parse_xmltv_stamp(value: &str) -> Result<i64, ()> {
    let mut fields = value.split_ascii_whitespace();
    let digits = fields.next().ok_or(())?;
    if !matches!(digits.len(), 12 | 14) || !digits.bytes().all(|byte| byte.is_ascii_digit()) {
        return Err(());
    }
    let zone = fields.next();
    if fields.next().is_some() {
        return Err(());
    }
    let year = digits[..4].parse::<i32>().map_err(|_| ())?;
    let month = Month::try_from(digits[4..6].parse::<u8>().map_err(|_| ())?).map_err(|_| ())?;
    let day = digits[6..8].parse::<u8>().map_err(|_| ())?;
    let date = Date::from_calendar_date(year, month, day).map_err(|_| ())?;
    let hour = digits[8..10].parse::<u8>().map_err(|_| ())?;
    let minute = digits[10..12].parse::<u8>().map_err(|_| ())?;
    let second = if digits.len() == 14 { digits[12..14].parse::<u8>().map_err(|_| ())? } else { 0 };
    let time = Time::from_hms(hour, minute, second).map_err(|_| ())?;
    let offset = match zone {
        None | Some("UTC") | Some("GMT") | Some("Z") => UtcOffset::UTC,
        Some(zone) if zone.len() >= 5 => {
            let sign = if zone.starts_with('-') { -1 } else { 1 };
            let hours = zone[1..3].parse::<i8>().map_err(|_| ())?;
            let minutes = zone[3..5].parse::<i8>().map_err(|_| ())?;
            UtcOffset::from_hms(hours * sign, minutes * sign, 0).map_err(|_| ())?
        }
        Some(_) => return Err(()),
    };
    Ok(PrimitiveDateTime::new(date, time).assume_offset(offset).unix_timestamp() * 1000)
}

// —— DIYP ——

fn parse_diyip(text: &str, utc_offset_minutes: i32) -> Result<Guide, String> {
    let mut guide = Guide::default();
    let mut count = 0usize;
    for raw in text.split('\n') {
        let line = raw.trim().trim_start_matches('\u{feff}');
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some((channel, rest)) = line.split_once(',') else {
            continue;
        };
        // 节目名里可能有逗号：最后两个字段才是时间。
        let mut tail = rest.rsplitn(3, ',');
        let Some(end_raw) = tail.next() else { continue };
        let Some(start_raw) = tail.next() else { continue };
        let Some(title) = tail.next() else { continue };
        let Ok(start_ms) = parse_wall_stamp(start_raw, utc_offset_minutes) else {
            continue;
        };
        let end_ms = parse_wall_stamp(end_raw, utc_offset_minutes).ok();
        let title = title.trim();
        let channel = channel.trim();
        if channel.is_empty() || title.is_empty() {
            continue;
        }
        if let Some(end) = end_ms {
            if end <= start_ms {
                continue;
            }
        }
        guide.by_id.entry(channel.to_owned()).or_default().push(Programme {
            title: truncate(title.to_owned(), MAX_FIELD_BYTES),
            description: None,
            start_ms,
            end_ms,
        });
        count += 1;
        if count >= MAX_PROGRAMMES {
            break;
        }
    }
    if guide.by_id.is_empty() {
        return Err("节目单里没有可用的节目".into());
    }
    normalise(&mut guide);
    Ok(guide)
}

/// `2026-12-09 20:00[:00]` 或 `20261209200000`；没有时区，按调用方的本地偏移换算。
fn parse_wall_stamp(value: &str, utc_offset_minutes: i32) -> Result<i64, ()> {
    let value = value.trim();
    let digits: String = value.chars().filter(|ch| ch.is_ascii_digit()).collect();
    if !matches!(digits.len(), 12 | 14) || value.chars().any(|ch| ch.is_ascii_alphabetic() && ch != 'T' && ch != 't') {
        return Err(());
    }
    let year = digits[..4].parse::<i32>().map_err(|_| ())?;
    let month = Month::try_from(digits[4..6].parse::<u8>().map_err(|_| ())?).map_err(|_| ())?;
    let date = Date::from_calendar_date(year, month, digits[6..8].parse::<u8>().map_err(|_| ())?).map_err(|_| ())?;
    let time = Time::from_hms(
        digits[8..10].parse::<u8>().map_err(|_| ())?,
        digits[10..12].parse::<u8>().map_err(|_| ())?,
        if digits.len() == 14 { digits[12..14].parse::<u8>().map_err(|_| ())? } else { 0 },
    )
    .map_err(|_| ())?;
    let offset = UtcOffset::from_whole_seconds(utc_offset_minutes.clamp(-14 * 60, 14 * 60) * 60).map_err(|_| ())?;
    Ok(PrimitiveDateTime::new(date, time).assume_offset(offset).unix_timestamp() * 1000)
}

fn truncate(value: String, limit: usize) -> String {
    if value.len() <= limit {
        value
    } else {
        let mut end = limit;
        while end > 0 && !value.is_char_boundary(end) {
            end -= 1;
        }
        value[..end].to_owned()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn xmltv_parses_entities_timezone_and_inferred_end() {
        let body = r#"<?xml version="1.0" encoding="UTF-8"?>
<tv><channel id="cctv1"><display-name>CCTV-1</display-name></channel>
<programme channel="cctv1" start="202612091900 +0800"><title>新闻 &amp; 联播</title><desc>摘要</desc></programme>
<programme channel="cctv1" start="202612092000 +0800" stop="202612092100 +0800"><title><![CDATA[电视剧]]></title></programme>
</tv>"#;
        let guide = parse(body.as_bytes(), 0).unwrap();
        assert_eq!(guide.by_id["cctv1"].len(), 2);
        let first = &guide.by_id["cctv1"][0];
        assert_eq!(first.title, "新闻 & 联播");
        assert_eq!(first.description.as_deref(), Some("摘要"));
        assert_eq!(first.start_ms, 1_796_814_000_000);
        assert_eq!(first.end_ms, Some(1_796_817_600_000));
        assert_eq!(guide.lookup(&["CCTV-1"]).len(), 2);
    }

    #[test]
    fn xmltv_duplicates_are_removed() {
        let body = r#"<tv>
<programme channel="x" start="202612091900"><title>A</title></programme>
<programme channel="x" start="202612091900"><title>A</title></programme>
<programme channel="x" start="202612092000"><title>B</title></programme>
</tv>"#;
        let guide = parse(body.as_bytes(), 0).unwrap();
        assert_eq!(guide.by_id["x"].len(), 2);
    }

    #[test]
    fn gzip_is_detected() {
        use flate2::write::GzEncoder;
        use flate2::Compression;
        use std::io::Write;

        let mut encoder = GzEncoder::new(Vec::new(), Compression::fast());
        encoder
            .write_all(r#"<tv><programme channel="x" start="202612091900"><title>A</title></programme></tv>"#.as_bytes())
            .unwrap();
        let bytes = encoder.finish().unwrap();
        let guide = parse(&bytes, 0).unwrap();
        assert_eq!(guide.by_id["x"][0].title, "A");
    }

    #[test]
    fn diyp_handles_commas_and_time_formats() {
        let body = "CCTV-1,新闻,生活,2026-12-09 19:00:00,2026-12-09 20:00\nCCTV-1,电视剧,20261209200000,20261209210000\n";
        let guide = parse(body.as_bytes(), 480).unwrap();
        let items = &guide.by_id["CCTV-1"];
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].title, "新闻,生活");
        assert_eq!(items[0].start_ms, 1_796_814_000_000);
        assert_eq!(items[0].end_ms, Some(1_796_817_600_000));
        assert_eq!(items[1].start_ms, 1_796_817_600_000);
    }

    #[test]
    fn invalid_epg_does_not_panic() {
        assert!(parse(b"<tv><programme", 0).is_err());
        assert!(parse(b"", 0).is_err());
    }
}
