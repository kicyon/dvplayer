//! 分区的解析与合并。
//!
//! 合并粒度是「分区 + 列表/映射条目」：
//! - `value` 分区整体按 HLC 取新；
//! - `list` / `map` 按条目 id 取新，删除以墓碑条目传播；
//! - 平台不认识的键/分区原样保留，随加密包往返。
//!
//! HLC 为 `{t: 毫秒, c: 计数器, d: 设备 id}`，按 `(t, c, d)` 字典序比较。
//! 本机推进规则：墙钟更大用 `(now, 0)`，否则 `(base.t, base.c + 1)`；
//! 保证同一设备的连续修改严格递增，即使墙钟回拨或同一毫秒内保存两次。

use std::collections::{BTreeMap, BTreeSet};

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use super::package::hash_json;

/// 墓碑至少保留 90 天。过期墓碑被清除后，一台离线超过 90 天的设备
/// 再回来时可能把旧条目带回（合并只会「取新」，没有服务端权威版本）。
/// 这是有意的取舍：无限保留墓碑会让包随时间膨胀，而 90 天已覆盖正常使用。
pub const TOMBSTONE_RETENTION_DAYS: i64 = 90;
pub const TOMBSTONE_RETENTION_MS: i64 = TOMBSTONE_RETENTION_DAYS * 24 * 60 * 60 * 1000;
/// 远端 HLC 超前本机 24 小时只做展示告警，不拒绝合并。
pub const HLC_FUTURE_WARN_MS: i64 = 24 * 60 * 60 * 1000;

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq, PartialOrd, Ord)]
#[serde(rename_all = "camelCase", default)]
pub struct Rev {
    pub t: i64,
    pub c: u32,
    pub d: String,
}

impl Rev {
    pub fn is_zero(&self) -> bool {
        self.t == 0 && self.c == 0 && self.d.is_empty()
    }

    pub fn new(t: i64, c: u32, d: impl Into<String>) -> Self {
        Self { t, c, d: d.into() }
    }
}

/// 本机修改后的下一个 HLC。`base` 是本机上次提交的时钟。
pub fn next_rev(base: &Rev, now_ms: i64, device_id: &str) -> Rev {
    if now_ms > base.t {
        Rev::new(now_ms, 0, device_id)
    } else {
        Rev::new(base.t, base.c.saturating_add(1), device_id)
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Item {
    pub id: String,
    pub rev: Rev,
    pub deleted: bool,
    pub data: Option<Value>,
    /// 条目信封里不认识的字段，原样保留。
    pub extra: Map<String, Value>,
}

impl Item {
    pub fn payload_hash(&self) -> String {
        let mut value = Map::new();
        value.insert("deleted".to_owned(), Value::Bool(self.deleted));
        if let Some(data) = &self.data {
            value.insert("data".to_owned(), data.clone());
        }
        hash_json(&Value::Object(value))
    }

    fn from_json(value: &Value) -> Option<Self> {
        let object = value.as_object()?;
        let id = object.get("id")?.as_str()?.to_owned();
        if id.is_empty() || id.len() > 512 {
            return None;
        }
        let rev: Rev = object
            .get("rev")
            .cloned()
            .and_then(|value| serde_json::from_value(value).ok())
            .unwrap_or_default();
        let deleted = object.get("deleted").and_then(Value::as_bool).unwrap_or(false);
        let data = object.get("data").cloned();
        let mut extra = Map::new();
        for (key, value) in object {
            if !matches!(key.as_str(), "id" | "rev" | "deleted" | "data") {
                extra.insert(key.clone(), value.clone());
            }
        }
        Some(Self { id, rev, deleted, data, extra })
    }

    fn to_json(&self) -> Value {
        let mut object = Map::new();
        object.insert("id".to_owned(), Value::String(self.id.clone()));
        object.insert("rev".to_owned(), serde_json::to_value(&self.rev).unwrap_or(Value::Null));
        if self.deleted {
            object.insert("deleted".to_owned(), Value::Bool(true));
        }
        if let Some(data) = &self.data {
            object.insert("data".to_owned(), data.clone());
        }
        for (key, value) in &self.extra {
            object.entry(key.clone()).or_insert_with(|| value.clone());
        }
        Value::Object(object)
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Section {
    /// `value` / `list` / `map`；未知值原样保留。
    pub kind: String,
    pub rev: Rev,
    pub data: Option<Value>,
    pub items: BTreeMap<String, Item>,
    /// 分区信封里不认识的字段。
    pub extra: Map<String, Value>,
}

impl Section {
    pub fn from_json(value: &Value) -> Self {
        let object = value.as_object();
        let kind = object
            .and_then(|object| object.get("kind"))
            .and_then(Value::as_str)
            .unwrap_or("value")
            .to_owned();
        let rev: Rev = object
            .and_then(|object| object.get("rev"))
            .cloned()
            .and_then(|value| serde_json::from_value(value).ok())
            .unwrap_or_default();
        let data = object.and_then(|object| object.get("data")).cloned();
        let mut items = BTreeMap::new();
        if let Some(array) = object
            .and_then(|object| object.get("items"))
            .and_then(Value::as_array)
        {
            for value in array {
                if let Some(item) = Item::from_json(value) {
                    items.entry(item.id.clone()).or_insert(item);
                }
            }
        }
        // 兼容只写 tombstones 的旧包：把 id 转成删除条目。
        if let Some(array) = object
            .and_then(|object| object.get("tombstones"))
            .and_then(Value::as_array)
        {
            for value in array {
                if let Some(id) = value.as_str() {
                    let rev = rev.clone();
                    items.entry(id.to_owned()).or_insert(Item {
                        id: id.to_owned(),
                        rev,
                        deleted: true,
                        data: None,
                        extra: Map::new(),
                    });
                }
            }
        }
        let mut extra = Map::new();
        if let Some(object) = object {
            for (key, value) in object {
                if !matches!(key.as_str(), "kind" | "rev" | "data" | "items" | "tombstones") {
                    extra.insert(key.clone(), value.clone());
                }
            }
        }
        Self { kind, rev, data, items, extra }
    }

    pub fn to_json(&self) -> Value {
        let mut object = Map::new();
        object.insert("kind".to_owned(), Value::String(self.kind.clone()));
        object.insert("rev".to_owned(), serde_json::to_value(&self.rev).unwrap_or(Value::Null));
        if let Some(data) = &self.data {
            object.insert("data".to_owned(), data.clone());
        }
        if !self.items.is_empty() {
            let items = self
                .items
                .values()
                .map(Item::to_json)
                .collect::<Vec<_>>();
            object.insert("items".to_owned(), Value::Array(items));
        }
        for (key, value) in &self.extra {
            object.entry(key.clone()).or_insert_with(|| value.clone());
        }
        Value::Object(object)
    }

    /// 内容哈希（不含 rev）：用于判断本机是否真的改了这个分区。
    pub fn content_hash(&self) -> String {
        hash_json(&self.payload_view())
    }

    /// 不含 rev 的载荷视图：平台只需应用载荷变化，rev 变化不影响展示。
    /// 墓碑不计入载荷：平台应用配置时不关心删除记录，否则「本地导出没有
    /// 墓碑」会被误判成内容变化，导致每轮同步都推进 rev。
    pub fn payload_view(&self) -> Value {
        let mut object = Map::new();
        object.insert("kind".to_owned(), Value::String(self.kind.clone()));
        if let Some(data) = &self.data {
            object.insert("data".to_owned(), data.clone());
        }
        let items = self
            .items
            .values()
            .filter(|item| !item.deleted)
            .map(|item| {
                let mut value = item.to_json();
                if let Some(object) = value.as_object_mut() {
                    object.remove("rev");
                }
                value
            })
            .collect::<Vec<_>>();
        if !items.is_empty() {
            object.insert("items".to_owned(), Value::Array(items));
        }
        for (key, value) in &self.extra {
            object.entry(key.clone()).or_insert_with(|| value.clone());
        }
        Value::Object(object)
    }

    pub fn is_list(&self) -> bool {
        self.kind == "list" || self.kind == "map"
    }
}

pub struct MergeInput<'a> {
    pub local: &'a BTreeMap<String, Section>,
    pub remote: &'a BTreeMap<String, Section>,
    /// 上次成功应用（commit）的包；没有共同基线时为 None。
    pub last: Option<&'a BTreeMap<String, Section>>,
    pub supported_keys: &'a BTreeMap<String, Vec<String>>,
    /// 首次合并时，值分区默认取远端，避免本机默认值污染远端。
    pub prefer_remote_values: bool,
    pub now_ms: i64,
}

#[derive(Debug, Default)]
pub struct MergeOutput {
    pub sections: BTreeMap<String, Section>,
    /// 双方都改过的分区/条目。
    pub conflicts: Vec<String>,
    pub warnings: Vec<String>,
}

pub fn merge(input: MergeInput<'_>) -> MergeOutput {
    let mut names = BTreeSet::new();
    names.extend(input.local.keys().cloned());
    names.extend(input.remote.keys().cloned());
    if let Some(last) = input.last {
        names.extend(last.keys().cloned());
    }

    let mut output = MergeOutput::default();
    for name in names {
        let local = input.local.get(&name);
        let remote = input.remote.get(&name);
        let last = input.last.and_then(|last| last.get(&name));

        let merged = match (local, remote) {
            (Some(local), Some(remote)) => {
                if local.kind != remote.kind {
                    output.warnings.push(format!("kindMismatch:{name}"));
                    pick_section(local, remote)
                } else if local.kind == "value" {
                    let both_changed = last.is_some_and(|last| {
                        local.rev > last.rev && remote.rev > last.rev
                    });
                    let payloads_equal = local.content_hash() == remote.content_hash();
                    if both_changed {
                        output.conflicts.push(name.clone());
                    } else if last.is_none() && !input.prefer_remote_values && !payloads_equal {
                        // 没有基线（last 包被清理/损坏/从未 commit）：双方各自的修改
                        // 按 rev 硬取一边，败方修改会静默丢失。至少给出信号，不能零
                        // 信号丢数据。首次合并取远端是已文档化的设计取舍，不报。
                        output.warnings.push(format!("baselineMissing:{name}"));
                    }
                    // 首次合并没有共同基线：值分区取远端，除非远端明显更旧。
                    if input.prefer_remote_values
                        && !input.remote.is_empty()
                        && (last.is_none() || remote.rev >= local.rev)
                    {
                        merge_value_section(remote, local, &name, &input)
                    } else if local.rev > remote.rev {
                        merge_value_section(local, remote, &name, &input)
                    } else if remote.rev > local.rev {
                        merge_value_section(remote, local, &name, &input)
                    } else {
                        // 时钟完全并列：载荷相同是稳态（双方持同一已提交包），不是
                        // 冲突；载荷不同才报冲突并按载荷字节决定胜者（与 map 路径的
                        // payload_hash 比较一致）。both_changed 已报过就不再报，同一
                        // 分区至多一条冲突。
                        if !payloads_equal && !both_changed {
                            output.conflicts.push(name.clone());
                        }
                        let local_bytes = serde_json::to_vec(&local.payload_view()).unwrap_or_default();
                        let remote_bytes = serde_json::to_vec(&remote.payload_view()).unwrap_or_default();
                        if local_bytes >= remote_bytes {
                            merge_value_section(local, remote, &name, &input)
                        } else {
                            merge_value_section(remote, local, &name, &input)
                        }
                    }
                } else {
                    merge_map_section(local, remote, last, &name, &input, &mut output)
                }
            }
            (Some(local), None) => {
                if last.is_some() {
                    output.warnings.push(format!("remoteSectionMissing:{name}"));
                }
                local.clone()
            }
            (None, Some(remote)) => remote.clone(),
            // 本端不支持、远端也没有：保留上次包里的分区，别让未知数据消失。
            (None, None) => match last {
                Some(last) => last.clone(),
                None => continue,
            },
        };

        let mut merged = merged;
        if let Some(last) = last {
            preserve_unknown_from_last(
                &mut merged,
                last,
                input.supported_keys.get(&name).map(Vec::as_slice),
            );
        }
        if merged.is_list() {
            prune_tombstones(&mut merged, input.now_ms);
        }
        check_remote_clock(&name, &merged, input.now_ms, &mut output.warnings);
        output.sections.insert(name, merged);
    }

    output
}

fn pick_section(left: &Section, right: &Section) -> Section {
    if left.rev >= right.rev {
        left.clone()
    } else {
        right.clone()
    }
}

pub(crate) fn merge_value_section(
    winner: &Section,
    loser: &Section,
    name: &str,
    input: &MergeInput<'_>,
) -> Section {
    let mut section = winner.clone();
    let supported = input.supported_keys.get(name).map(Vec::as_slice);
    section.data = Some(merge_unknown(
        winner.data.as_ref(),
        loser.data.as_ref(),
        supported,
    ));
    merge_extra(&mut section.extra, &loser.extra);
    section.rev = winner.rev.clone().max(loser.rev.clone());
    section
}

fn merge_map_section(
    local: &Section,
    remote: &Section,
    last: Option<&Section>,
    name: &str,
    input: &MergeInput<'_>,
    output: &mut MergeOutput,
) -> Section {
    let supported = input.supported_keys.get(name).map(Vec::as_slice);
    let mut items = local.items.clone();
    for (id, remote_item) in &remote.items {
        match items.get_mut(id) {
            Some(local_item) => {
                // 平台导出的 map 条目只覆盖「本机有这个源」的 id：两台设备源集合
                // 不同时，prepare_local 会把对方源的条目补成墓碑。若上次基线里
                // 这条还活着、对方也仍然活着，墓碑只是「本机没这个源」的副产物，
                // 不是删除意图——保留活条目，既别删远端数据，也别报冲突。
                let last_item = last.and_then(|last| last.items.get(id));
                let tomb_vs_live = last_item.is_some_and(|last| !last.deleted)
                    && local_item.deleted != remote_item.deleted;
                if tomb_vs_live {
                    let (live, tomb) = if local_item.deleted {
                        (remote_item.clone(), local_item.clone())
                    } else {
                        (local_item.clone(), remote_item.clone())
                    };
                    let mut merged = live;
                    merged.data = Some(merge_unknown(
                        merged.data.as_ref(),
                        tomb.data.as_ref(),
                        supported,
                    ));
                    merge_extra(&mut merged.extra, &tomb.extra);
                    *local_item = merged;
                    continue;
                }
                let both_changed = last
                    .and_then(|last| last.items.get(id))
                    .is_some_and(|last| local_item.rev > last.rev && remote_item.rev > last.rev);
                if both_changed {
                    output.conflicts.push(format!("{name}:{id}"));
                }
                let (winner, loser) = if local_item.rev >= remote_item.rev {
                    (local_item.clone(), remote_item.clone())
                } else {
                    (remote_item.clone(), local_item.clone())
                };
                let mut merged = winner;
                // 并列但载荷不同（协议异常/损坏）时按字节确定胜者。
                if local_item.rev == remote_item.rev
                    && local_item.payload_hash() != remote_item.payload_hash()
                {
                    // both_changed 已报过就不再报，同一条目至多一条冲突
                    //（与 value 路径的并列分支同构）。
                    if !both_changed {
                        output.conflicts.push(format!("{name}:{id}"));
                    }
                    let local_bytes = serde_json::to_vec(&local_item.data).unwrap_or_default();
                    let remote_bytes = serde_json::to_vec(&remote_item.data).unwrap_or_default();
                    merged = if local_bytes >= remote_bytes {
                        local_item.clone()
                    } else {
                        remote_item.clone()
                    };
                }
                merged.data = Some(merge_unknown(merged.data.as_ref(), loser.data.as_ref(), supported));
                merge_extra(&mut merged.extra, &loser.extra);
                *local_item = merged;
            }
            None => {
                items.insert(id.clone(), remote_item.clone());
            }
        }
    }
    let mut section = Section {
        kind: local.kind.clone(),
        rev: local.rev.clone().max(remote.rev.clone()),
        data: None,
        items,
        extra: local.extra.clone(),
    };
    merge_extra(&mut section.extra, &remote.extra);
    section
}

/// 保留败方里平台不认识的键。已知键由胜方决定。
pub(crate) fn merge_unknown(winner: Option<&Value>, loser: Option<&Value>, supported: Option<&[String]>) -> Value {
    let Some(loser) = loser else {
        return winner.cloned().unwrap_or(Value::Null);
    };
    let Some(winner_object) = winner.and_then(Value::as_object) else {
        // 胜方不是对象（或没有值）：原样保留败方，避免丢未知数据。
        return loser.clone();
    };
    let Some(loser_object) = loser.as_object() else {
        return winner.cloned().unwrap_or(Value::Null);
    };
    let mut out = winner_object.clone();
    for (key, value) in loser_object {
        if out.contains_key(key) {
            continue;
        }
        let unknown = supported.is_none_or(|keys| !keys.iter().any(|known| known == key));
        if unknown {
            out.insert(key.clone(), value.clone());
        }
    }
    Value::Object(out)
}

pub(crate) fn merge_extra(target: &mut Map<String, Value>, other: &Map<String, Value>) {
    for (key, value) in other {
        target.entry(key.clone()).or_insert_with(|| value.clone());
    }
}

/// 本机老版本可能不认识新字段；上次成功应用的包是这些字段的缓存。
/// 即使远端当前没有该分区/条目，也把未知键补回来，避免换设备后丢失。
fn preserve_unknown_from_last(merged: &mut Section, last: &Section, supported: Option<&[String]>) {
    merge_extra(&mut merged.extra, &last.extra);
    if merged.kind == "value" {
        merged.data = Some(merge_unknown(merged.data.as_ref(), last.data.as_ref(), supported));
        return;
    }
    for item in merged.items.values_mut() {
        if let Some(last_item) = last.items.get(&item.id) {
            item.data = Some(merge_unknown(item.data.as_ref(), last_item.data.as_ref(), supported));
            merge_extra(&mut item.extra, &last_item.extra);
        }
    }
}

/// 只清除双方都不再引用、且超过保留期的墓碑。
pub fn prune_tombstones(section: &mut Section, now_ms: i64) {
    let cutoff = now_ms.saturating_sub(TOMBSTONE_RETENTION_MS);
    section
        .items
        .retain(|_, item| !(item.deleted && item.rev.t < cutoff));
}

fn check_remote_clock(name: &str, section: &Section, now_ms: i64, warnings: &mut Vec<String>) {
    let limit = now_ms.saturating_add(HLC_FUTURE_WARN_MS);
    if section.rev.t > limit {
        warnings.push(format!("remoteClockAhead:{name}"));
    }
    for item in section.items.values() {
        if item.rev.t > limit {
            warnings.push(format!("remoteClockAhead:{name}:{}", item.id));
            break;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn section(kind: &str, rev: Rev, data: Value) -> Section {
        Section {
            kind: kind.into(),
            rev,
            data: Some(data),
            ..Section::default()
        }
    }

    fn list_section(rev: Rev, items: Vec<Item>) -> Section {
        let mut map = BTreeMap::new();
        for item in items {
            map.insert(item.id.clone(), item);
        }
        Section { kind: "list".into(), rev, items: map, ..Section::default() }
    }

    fn item(id: &str, rev: Rev, data: Value) -> Item {
        Item { id: id.into(), rev, deleted: false, data: Some(data), extra: Map::new() }
    }

    #[test]
    fn hlc_is_monotonic_across_clock_rollback() {
        let base = Rev::new(1000, 2, "aa");
        // 墙钟前进：计数器归零。
        assert_eq!(next_rev(&base, 2000, "aa"), Rev::new(2000, 0, "aa"));
        // 墙钟回拨/同毫秒：t 不变、计数器 +1。
        assert_eq!(next_rev(&base, 900, "aa"), Rev::new(1000, 3, "aa"));
        assert_eq!(next_rev(&base, 1000, "aa"), Rev::new(1000, 3, "aa"));
        assert!(next_rev(&base, 900, "aa") > base);
    }

    #[test]
    fn rev_order_is_t_then_c_then_device() {
        assert!(Rev::new(2, 0, "aa") > Rev::new(1, 9, "zz"));
        assert!(Rev::new(1, 1, "aa") > Rev::new(1, 0, "zz"));
        assert!(Rev::new(1, 0, "bb") > Rev::new(1, 0, "aa"));
    }

    #[test]
    fn value_section_lww_and_unknown_keys_survive() {
        let local = section(
            "value",
            Rev::new(20, 0, "aa"),
            serde_json::json!({"mode":"dark","futureLocal":1}),
        );
        let remote = section(
            "value",
            Rev::new(10, 0, "bb"),
            serde_json::json!({"mode":"light","accent":"amber","futureRemote":2}),
        );
        let mut local_map = BTreeMap::new();
        local_map.insert("appearance".to_owned(), local);
        let mut remote_map = BTreeMap::new();
        remote_map.insert("appearance".to_owned(), remote);
        let supported = BTreeMap::from([(
            "appearance".to_owned(),
            vec!["mode".to_owned(), "accent".to_owned()],
        )]);
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: None,
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 30,
        });
        let data = output.sections["appearance"].data.as_ref().unwrap();
        assert_eq!(data["mode"], "dark"); // 本机更新
        // 值分区整体取胜：落败方没有的已知键不回流，否则会出现
        // 「字体来自 A、描边来自 B」的混合配置。
        assert!(data.get("accent").is_none());
        assert_eq!(data["futureRemote"], 2); // 未知键透传
        assert_eq!(data["futureLocal"], 1);
    }

    #[test]
    fn list_union_and_tombstoned_delete_wins() {
        let old = Rev::new(10, 0, "aa");
        let newer = Rev::new(20, 0, "bb");
        let local = list_section(old.clone(), vec![item("a", old.clone(), serde_json::json!({"n":1}))]);
        let remote = list_section(
            newer.clone(),
            vec![
                item("b", newer.clone(), serde_json::json!({"n":2})),
                Item {
                    id: "a".into(),
                    rev: newer.clone(),
                    deleted: true,
                    data: None,
                    extra: Map::new(),
                },
            ],
        );
        let local_map = BTreeMap::from([("sources".to_owned(), local)]);
        let remote_map = BTreeMap::from([("sources".to_owned(), remote)]);
        let supported = BTreeMap::new();
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: None,
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 30,
        });
        let merged = &output.sections["sources"];
        assert!(merged.items["a"].deleted);
        assert_eq!(merged.items["b"].data.as_ref().unwrap()["n"], 2);
    }

    #[test]
    fn foreign_item_tombstone_keeps_live_remote_without_conflict() {
        let old = Rev::new(10, 0, "aa");
        let local_rev = Rev::new(30, 0, "cc");
        let remote_rev = Rev::new(20, 0, "bb");
        let last = list_section(old.clone(), vec![item("foreign", old.clone(), serde_json::json!({"n":1}))]);
        let local = list_section(
            local_rev.clone(),
            vec![Item {
                id: "foreign".into(),
                rev: local_rev,
                deleted: true,
                data: None,
                extra: Map::new(),
            }],
        );
        let remote = list_section(
            remote_rev.clone(),
            vec![item("foreign", remote_rev, serde_json::json!({"n":1}))],
        );
        let local_map = BTreeMap::from([("libraries".to_owned(), local)]);
        let remote_map = BTreeMap::from([("libraries".to_owned(), remote)]);
        let last_map = BTreeMap::from([("libraries".to_owned(), last)]);
        let supported = BTreeMap::new();
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: Some(&last_map),
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 40,
        });
        let merged = &output.sections["libraries"];
        assert!(!merged.items["foreign"].deleted, "本机没有的源不能被导出的墓碑删掉");
        assert!(output.conflicts.is_empty(), "这不是冲突：{:?}", output.conflicts);
    }

    #[test]
    fn both_sides_tombstone_still_deletes() {
        let old = Rev::new(10, 0, "aa");
        let newer = Rev::new(20, 0, "bb");
        let last = list_section(old.clone(), vec![item("a", old, serde_json::json!({"n":1}))]);
        let tomb = |rev: Rev| Item {
            id: "a".into(),
            rev,
            deleted: true,
            data: None,
            extra: Map::new(),
        };
        let local = list_section(newer.clone(), vec![tomb(newer.clone())]);
        let remote = list_section(newer.clone(), vec![tomb(newer)]);
        let local_map = BTreeMap::from([("libraries".to_owned(), local)]);
        let remote_map = BTreeMap::from([("libraries".to_owned(), remote)]);
        let last_map = BTreeMap::from([("libraries".to_owned(), last)]);
        let supported = BTreeMap::new();
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: Some(&last_map),
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 30,
        });
        assert!(output.sections["libraries"].items["a"].deleted);
    }

    #[test]
    fn equal_rev_conflict_is_deterministic() {
        let rev = Rev::new(10, 0, "aa");
        let local = list_section(rev.clone(), vec![item("a", rev.clone(), serde_json::json!({"v":"local"}))]);
        let remote = list_section(rev.clone(), vec![item("a", rev.clone(), serde_json::json!({"v":"remote"}))]);
        let local_map = BTreeMap::from([("sources".to_owned(), local)]);
        let remote_map = BTreeMap::from([("sources".to_owned(), remote)]);
        let supported = BTreeMap::new();
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: None,
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 30,
        });
        assert!(output.conflicts.contains(&"sources:a".to_owned()));
        assert_eq!(output.sections["sources"].items["a"].data.as_ref().unwrap()["v"], "remote");
    }

    #[test]
    fn map_both_changed_with_equal_rev_reports_one_conflict() {
        // 设备 id 碰撞让条目 rev 并列：both_changed（双方都相对基线推进）与
        // 「并列且载荷不同」两个条件同时成立，冲突必须恰好一条（与 value
        // 路径的 value_both_changed_with_equal_rev 修复同构）。
        let baseline = Rev::new(10, 0, "aa");
        let tie = Rev::new(20, 0, "aa");
        let map_section = |rev: Rev, items: Vec<Item>| Section {
            kind: "map".into(),
            rev,
            items: items.into_iter().map(|item| (item.id.clone(), item)).collect(),
            ..Section::default()
        };
        let last = map_section(
            baseline.clone(),
            vec![item("a", baseline.clone(), serde_json::json!({"v":"base"}))],
        );
        let local = map_section(
            tie.clone(),
            vec![item("a", tie.clone(), serde_json::json!({"v":"local"}))],
        );
        let remote = map_section(tie.clone(), vec![item("a", tie, serde_json::json!({"v":"remote"}))]);
        let local_map = BTreeMap::from([("sources".to_owned(), local)]);
        let remote_map = BTreeMap::from([("sources".to_owned(), remote)]);
        let last_map = BTreeMap::from([("sources".to_owned(), last)]);
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: Some(&last_map),
            supported_keys: &BTreeMap::new(),
            prefer_remote_values: false,
            now_ms: 30,
        });
        assert_eq!(
            output.conflicts,
            vec!["sources:a".to_owned()],
            "双方同改且 rev 并列时冲突应恰好一条"
        );
        // 并列分支仍按载荷字节定胜者：{"v":"remote"} > {"v":"local"}。
        assert_eq!(output.sections["sources"].items["a"].data.as_ref().unwrap()["v"], "remote");
    }

    #[test]
    fn tombstones_expire_after_retention() {
        let now = 200 * 24 * 60 * 60 * 1000;
        let old = Rev::new(now - TOMBSTONE_RETENTION_MS - 1, 0, "aa");
        let fresh = Rev::new(now - 1000, 0, "aa");
        let mut tomb = list_section(
            old.clone(),
            vec![
                Item { id: "gone".into(), rev: old, deleted: true, data: None, extra: Map::new() },
                Item { id: "fresh".into(), rev: fresh, deleted: true, data: None, extra: Map::new() },
            ],
        );
        prune_tombstones(&mut tomb, now);
        assert!(!tomb.items.contains_key("gone"));
        assert!(tomb.items.contains_key("fresh"));
        assert_eq!(TOMBSTONE_RETENTION_DAYS, 90);
    }

    #[test]
    fn remote_clock_ahead_only_warns() {
        let now = 1_000_000;
        let remote = section(
            "value",
            Rev::new(now + HLC_FUTURE_WARN_MS + 1, 0, "bb"),
            serde_json::json!({"mode":"dark"}),
        );
        let remote_map = BTreeMap::from([("appearance".to_owned(), remote)]);
        let local_map = BTreeMap::new();
        let supported = BTreeMap::new();
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: None,
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: now,
        });
        assert!(output.warnings.iter().any(|warning| warning == "remoteClockAhead:appearance"));
        assert_eq!(output.sections["appearance"].data.as_ref().unwrap()["mode"], "dark");
    }

    #[test]
    fn unknown_sections_are_preserved() {
        let remote = section(
            "value",
            Rev::new(5, 0, "bb"),
            serde_json::json!({"anything":true}),
        );
        let remote_map = BTreeMap::from([("future".to_owned(), remote)]);
        let local_map = BTreeMap::new();
        let supported = BTreeMap::new();
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: None,
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 10,
        });
        assert_eq!(output.sections["future"].kind, "value");
        assert_eq!(output.sections["future"].data.as_ref().unwrap()["anything"], true);
    }

    #[test]
    fn deleted_then_readded_item_wins() {
        let deleted = Rev::new(20, 0, "aa");
        let readded = Rev::new(30, 0, "aa");
        let remote = list_section(
            deleted.clone(),
            vec![Item {
                id: "a".into(),
                rev: deleted,
                deleted: true,
                data: None,
                extra: Map::new(),
            }],
        );
        let local = list_section(
            readded.clone(),
            vec![item("a", readded, serde_json::json!({"n": 2}))],
        );
        let local_map = BTreeMap::from([("sources".to_owned(), local)]);
        let remote_map = BTreeMap::from([("sources".to_owned(), remote)]);
        let supported = BTreeMap::new();
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: None,
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 40,
        });
        let item = &output.sections["sources"].items["a"];
        assert!(!item.deleted);
        assert_eq!(item.data.as_ref().unwrap()["n"], 2);
    }

    #[test]
    fn both_sides_changed_with_common_baseline_reports_conflict() {
        let baseline = Rev::new(10, 0, "aa");
        let local_rev = Rev::new(20, 0, "aa");
        let remote_rev = Rev::new(21, 0, "bb");
        let last = list_section(
            baseline.clone(),
            vec![item("a", baseline.clone(), serde_json::json!({"n": 1}))],
        );
        let local = list_section(
            local_rev.clone(),
            vec![item("a", local_rev, serde_json::json!({"n": 2}))],
        );
        let remote = list_section(
            remote_rev.clone(),
            vec![item("a", remote_rev, serde_json::json!({"n": 3}))],
        );
        let local_map = BTreeMap::from([("sources".to_owned(), local)]);
        let remote_map = BTreeMap::from([("sources".to_owned(), remote)]);
        let last_map = BTreeMap::from([("sources".to_owned(), last)]);
        let supported = BTreeMap::new();
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: Some(&last_map),
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 30,
        });
        assert!(output.conflicts.iter().any(|conflict| conflict == "sources:a"));
        assert_eq!(output.sections["sources"].items["a"].data.as_ref().unwrap()["n"], 3);
    }

    #[test]
    fn last_package_restores_unknown_keys_when_remote_lost_them() {
        let rev = Rev::new(10, 0, "aa");
        let local = list_section(rev.clone(), vec![item("a", rev.clone(), serde_json::json!({"name": "A"}))]);
        let mut last = local.clone();
        last.items.get_mut("a").unwrap().data = Some(serde_json::json!({
            "name": "A",
            "lineNames": {"https://a": "主线路"},
            "futureKey": true
        }));
        let local_map = BTreeMap::from([("sources".to_owned(), local)]);
        let remote_map = BTreeMap::new();
        let last_map = BTreeMap::from([("sources".to_owned(), last)]);
        let supported = BTreeMap::from([(
            "sources".to_owned(),
            vec!["name".to_owned(), "kind".to_owned(), "base".to_owned()],
        )]);
        let output = merge(MergeInput {
            local: &local_map,
            remote: &remote_map,
            last: Some(&last_map),
            supported_keys: &supported,
            prefer_remote_values: false,
            now_ms: 20,
        });
        let data = output.sections["sources"].items["a"].data.as_ref().unwrap();
        assert_eq!(data["lineNames"]["https://a"], "主线路");
        assert_eq!(data["futureKey"], true);
    }
}
