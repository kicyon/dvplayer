//! L3 网盘媒体库核心适配器。
//!
//! 只同步用户意图和可移植元数据，不复制 SQLite 文件、本机自增 ID、绝对图片路径。
//! 实体使用确定性指纹作为跨端 ID；导出为通用 `map` 分区，由合并引擎按实体 HLC
//! 裁决并自动生成删除墓碑。应用端只做增量 upsert/删除，不重建本地数据库。
//! 已采用的图片引用由 `object_store` 维护对象 ID，本体不进入主同步包。

use super::merge::Section;
use super::object_store;
use super::{SyncError, state};
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::path::Path;
use std::time::Duration;

fn db_path(data_dir: &Path) -> std::path::PathBuf {
    data_dir.join("cloud-library.sqlite3")
}

fn stable_id(kind: &str, parts: &[&str]) -> String {
    let mut h = Sha256::new();
    h.update(kind.as_bytes());
    for part in parts {
        h.update([0]);
        h.update(part.as_bytes());
    }
    let digest = h.finalize();
    let mut out = String::with_capacity(64);
    for byte in digest {
        use std::fmt::Write as _;
        let _ = write!(out, "{byte:02x}");
    }
    out
}

fn ensure_uid_table(db: &Connection) -> Result<(), SyncError> {
    db.execute_batch(
        "CREATE TABLE IF NOT EXISTS _sync_catalog_uid(
            kind TEXT NOT NULL, local_id INTEGER NOT NULL, uid TEXT NOT NULL,
            PRIMARY KEY(kind, local_id), UNIQUE(kind, uid));",
    )
    .map_err(|_| SyncError::internal("无法创建媒体库同步映射表"))
}

fn uid_for_lib(
    db: &Connection,
    local_id: i64,
    name: &str,
    mode: &str,
    roots: &[(String, String, String)],
) -> Result<String, SyncError> {
    let mapped: Option<String> = db
        .query_row(
            "SELECT uid FROM _sync_catalog_uid WHERE kind='library' AND local_id=?",
            [local_id],
            |row| row.get(0),
        )
        .optional()
        .map_err(|_| SyncError::internal("媒体库同步映射读取失败"))?;
    if let Some(uid) = mapped {
        return Ok(uid);
    }
    let uid = lib_uid(name, mode, roots);
    db.execute(
        "INSERT OR IGNORE INTO _sync_catalog_uid(kind,local_id,uid) VALUES('library',?,?)",
        params![local_id, uid],
    )
    .map_err(|_| SyncError::internal("媒体库同步映射写入失败"))?;
    Ok(uid)
}

fn lib_uid(name: &str, mode: &str, roots: &[(String, String, String)]) -> String {
    let mut sorted: Vec<String> = roots
        .iter()
        .map(|(source, raw, node)| format!("{source}\u{1f}{raw}\u{1f}{node}"))
        .collect();
    sorted.sort();
    let joined = sorted.join("\u{1e}");
    stable_id("lib", &[name, mode, &joined])
}

fn root_uid(lib: &str, source: &str, raw: &str) -> String {
    stable_id("root", &[lib, source, raw])
}

fn shortcut_uid(source: &str, raw: &str) -> String {
    stable_id("shortcut", &[source, raw])
}

fn override_uid(lib: &str, source: &str, raw: &str) -> String {
    stable_id("override", &[lib, source, raw])
}

fn meta_uid(lib: &str, source: &str, raw: &str) -> String {
    stable_id("meta", &[lib, source, raw])
}

fn member_uid(lib: &str, source: &str, raw: &str, root_source: &str, root_raw: &str) -> String {
    stable_id("member", &[lib, source, raw, root_source, root_raw])
}

fn has_table(db: &Connection, name: &str) -> bool {
    db.query_row(
        "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name=?)",
        [name],
        |row| row.get::<_, i64>(0),
    )
    .unwrap_or(0) != 0
}

fn table_exists(db: &Connection) -> bool {
    has_table(db, "library")
}

fn roots_for(db: &Connection, lib: i64) -> Result<Vec<(String, String, String)>, SyncError> {
    let mut stmt = db
        .prepare("SELECT source,raw,node FROM root WHERE lib=? ORDER BY id")
        .map_err(|_| SyncError::internal("媒体库根目录查询失败"))?;
    let rows = stmt
        .query_map([lib], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?, row.get::<_, String>(2)?))
        })
        .map_err(|_| SyncError::internal("媒体库根目录查询失败"))?;
    Ok(rows.flatten().collect())
}

/// 导出为 `map` 分区：每个实体一条 item，库/根/手工匹配/快捷入口是权威用户数据，
/// 成员索引和刮削元数据是可重建派生数据。
pub fn export(data_dir: &Path) -> Result<Option<Value>, SyncError> {
    export_with(data_dir, None)
}

/// 导出分区；已知同步命名空间时把本地图片当场换算成对象引用并入队上传，
/// 使首次同步就携带海报引用，不必等对象上传后的下一次同步。
pub fn export_with(
    data_dir: &Path,
    object_id_for: Option<&dyn Fn(&[u8]) -> String>,
) -> Result<Option<Value>, SyncError> {
    let path = db_path(data_dir);
    if !path.is_file() {
        return Ok(None);
    }
    let db = Connection::open(&path).map_err(|_| SyncError::internal("无法读取网盘媒体库"))?;
    db.busy_timeout(Duration::from_secs(5))
        .map_err(|_| SyncError::internal("无法读取网盘媒体库"))?;
    if !table_exists(&db) {
        return Ok(None);
    }
    ensure_uid_table(&db)?;
    let mut items: Vec<Value> = Vec::new();
    let mut lib_uids: BTreeMap<i64, String> = BTreeMap::new();

    let mut stmt = db
        .prepare("SELECT id,name,mode,online,rules FROM library ORDER BY id")
        .map_err(|_| SyncError::internal("媒体库查询失败"))?;
    let rows = stmt
        .query_map([], |row| {
            Ok((
                row.get::<_, i64>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, bool>(3)?,
                row.get::<_, String>(4)?,
            ))
        })
        .map_err(|_| SyncError::internal("媒体库查询失败"))?;
    for row in rows.flatten() {
        let (local_id, name, mode, online, rules) = row;
        let roots_raw = roots_for(&db, local_id)?;
        let uid = uid_for_lib(&db, local_id, &name, &mode, &roots_raw)?;
        lib_uids.insert(local_id, uid.clone());
        let policy: Option<String> = db
            .query_row("SELECT prefs FROM scrape_policy WHERE lib=?", [local_id], |row| row.get(0))
            .optional()
            .ok()
            .flatten();
        items.push(json!({
            "id": format!("lib:{uid}"),
            "data": {
                "lib": uid, "name": name, "mode": mode, "online": online,
                "rules": rules, "policy": policy,
            }
        }));
        for (source, raw, node) in roots_raw {
            let root_uid_value = root_uid(&uid, &source, &raw);
            items.push(json!({
                "id": format!("root:{root_uid_value}"),
                "data": { "lib": uid, "source": source, "raw": raw, "node": node },
            }));
        }
    }

    let mut sstmt = db
        .prepare("SELECT source,raw,node,name,rank,hidden FROM shortcut ORDER BY rank,id")
        .map_err(|_| SyncError::internal("快捷入口查询失败"))?;
    let srows = sstmt
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, i64>(4)?,
                row.get::<_, bool>(5)?,
            ))
        })
        .map_err(|_| SyncError::internal("快捷入口查询失败"))?;
    for (source, raw, node, name, rank, hidden) in srows.flatten() {
        let uid = shortcut_uid(&source, &raw);
        items.push(json!({
            "id": format!("shortcut:{uid}"),
            "data": {
                "uid": uid, "source": source, "raw": raw, "node": node,
                "name": name, "rank": rank, "hidden": hidden,
            },
        }));
    }
    if has_table(&db, "match_override") {
        let mut stmt = db
            .prepare(
                "SELECT o.lib,a.source,a.raw,o.revision,o.title,o.kind,o.tmdb
                 FROM match_override o JOIN asset a ON a.id=o.asset
                 ORDER BY o.lib,a.source,a.raw",
            )
            .map_err(|_| SyncError::internal("匹配覆盖查询失败"))?;
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, i64>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, i64>(3)?,
                    row.get::<_, Option<String>>(4)?,
                    row.get::<_, Option<String>>(5)?,
                    row.get::<_, Option<i64>>(6)?,
                ))
            })
            .map_err(|_| SyncError::internal("匹配覆盖查询失败"))?;
        for (lib_id, source, raw, revision, title, kind, tmdb) in rows.flatten() {
            let Some(lib_uid_value) = lib_uids.get(&lib_id) else { continue };
            let uid = override_uid(lib_uid_value, &source, &raw);
            items.push(json!({
                "id": format!("override:{uid}"),
                "data": {
                    "lib": lib_uid_value, "source": source, "raw": raw,
                    "revision": revision, "title": title, "kind": kind, "tmdb": tmdb,
                },
            }));
        }
    }

    {
        let mut mstmt = db
            .prepare(
                "SELECT c.lib,a.source,a.raw,c.details,c.poster,c.poster_locked
                 FROM catalog_meta c JOIN asset a ON a.id=c.asset ORDER BY c.lib,a.source,a.raw",
            )
            .map_err(|_| SyncError::internal("刮削元数据查询失败"))?;
        let mrows = mstmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, i64>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                    row.get::<_, String>(3)?,
                    row.get::<_, String>(4)?,
                    row.get::<_, bool>(5)?,
                ))
            })
            .map_err(|_| SyncError::internal("刮削元数据查询失败"))?;
        for (lib_id, source, raw, details, poster, locked) in mrows.flatten() {
            let Some(lib_uid_value) = lib_uids.get(&lib_id) else { continue };
            let uid = meta_uid(lib_uid_value, &source, &raw);
            let portable = object_store::portable_details_with(
                data_dir,
                &details,
                (!poster.is_empty()).then_some(poster.as_str()),
                object_id_for,
            );
            items.push(json!({
                "id": format!("meta:{uid}"),
                "data": {
                    "lib": lib_uid_value, "source": source, "raw": raw,
                    "details": portable, "posterLocked": locked,
                },
            }));
        }
    }

    if has_table(&db, "member") {
        let mut stmt = db
            .prepare(
                "SELECT l.id,l.name,l.mode,a.source,a.raw,a.node,
                        rs.source,rs.raw,
                        m.title,m.kind,m.season,m.episode,m.series,m.parent,
                        m.details,m.added,m.online
                 FROM member m JOIN root r ON m.root=r.id JOIN library l ON l.id=r.lib
                 JOIN asset a ON a.id=m.asset JOIN root rs ON rs.id=m.root
                 WHERE m.missing=0 ORDER BY m.root,m.asset",
            )
            .map_err(|_| SyncError::internal("媒体库成员查询失败"))?;
        let rows = stmt
            .query_map([], |row| {
                Ok((
                    row.get::<_, i64>(0)?, row.get::<_, String>(1)?, row.get::<_, String>(2)?,
                    row.get::<_, String>(3)?, row.get::<_, String>(4)?, row.get::<_, String>(5)?,
                    row.get::<_, String>(6)?, row.get::<_, String>(7)?,
                    row.get::<_, String>(8)?, row.get::<_, String>(9)?,
                    row.get::<_, Option<i64>>(10)?, row.get::<_, Option<i64>>(11)?,
                    row.get::<_, Option<String>>(12)?, row.get::<_, String>(13)?,
                    row.get::<_, String>(14)?, row.get::<_, i64>(15)?, row.get::<_, bool>(16)?,
                ))
            })
            .map_err(|_| SyncError::internal("媒体库成员查询失败"))?;
        for row in rows.flatten() {
            let (lib_id, name, mode, source, raw, asset_node, root_source, root_raw,
                 title, kind, season, episode, series, parent, details, added, online) = row;
            let lib_uid_value = if let Some(uid) = lib_uids.get(&lib_id) {
                uid.clone()
            } else {
                let roots = roots_for(&db, lib_id).unwrap_or_default();
                uid_for_lib(&db, lib_id, &name, &mode, &roots)?
            };
            let uid = member_uid(&lib_uid_value, &source, &raw, &root_source, &root_raw);
            items.push(json!({
                "id": format!("member:{uid}"),
                "data": {
                    "uid": uid, "lib": lib_uid_value, "source": source, "raw": raw,
                    "assetNode": asset_node, "rootSource": root_source, "rootRaw": root_raw,
                    "title": title, "kind": kind, "season": season, "episode": episode,
                    "series": series, "parent": parent,
                    "details": object_store::portable_details_with(
                        data_dir,
                        &details,
                        None,
                        object_id_for,
                    ),
                    "added": added, "online": online,
                },
            }));
        }
    }

    if has_table(&db, "catalog_account") {
        let mut astmt = db
            .prepare("SELECT source,owner FROM catalog_account ORDER BY source")
            .map_err(|_| SyncError::internal("媒体库账号映射查询失败"))?;
        let arows = astmt
            .query_map([], |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)))
            .map_err(|_| SyncError::internal("媒体库账号映射查询失败"))?;
        for (source, owner) in arows.flatten() {
            // owner 只含不可逆账号指纹，用来在新设备校验当前凭据是否仍是原账号。
            let uid = stable_id("account", &[&source]);
            items.push(json!({
                "id": format!("account:{uid}"),
                "data": {"source": source, "owner": owner},
            }));
        }
    }

    Ok(Some(json!({"kind": "map", "items": items})))
}

struct LocalIndex {
    libs_by_uid: BTreeMap<String, i64>,
    libs_by_id: BTreeMap<i64, String>,
    roots: BTreeMap<String, i64>,
    shortcuts: BTreeMap<String, i64>,
    overrides: BTreeMap<String, (i64, i64)>,
    metas: BTreeMap<String, (i64, i64)>,
    members: BTreeMap<String, (i64, i64)>,
}

fn build_local_index(db: &Connection) -> Result<LocalIndex, SyncError> {
    let mut libs_by_uid = BTreeMap::new();
    let mut libs_by_id = BTreeMap::new();
    let mut stmt = db
        .prepare("SELECT id,name,mode FROM library ORDER BY id")
        .map_err(|_| SyncError::internal("媒体库读取失败"))?;
    let libs: Vec<(i64, String, String)> = stmt
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
        .map_err(|_| SyncError::internal("媒体库读取失败"))?
        .flatten()
        .collect();
    drop(stmt);
    for (id, name, mode) in libs {
        let roots = roots_for(db, id)?;
        let uid = uid_for_lib(db, id, &name, &mode, &roots)?;
        libs_by_id.insert(id, uid.clone());
        libs_by_uid.insert(uid, id);
    }
    let mut roots = BTreeMap::new();
    {
        let mut stmt = db
            .prepare("SELECT r.id,r.lib,r.source,r.raw FROM root r")
            .map_err(|_| SyncError::internal("根目录映射读取失败"))?;
        let rows = stmt
            .query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, String>(2)?, r.get::<_, String>(3)?)))
            .map_err(|_| SyncError::internal("根目录映射读取失败"))?;
        for (id, lib, source, raw) in rows.flatten() {
            if let Some(lib_uid) = libs_by_id.get(&lib) {
                roots.insert(root_uid(lib_uid, &source, &raw), id);
            }
        }
    }
    let mut shortcuts = BTreeMap::new();
    if has_table(db, "shortcut") {
        let mut stmt = db
            .prepare("SELECT id,source,raw FROM shortcut")
            .map_err(|_| SyncError::internal("快捷入口映射读取失败"))?;
        let rows = stmt
            .query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?)))
            .map_err(|_| SyncError::internal("快捷入口映射读取失败"))?;
        for (id, source, raw) in rows.flatten() {
            shortcuts.insert(shortcut_uid(&source, &raw), id);
        }
    }
    let mut overrides = BTreeMap::new();
    if has_table(db, "match_override") {
        let mut stmt = db
            .prepare(
                "SELECT o.lib,o.asset,a.source,a.raw FROM match_override o JOIN asset a ON a.id=o.asset",
            )
            .map_err(|_| SyncError::internal("匹配覆盖映射读取失败"))?;
        let rows = stmt
            .query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, String>(2)?, r.get::<_, String>(3)?)))
            .map_err(|_| SyncError::internal("匹配覆盖映射读取失败"))?;
        for (lib, asset, source, raw) in rows.flatten() {
            if let Some(lib_uid) = libs_by_id.get(&lib) {
                overrides.insert(override_uid(lib_uid, &source, &raw), (lib, asset));
            }
        }
    }
    let mut metas = BTreeMap::new();
    if has_table(db, "catalog_meta") {
        let mut stmt = db
            .prepare(
                "SELECT c.lib,c.asset,a.source,a.raw FROM catalog_meta c JOIN asset a ON a.id=c.asset",
            )
            .map_err(|_| SyncError::internal("刮削元数据映射读取失败"))?;
        let rows = stmt
            .query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, String>(2)?, r.get::<_, String>(3)?)))
            .map_err(|_| SyncError::internal("刮削元数据映射读取失败"))?;
        for (lib, asset, source, raw) in rows.flatten() {
            if let Some(lib_uid) = libs_by_id.get(&lib) {
                metas.insert(meta_uid(lib_uid, &source, &raw), (lib, asset));
            }
        }
    }
    let mut members = BTreeMap::new();
    if has_table(db, "member") {
        let mut stmt = db
            .prepare(
                "SELECT l.id,a.source,a.raw,rs.source,rs.raw,m.root,m.asset
                 FROM member m JOIN root r ON m.root=r.id JOIN library l ON l.id=r.lib
                 JOIN asset a ON a.id=m.asset JOIN root rs ON rs.id=m.root",
            )
            .map_err(|_| SyncError::internal("成员映射读取失败"))?;
        let rows = stmt
            .query_map([], |r| {
                Ok((
                    r.get::<_, i64>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?, r.get::<_, String>(4)?,
                    r.get::<_, i64>(5)?, r.get::<_, i64>(6)?,
                ))
            })
            .map_err(|_| SyncError::internal("成员映射读取失败"))?;
        for (lib, source, raw, root_source, root_raw, root_id, asset_id) in rows.flatten() {
            if let Some(lib_uid) = libs_by_id.get(&lib) {
                members.insert(
                    member_uid(lib_uid, &source, &raw, &root_source, &root_raw),
                    (root_id, asset_id),
                );
            }
        }
    }
    Ok(LocalIndex {
        libs_by_uid,
        libs_by_id,
        roots,
        shortcuts,
        overrides,
        metas,
        members,
    })
}

/// 应用同步后的 `map` 分区（含墓碑），返回实际修改的实体数量。
fn data_of<'a>(obj: &'a Map<String, Value>) -> Option<&'a Map<String, Value>> {
    obj.get("data").and_then(Value::as_object)
}

fn uid_of<'a>(obj: &'a Map<String, Value>) -> Option<&'a str> {
    obj.get("id").and_then(Value::as_str)?.split_once(':').map(|(_, uid)| uid)
}

pub fn apply_section_value(data_dir: &Path, section: &Value) -> Result<usize, SyncError> {
    apply_section_value_for_device(data_dir, section, None)
}

pub fn apply_section_value_for_device(
    data_dir: &Path,
    section: &Value,
    local_device_id: Option<&str>,
) -> Result<usize, SyncError> {
    if section.get("kind").and_then(Value::as_str).is_some_and(|kind| kind != "map") {
        return Err(SyncError::invalid_argument("不支持的网盘媒体库同步分区格式"));
    }
    let items = section.get("items").and_then(Value::as_array).map(Vec::len).unwrap_or(0);
    if items == 0 {
        return Ok(0);
    }
    let path = db_path(data_dir);
    if !path.is_file() {
        crate::catalog::ensure_sync_database(data_dir)
            .map_err(|_| SyncError::internal("无法初始化网盘媒体库"))?;
    }
    let mut db = Connection::open(&path).map_err(|_| SyncError::internal("无法打开网盘媒体库"))?;
    db.busy_timeout(Duration::from_secs(5))
        .map_err(|_| SyncError::internal("无法打开网盘媒体库"))?;
    if !table_exists(&db) {
        drop(db);
        crate::catalog::ensure_sync_database(data_dir)
            .map_err(|_| SyncError::internal("无法初始化网盘媒体库"))?;
        db = Connection::open(&path).map_err(|_| SyncError::internal("无法打开网盘媒体库"))?;
        db.busy_timeout(Duration::from_secs(5))
            .map_err(|_| SyncError::internal("无法打开网盘媒体库"))?;
    }
    let _ = db.execute_batch("PRAGMA foreign_keys=ON;");
    ensure_uid_table(&db)?;
    let tx = db.transaction().map_err(|_| SyncError::internal("无法开启媒体库事务"))?;
    let mut index = build_local_index(&tx)?;
    let mut changed = 0usize;

    let mut deleted: BTreeMap<&str, Vec<&Map<String, Value>>> = BTreeMap::new();
    let mut live: BTreeMap<&str, Vec<&Map<String, Value>>> = BTreeMap::new();
    for item in section.get("items").and_then(Value::as_array).into_iter().flatten() {
        let Some(obj) = item.as_object() else { continue };
        let Some(id) = obj.get("id").and_then(Value::as_str) else { continue };
        if let Some(local_id) = local_device_id {
            let rev_device = obj
                .get("rev")
                .and_then(Value::as_object)
                .and_then(|rev| rev.get("d"))
                .and_then(Value::as_str)
                .unwrap_or("");
            if !local_id.is_empty() && rev_device == local_id {
                // 本机导出产生的条目在本地数据库里已经是源状态；重新套用便携
                // details 会抹掉本地图片路径等原始字段，直接跳过。
                continue;
            }
        }
        let Some((kind, _)) = id.split_once(':') else { continue };
        let kind = kind;
        if obj.get("deleted").and_then(Value::as_bool).unwrap_or(false) {
            deleted.entry(kind).or_default().push(obj);
        } else if obj.get("data").and_then(Value::as_object).is_some() {
            live.entry(kind).or_default().push(obj);
        }
    }
    // 1) 墓碑：用户显式删除与派生索引缺失都按最新合并结果落地。
    let member_table = has_table(&tx, "member");
    for obj in deleted.get("lib").into_iter().flatten() {
        let Some(uid) = uid_of(obj) else { continue };
        let Some(local_id) = index.libs_by_uid.get(uid).copied() else { continue };
        if member_table {
            tx.execute(
                "DELETE FROM member WHERE root IN (SELECT id FROM root WHERE lib=?)",
                [local_id],
            )
            .map_err(|_| SyncError::internal("删除成员失败"))?;
        }
        tx.execute("DELETE FROM root WHERE lib=?", [local_id])
            .map_err(|_| SyncError::internal("删除根目录失败"))?;
        tx.execute("DELETE FROM catalog_meta WHERE lib=?", [local_id])
            .map_err(|_| SyncError::internal("删除刮削元数据失败"))?;
        tx.execute("DELETE FROM match_override WHERE lib=?", [local_id])
            .map_err(|_| SyncError::internal("删除手工匹配失败"))?;
        tx.execute("DELETE FROM scrape_policy WHERE lib=?", [local_id])
            .map_err(|_| SyncError::internal("删除刮削策略失败"))?;
        tx.execute("DELETE FROM library WHERE id=?", [local_id])
            .map_err(|_| SyncError::internal("删除媒体库失败"))?;
        tx.execute(
            "DELETE FROM _sync_catalog_uid WHERE kind='library' AND uid=?",
            [uid],
        )
        .map_err(|_| SyncError::internal("清理媒体库映射失败"))?;
        index.libs_by_uid.remove(uid);
        index.libs_by_id.remove(&local_id);
        changed += 1;
    }
    for obj in deleted.get("root").into_iter().flatten() {
        let Some(uid) = uid_of(obj) else { continue };
        let Some(root_id) = index.roots.remove(uid) else { continue };
        if member_table {
            tx.execute("DELETE FROM member WHERE root=?", [root_id])
                .map_err(|_| SyncError::internal("删除根目录成员失败"))?;
        }
        tx.execute("DELETE FROM root WHERE id=?", [root_id])
            .map_err(|_| SyncError::internal("删除根目录失败"))?;
        changed += 1;
    }
    for obj in deleted.get("shortcut").into_iter().flatten() {
        let Some(uid) = uid_of(obj) else { continue };
        if let Some(id) = index.shortcuts.remove(uid) {
            tx.execute("DELETE FROM shortcut WHERE id=?", [id])
                .map_err(|_| SyncError::internal("删除快捷入口失败"))?;
            changed += 1;
        }
    }
    for obj in deleted.get("override").into_iter().flatten() {
        let Some(uid) = uid_of(obj) else { continue };
        if let Some((lib, asset)) = index.overrides.remove(uid) {
            tx.execute(
                "DELETE FROM match_override WHERE lib=? AND asset=?",
                params![lib, asset],
            )
            .map_err(|_| SyncError::internal("删除手工匹配失败"))?;
            changed += 1;
        }
    }
    for obj in deleted.get("meta").into_iter().flatten() {
        let Some(uid) = uid_of(obj) else { continue };
        if let Some((lib, asset)) = index.metas.remove(uid) {
            tx.execute(
                "DELETE FROM catalog_meta WHERE lib=? AND asset=?",
                params![lib, asset],
            )
            .map_err(|_| SyncError::internal("删除刮削元数据失败"))?;
            changed += 1;
        }
    }
    for obj in deleted.get("member").into_iter().flatten() {
        let Some(uid) = uid_of(obj) else { continue };
        if let Some((root, asset)) = index.members.remove(uid) {
            tx.execute(
                "DELETE FROM member WHERE root=? AND asset=?",
                params![root, asset],
            )
            .map_err(|_| SyncError::internal("删除成员失败"))?;
            changed += 1;
        }
    }

    // 2) 媒体库（权威用户数据）：创建/更新名称、模式、在线刮削、规则与策略。
    for obj in live.get("lib").into_iter().flatten() {
        let Some(data) = data_of(obj) else { continue };
        let Some(uid) = data.get("lib").and_then(Value::as_str) else { continue };
        let name = data.get("name").and_then(Value::as_str).unwrap_or("我的媒体库");
        let mode = data.get("mode").and_then(Value::as_str).unwrap_or("flat");
        let online = data.get("online").and_then(Value::as_bool).unwrap_or(true);
        let rules = data.get("rules").and_then(Value::as_str).unwrap_or("[]");
        let policy = data.get("policy").and_then(Value::as_str);
        let local_id = if let Some(id) = index.libs_by_uid.get(uid).copied() {
            let old: (String, String, bool, String) = tx.query_row(
                "SELECT name,mode,online,rules FROM library WHERE id=?",
                [id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            ).map_err(|_| SyncError::internal("媒体库读取失败"))?;
            if old.0 != name || old.1 != mode || old.2 != online || old.3 != rules {
                tx.execute(
                    "UPDATE library SET name=?,mode=?,online=?,rules=?,revision=revision+1 WHERE id=?",
                    params![name, mode, online, rules, id],
                ).map_err(|_| SyncError::internal("媒体库更新失败"))?;
                changed += 1;
            }
            id
        } else {
            tx.execute(
                "INSERT INTO library(name,mode,online,rules) VALUES(?,?,?,?)",
                params![name, mode, online, rules],
            ).map_err(|_| SyncError::internal("媒体库创建失败"))?;
            let id = tx.last_insert_rowid();
            tx.execute(
                "INSERT OR REPLACE INTO _sync_catalog_uid(kind,local_id,uid) VALUES('library',?,?)",
                params![id, uid],
            ).map_err(|_| SyncError::internal("媒体库同步映射写入失败"))?;
            index.libs_by_uid.insert(uid.to_owned(), id);
            index.libs_by_id.insert(id, uid.to_owned());
            changed += 1;
            id
        };
        let old_policy: Option<String> = tx
            .query_row("SELECT prefs FROM scrape_policy WHERE lib=?", [local_id], |r| r.get(0))
            .optional()
            .map_err(|_| SyncError::internal("刮削策略读取失败"))?;
        match policy {
            Some(policy) if old_policy.as_deref() != Some(policy) => {
                tx.execute(
                    "INSERT INTO scrape_policy(lib,prefs) VALUES(?,?) ON CONFLICT(lib) DO UPDATE SET prefs=excluded.prefs",
                    params![local_id, policy],
                ).map_err(|_| SyncError::internal("刮削策略更新失败"))?;
                changed += 1;
            }
            None if old_policy.is_some() => {
                tx.execute("DELETE FROM scrape_policy WHERE lib=?", [local_id])
                    .map_err(|_| SyncError::internal("刮削策略删除失败"))?;
                changed += 1;
            }
            _ => {}
        }
    }

    // 3) 根目录。
    for obj in live.get("root").into_iter().flatten() {
        let Some(data) = data_of(obj) else { continue };
        let Some(lib_uid_value) = data.get("lib").and_then(Value::as_str) else { continue };
        let Some(local_id) = index.libs_by_uid.get(lib_uid_value).copied() else { continue };
        let Some(source) = data.get("source").and_then(Value::as_str) else { continue };
        let Some(raw) = data.get("raw").and_then(Value::as_str) else { continue };
        let node = data.get("node").and_then(Value::as_str).unwrap_or("{}");
        let exists: Option<i64> = tx.query_row(
            "SELECT id FROM root WHERE lib=? AND source=? AND raw=?",
            params![local_id, source, raw], |r| r.get(0),
        ).optional().map_err(|_| SyncError::internal("根目录读取失败"))?;
        if let Some(root_id) = exists {
            let old: String = tx.query_row("SELECT node FROM root WHERE id=?", [root_id], |r| r.get(0))
                .map_err(|_| SyncError::internal("根目录读取失败"))?;
            if old != node {
                tx.execute("UPDATE root SET node=? WHERE id=?", params![node, root_id])
                    .map_err(|_| SyncError::internal("根目录更新失败"))?;
                changed += 1;
            }
        } else {
            tx.execute(
                "INSERT INTO root(lib,source,raw,node) VALUES(?,?,?,?)",
                params![local_id, source, raw, node],
            ).map_err(|_| SyncError::internal("根目录创建失败"))?;
            changed += 1;
        }
    }

    // 4) 快捷入口。
    for obj in live.get("shortcut").into_iter().flatten() {
        let Some(data) = data_of(obj) else { continue };
        let Some(source) = data.get("source").and_then(Value::as_str) else { continue };
        let Some(raw) = data.get("raw").and_then(Value::as_str) else { continue };
        let name = data.get("name").and_then(Value::as_str).unwrap_or("");
        let node = data.get("node").and_then(Value::as_str).unwrap_or("{}");
        let rank = data.get("rank").and_then(Value::as_i64).unwrap_or(0);
        let hidden = data.get("hidden").and_then(Value::as_bool).unwrap_or(false);
        let old: Option<(String, i64, bool)> = tx
            .query_row(
                "SELECT name,rank,hidden FROM shortcut WHERE source=? AND raw=?",
                params![source, raw], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional().map_err(|_| SyncError::internal("快捷入口读取失败"))?;
        if old.as_ref() != Some(&(name.to_owned(), rank, hidden)) {
            tx.execute(
                "INSERT INTO shortcut(source,raw,node,name,rank,hidden) VALUES(?,?,?,?,?,?)
                 ON CONFLICT(source,raw) DO UPDATE SET
                   node=excluded.node,name=excluded.name,rank=excluded.rank,hidden=excluded.hidden",
                params![source, raw, node, name, rank, hidden],
            ).map_err(|_| SyncError::internal("快捷入口更新失败"))?;
            changed += 1;
        }
    }

    // 5) 扫描成员（派生索引）。先于元数据/匹配，新设备也能补齐 asset 行。
    for obj in if member_table { live.get("member").into_iter().flatten().collect::<Vec<_>>() } else { Vec::new() } {
        let Some(data) = data_of(obj) else { continue };
        let Some(lib_uid_value) = data.get("lib").and_then(Value::as_str) else { continue };
        let Some(local_id) = index.libs_by_uid.get(lib_uid_value).copied() else { continue };
        let Some(source) = data.get("source").and_then(Value::as_str) else { continue };
        let Some(raw) = data.get("raw").and_then(Value::as_str) else { continue };
        let Some(root_source) = data.get("rootSource").and_then(Value::as_str) else { continue };
        let Some(root_raw) = data.get("rootRaw").and_then(Value::as_str) else { continue };
        let Some(root_id) = tx
            .query_row(
                "SELECT id FROM root WHERE lib=? AND source=? AND raw=?",
                params![local_id, root_source, root_raw], |r| r.get::<_, i64>(0),
            )
            .optional().map_err(|_| SyncError::internal("根目录读取失败"))?
        else { continue; };
        let asset_id = match tx
            .query_row(
                "SELECT id FROM asset WHERE source=? AND raw=?",
                params![source, raw], |r| r.get::<_, i64>(0),
            )
            .optional().map_err(|_| SyncError::internal("资产读取失败"))?
        {
            Some(id) => id,
            None => {
                let node = data.get("assetNode").and_then(Value::as_str).unwrap_or("{}");
                tx.execute("INSERT INTO asset(source,raw,node) VALUES(?,?,?)", params![source, raw, node])
                    .map_err(|_| SyncError::internal("资产创建失败"))?;
                tx.last_insert_rowid()
            }
        };
        let title = data.get("title").and_then(Value::as_str).unwrap_or("");
        let kind = data.get("kind").and_then(Value::as_str).unwrap_or("movie");
        let season = data.get("season").and_then(Value::as_i64);
        let episode = data.get("episode").and_then(Value::as_i64);
        let series = data.get("series").and_then(Value::as_str);
        let parent = data.get("parent").and_then(Value::as_str).unwrap_or("{}");
        let details = object_store::clean_details(
            data_dir,
            data.get("details").and_then(Value::as_str).unwrap_or("{}"),
        );
        let added = data.get("added").and_then(Value::as_i64).unwrap_or(0);
        let online = data.get("online").and_then(Value::as_bool).unwrap_or(true);
        let old: Option<(String, String, Option<i64>, Option<i64>, Option<String>, String, String, bool, i64)> = tx
            .query_row(
                "SELECT title,kind,season,episode,series,parent,details,online,added FROM member WHERE root=? AND asset=?",
                params![root_id, asset_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?, r.get(8)?)),
            )
            .optional().map_err(|_| SyncError::internal("成员读取失败"))?;
        let next = (
            title.to_owned(),
            kind.to_owned(),
            season,
            episode,
            series.map(str::to_owned),
            parent.to_owned(),
            details.clone(),
            online,
            added,
        );
        if old.as_ref() != Some(&next) {
            tx.execute(
                "INSERT INTO member(root,asset,title,kind,season,episode,series,parent,poster,details,added,seen,missing,online)
                 VALUES(?,?,?,?,?,?,?,?,'',?,?,?,0,?)
                 ON CONFLICT(root,asset) DO UPDATE SET title=excluded.title,kind=excluded.kind,
                   season=excluded.season,episode=excluded.episode,series=excluded.series,
                   parent=excluded.parent,details=excluded.details,added=excluded.added,online=excluded.online,missing=0",
                params![root_id, asset_id, title, kind, season, episode, series, parent,
                    details, added, added, online],
            ).map_err(|_| SyncError::internal("成员合并失败"))?;
            changed += 1;
        }
    }

    // 6) 手工匹配覆盖：远端修订号更新才覆盖。
    for obj in live.get("override").into_iter().flatten() {
        let Some(data) = data_of(obj) else { continue };
        let Some(lib_uid_value) = data.get("lib").and_then(Value::as_str) else { continue };
        let Some(local_id) = index.libs_by_uid.get(lib_uid_value).copied() else { continue };
        let Some(source) = data.get("source").and_then(Value::as_str) else { continue };
        let Some(raw) = data.get("raw").and_then(Value::as_str) else { continue };
        let Some(asset_id) = tx
            .query_row(
                "SELECT id FROM asset WHERE source=? AND raw=?",
                params![source, raw], |r| r.get::<_, i64>(0),
            )
            .optional().map_err(|_| SyncError::internal("资产读取失败"))?
        else { continue; };
        let remote_rev = data.get("revision").and_then(Value::as_i64).unwrap_or(0);
        let local_rev: Option<i64> = tx
            .query_row(
                "SELECT revision FROM match_override WHERE lib=? AND asset=?",
                params![local_id, asset_id], |r| r.get(0),
            )
            .optional().map_err(|_| SyncError::internal("匹配读取失败"))?;
        if local_rev.is_none_or(|v| remote_rev >= v) {
            let old: Option<(Option<String>, Option<String>, Option<i64>, i64)> = tx
                .query_row(
                    "SELECT title,kind,tmdb,revision FROM match_override WHERE lib=? AND asset=?",
                    params![local_id, asset_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                )
                .optional().map_err(|_| SyncError::internal("匹配读取失败"))?;
            let next = (
                data.get("title").and_then(Value::as_str).map(str::to_owned),
                data.get("kind").and_then(Value::as_str).map(str::to_owned),
                data.get("tmdb").and_then(Value::as_i64),
                remote_rev,
            );
            if old.as_ref() != Some(&next) {
                tx.execute(
                    "INSERT INTO match_override(lib,asset,revision,title,kind,tmdb) VALUES(?,?,?,?,?,?)
                     ON CONFLICT(lib,asset) DO UPDATE SET
                       revision=excluded.revision,title=excluded.title,kind=excluded.kind,tmdb=excluded.tmdb",
                    params![local_id, asset_id, remote_rev, next.0, next.1, next.2],
                ).map_err(|_| SyncError::internal("匹配更新失败"))?;
                changed += 1;
            }
        }
    }

    // 7) 刮削元数据（含可移植图片对象引用）。
    for obj in live.get("meta").into_iter().flatten() {
        let Some(data) = data_of(obj) else { continue };
        let Some(lib_uid_value) = data.get("lib").and_then(Value::as_str) else { continue };
        let Some(local_id) = index.libs_by_uid.get(lib_uid_value).copied() else { continue };
        let Some(source) = data.get("source").and_then(Value::as_str) else { continue };
        let Some(raw) = data.get("raw").and_then(Value::as_str) else { continue };
        let Some(asset_id) = tx
            .query_row(
                "SELECT id FROM asset WHERE source=? AND raw=?",
                params![source, raw], |r| r.get::<_, i64>(0),
            )
            .optional().map_err(|_| SyncError::internal("资产读取失败"))?
        else { continue; };
        let details = object_store::clean_details(
            data_dir,
            data.get("details").and_then(Value::as_str).unwrap_or("{}"),
        );
        let locked = data.get("posterLocked").and_then(Value::as_bool).unwrap_or(false);
        let old: Option<(String, bool)> = tx
            .query_row(
                "SELECT details,poster_locked FROM catalog_meta WHERE lib=? AND asset=?",
                params![local_id, asset_id], |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional().map_err(|_| SyncError::internal("刮削元数据读取失败"))?;
        if let Some((old_details, old_locked)) = old {
            // 本机锁定的是海报列；仍要接收远端标题 / 简介 / 背景图等元数据。
            // 只有双方都锁定时保留本机 poster/posterObject；远端显式解锁则按远端更新。
            let preserve_poster = old_locked && locked;
            let next_details = if preserve_poster {
                merge_locked_meta_details(&old_details, &details)
            } else {
                details.clone()
            };
            if old_details != next_details || old_locked != locked {
                let has_poster_object = serde_json::from_str::<Value>(&next_details)
                    .ok()
                    .is_some_and(|value| {
                        value
                            .get("posterObject")
                            .and_then(|object| object.get("objectId"))
                            .and_then(Value::as_str)
                            .is_some_and(|id| !id.is_empty())
                    });
                if !preserve_poster && has_poster_object {
                    tx.execute(
                        "UPDATE catalog_meta SET details=?,poster_locked=?,poster='' WHERE lib=? AND asset=?",
                        params![next_details, locked, local_id, asset_id],
                    ).map_err(|_| SyncError::internal("刮削元数据更新失败"))?;
                } else {
                    tx.execute(
                        "UPDATE catalog_meta SET details=?,poster_locked=? WHERE lib=? AND asset=?",
                        params![next_details, locked, local_id, asset_id],
                    ).map_err(|_| SyncError::internal("刮削元数据更新失败"))?;
                }
                changed += 1;
            }
        } else {
            tx.execute(
                "INSERT INTO catalog_meta(lib,asset,details,poster_locked) VALUES(?,?,?,?)",
                params![local_id, asset_id, details, locked],
            ).map_err(|_| SyncError::internal("刮削元数据创建失败"))?;
            changed += 1;
        }
    }

    // 8) 账号绑定（仅账号指纹，可防跨账号误用旧目录）。只在本地没有绑定时写入；
    // 已有绑定不覆盖，账号被编辑成另一个账号后旧索引会继续隐藏。
    if has_table(&tx, "catalog_account") {
        for obj in live.get("account").into_iter().flatten() {
            let Some(data) = data_of(obj) else { continue };
            let Some(source) = data.get("source").and_then(Value::as_str) else { continue };
            let Some(owner) = data.get("owner").and_then(Value::as_str) else { continue };
            let exists: bool = tx
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM catalog_account WHERE source=?)",
                    [source],
                    |r| r.get(0),
                )
                .map_err(|_| SyncError::internal("媒体库账号映射读取失败"))?;
            if !exists {
                tx.execute(
                    "INSERT OR IGNORE INTO catalog_account(source,owner) VALUES(?,?)",
                    params![source, owner],
                )
                .map_err(|_| SyncError::internal("媒体库账号映射写入失败"))?;
                changed += 1;
            }
        }
    }

    tx.commit().map_err(|_| SyncError::internal("媒体库同步提交失败"))?;
    Ok(changed)
}

/// 本地海报锁定时，远端仍可更新其余刮削元数据；保留本机的 poster / posterObject。
fn merge_locked_meta_details(old_details: &str, remote_details: &str) -> String {
    let old = serde_json::from_str::<Value>(old_details).ok();
    let mut next = serde_json::from_str::<Value>(remote_details).unwrap_or_else(|_| json!({}));
    if let Some(object) = next.as_object_mut() {
        for key in ["poster", "posterObject"] {
            object.remove(key);
            if let Some(value) = old.as_ref().and_then(|old| old.get(key)) {
                object.insert(key.to_owned(), value.clone());
            }
        }
    }
    serde_json::to_string(&next).unwrap_or_else(|_| remote_details.to_owned())
}

/// 旧版远端快照没有带账号绑定项时，用本机 sync 上报的网盘凭据补齐缺失绑定。
/// owner 由核心从凭据提取的指纹计算，不写原始 Cookie；已有绑定不覆盖。
pub(crate) fn bind_accounts_from_cloud_auth(
    data_dir: &Path,
    cloud_auth: &Value,
) -> Result<usize, SyncError> {
    let path = db_path(data_dir);
    if !path.is_file() {
        return Ok(0);
    }
    let db = Connection::open(&path).map_err(|_| SyncError::internal("无法打开网盘媒体库"))?;
    db.busy_timeout(Duration::from_secs(5))
        .map_err(|_| SyncError::internal("无法打开网盘媒体库"))?;
    if !table_exists(&db) || !has_table(&db, "catalog_account") {
        return Ok(0);
    }
    let mut changed = 0usize;
    for item in cloud_auth.get("items").and_then(Value::as_array).into_iter().flatten() {
        if item.get("deleted").and_then(Value::as_bool).unwrap_or(false) {
            continue;
        }
        let Some(source) = item.get("id").and_then(Value::as_str) else { continue };
        let Some(data) = item.get("data").and_then(Value::as_object) else { continue };
        let Some(kind) = data.get("kind").and_then(Value::as_str) else { continue };
        let Some(credential) = data.get("credential").and_then(Value::as_str) else { continue };
        let Ok(owner_hash) = crate::cloud::source::catalog_account_for(kind, credential) else {
            continue;
        };
        let owner = format!("{kind}:{owner_hash}");
        let exists: bool = db
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM catalog_account WHERE source=?)",
                [source],
                |r| r.get(0),
            )
            .map_err(|_| SyncError::internal("媒体库账号映射读取失败"))?;
        if !exists {
            db.execute(
                "INSERT OR IGNORE INTO catalog_account(source,owner) VALUES(?,?)",
                params![source, owner],
            )
            .map_err(|_| SyncError::internal("媒体库账号映射写入失败"))?;
            changed += 1;
        }
    }
    Ok(changed)
}

/// 兼容入口：接受 `.to_json()` 后的分区值。
pub fn apply(data_dir: &Path, section: &Value) -> Result<usize, SyncError> {
    apply_section_value(data_dir, section)
}

pub fn apply_section(data_dir: &Path, section: &Section) -> Result<usize, SyncError> {
    apply_section_value(data_dir, &section.to_json())
}

pub fn apply_section_for_device(
    data_dir: &Path,
    section: &Section,
    device_id: &str,
) -> Result<usize, SyncError> {
    apply_section_value_for_device(data_dir, &section.to_json(), Some(device_id))
}

/// 扫描/刮削完成后标记待同步（仅写本地标记，不在这里发网络请求）。
pub fn mark_dirty(data_dir: &Path, reason: &str) {
    let path = data_dir.join("sync").join("catalog-dirty.json");
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let value = json!({
        "reason": reason,
        "atMs": state::now_ms(),
    });
    if let Ok(bytes) = serde_json::to_vec(&value) {
        let _ = state::write_atomic(&path, &bytes);
    }
}

/// 读取当前待同步标记原始字节，供同步开始时留快照。
pub(crate) fn dirty_snapshot(data_dir: &Path) -> Option<Vec<u8>> {
    std::fs::read(data_dir.join("sync").join("catalog-dirty.json")).ok()
}

/// 仅当标记仍是同步开始时看到的那一份才清除，避免吞掉同步期间新写入的 dirty。
pub(crate) fn take_dirty_if_same(data_dir: &Path, snapshot: Option<&[u8]>) -> Option<Value> {
    let snapshot = snapshot?;
    let path = data_dir.join("sync").join("catalog-dirty.json");
    let bytes = std::fs::read(&path).ok()?;
    if bytes != snapshot {
        return None;
    }
    let _ = std::fs::remove_file(&path);
    serde_json::from_slice(&bytes).ok()
}

/// 取出并清除待同步标记。
pub fn take_dirty(data_dir: &Path) -> Option<Value> {
    let path = data_dir.join("sync").join("catalog-dirty.json");
    let bytes = std::fs::read(&path).ok()?;
    let _ = std::fs::remove_file(&path);
    serde_json::from_slice(&bytes).ok()
}

/// 换口令轮换命名空间后，更新本地媒体库中的图片对象引用。
pub fn remap_object_refs(
    data_dir: &Path,
    mapping: &BTreeMap<String, String>,
) -> Result<(), SyncError> {
    if mapping.is_empty() {
        return Ok(());
    }
    let path = db_path(data_dir);
    if !path.is_file() {
        return Ok(());
    }
    let mut db = Connection::open(&path).map_err(|_| SyncError::internal("无法打开网盘媒体库"))?;
    db.busy_timeout(Duration::from_secs(5))
        .map_err(|_| SyncError::internal("无法打开网盘媒体库"))?;
    if !table_exists(&db) {
        return Ok(());
    }
    let tx = db.transaction().map_err(|_| SyncError::internal("无法开启媒体库事务"))?;
    for table in ["catalog_meta", "member"] {
        if !has_table(&tx, table) {
            continue;
        }
        let mut rows = Vec::new();
        {
            let mut stmt = tx
                .prepare(&format!("SELECT rowid,details FROM {table}"))
                .map_err(|_| SyncError::internal("媒体库对象引用读取失败"))?;
            let mapped = stmt
                .query_map([], |row| Ok((row.get::<_, i64>(0)?, row.get::<_, String>(1)?)))
                .map_err(|_| SyncError::internal("媒体库对象引用读取失败"))?;
            for row in mapped {
                rows.push(row.map_err(|_| SyncError::internal("媒体库对象引用读取失败"))?);
            }
        }
        for (rowid, text) in rows {
            let Ok(mut value) = serde_json::from_str::<Value>(&text) else { continue };
            let before = value.clone();
            object_store::replace_object_ids_value(&mut value, mapping);
            if value == before {
                continue;
            }
            let next = serde_json::to_string(&value)
                .map_err(|_| SyncError::internal("媒体库对象引用序列化失败"))?;
            tx.execute(
                &format!("UPDATE {table} SET details=? WHERE rowid=?"),
                params![next, rowid],
            )
            .map_err(|_| SyncError::internal("媒体库对象引用更新失败"))?;
        }
    }
    tx.commit().map_err(|_| SyncError::internal("媒体库对象引用提交失败"))?;
    Ok(())
}

/// 当前被 catalog 元数据引用的图片对象 ID（供维护任务清理孤儿对象）。
/// 读取失败必须返回错误，不能当作“无引用”去删除远端对象。
pub fn referenced_object_ids(data_dir: &Path) -> Result<Vec<String>, SyncError> {
    let mut ids = Vec::new();
    let path = db_path(data_dir);
    if !path.is_file() {
        return Ok(ids);
    }
    let db = Connection::open(&path).map_err(|_| SyncError::internal("无法读取网盘媒体库"))?;
    db.busy_timeout(Duration::from_secs(5))
        .map_err(|_| SyncError::internal("无法读取网盘媒体库"))?;
    if !has_table(&db, "catalog_meta") {
        return Ok(ids);
    }
    let mut collect = |text: &str| {
        let Ok(value) = serde_json::from_str::<Value>(text) else { return };
        fn walk(value: &Value, ids: &mut Vec<String>) {
            match value {
                Value::Object(map) => {
                    for (key, child) in map {
                        if key.ends_with("Object") {
                            if let Some(id) = child.get("objectId").and_then(Value::as_str) {
                                if id.len() == 64 && crate::sync::package::is_sha256_hex(id) {
                                    ids.push(id.to_owned());
                                }
                            }
                        }
                        walk(child, ids);
                    }
                }
                Value::Array(items) => items.iter().for_each(|item| walk(item, ids)),
                _ => {}
            }
        }
        walk(&value, &mut ids);
    };
    {
        let mut stmt = db
            .prepare("SELECT details FROM catalog_meta")
            .map_err(|_| SyncError::internal("网盘媒体库引用读取失败"))?;
        let rows = stmt
            .query_map([], |r| r.get::<_, String>(0))
            .map_err(|_| SyncError::internal("网盘媒体库引用读取失败"))?;
        for details in rows {
            collect(&details.map_err(|_| SyncError::internal("网盘媒体库引用读取失败"))?);
        }
    }
    if has_table(&db, "member") {
        let mut stmt = db
            .prepare("SELECT details FROM member")
            .map_err(|_| SyncError::internal("网盘媒体库引用读取失败"))?;
        let rows = stmt
            .query_map([], |r| r.get::<_, String>(0))
            .map_err(|_| SyncError::internal("网盘媒体库引用读取失败"))?;
        for details in rows {
            collect(&details.map_err(|_| SyncError::internal("网盘媒体库引用读取失败"))?);
        }
    }
    ids.sort();
    ids.dedup();
    Ok(ids)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rusqlite::Connection;

    fn schema(dir: &Path) -> Connection {
        std::fs::create_dir_all(dir).unwrap();
        let db = Connection::open(db_path(dir)).unwrap();
        db.execute_batch(
            "CREATE TABLE shortcut(id INTEGER PRIMARY KEY, source TEXT NOT NULL, raw TEXT NOT NULL,
               node TEXT NOT NULL, name TEXT NOT NULL, rank INTEGER NOT NULL, hidden INTEGER DEFAULT 0,
               UNIQUE(source,raw));
             CREATE TABLE library(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL,
               mode TEXT NOT NULL, online INTEGER NOT NULL, revision INTEGER NOT NULL DEFAULT 1,
               rules TEXT NOT NULL);
             CREATE TABLE root(id INTEGER PRIMARY KEY, lib INTEGER NOT NULL, source TEXT NOT NULL,
               raw TEXT NOT NULL, node TEXT NOT NULL, UNIQUE(lib,source,raw));
             CREATE TABLE asset(id INTEGER PRIMARY KEY, source TEXT NOT NULL, raw TEXT NOT NULL,
               node TEXT NOT NULL, UNIQUE(source,raw));
             CREATE TABLE match_override(lib INTEGER NOT NULL, asset INTEGER NOT NULL,
               revision INTEGER NOT NULL, title TEXT, kind TEXT, tmdb INTEGER,
               PRIMARY KEY(lib,asset));
             CREATE TABLE scrape_policy(lib INTEGER PRIMARY KEY, prefs TEXT NOT NULL);
             CREATE TABLE catalog_meta(lib INTEGER NOT NULL, asset INTEGER NOT NULL,
               details TEXT NOT NULL DEFAULT '{}', poster TEXT NOT NULL DEFAULT '',
               poster_locked INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'pending',
               message TEXT NOT NULL DEFAULT '', PRIMARY KEY(lib,asset));
             CREATE TABLE member(root INTEGER NOT NULL, asset INTEGER NOT NULL, title TEXT NOT NULL,
               kind TEXT NOT NULL, season INTEGER, episode INTEGER, series TEXT, parent TEXT NOT NULL,
               poster TEXT NOT NULL DEFAULT '', details TEXT NOT NULL DEFAULT '{}',
               added INTEGER NOT NULL, seen INTEGER NOT NULL, missing INTEGER NOT NULL DEFAULT 0,
               online INTEGER NOT NULL, PRIMARY KEY(root,asset));",
        )
        .unwrap();
        db
    }

    fn items(section: &Value) -> BTreeMap<String, Value> {
        section["items"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(|item| {
                Some((
                    item["id"].as_str()?.to_owned(),
                    item["data"].clone(),
                ))
            })
            .collect()
    }

    #[test]
    fn exports_and_merges_portable_catalog_metadata() {
        let a = tempfile::tempdir().unwrap();
        let db = schema(a.path());
        db.execute("INSERT INTO library(name,mode,online,rules) VALUES('电影','flat',1,'[]')", []).unwrap();
        let lib = db.last_insert_rowid();
        db.execute("INSERT INTO root(lib,source,raw,node) VALUES(?,'src','root','{}')", [lib]).unwrap();
        db.execute("INSERT INTO asset(source,raw,node) VALUES('src','file-1','{}')", []).unwrap();
        let asset = db.last_insert_rowid();
        db.execute("INSERT INTO member(root,asset,title,kind,parent,added,seen,missing,online) VALUES(1,?,'矩阵','movie','{}',1,1,0,1)", [asset]).unwrap();
        db.execute("INSERT INTO scrape_policy(lib,prefs) VALUES(?,'{\"auto\":true}')", [lib]).unwrap();
        db.execute("INSERT INTO match_override(lib,asset,revision,title,kind,tmdb) VALUES(?,?,5,'矩阵','movie',603)", [lib, asset]).unwrap();
        db.execute("INSERT INTO catalog_meta(lib,asset,details,poster,poster_locked) VALUES(?,?,?,'/data/cache/poster.jpg',0)",
            params![lib, asset, r#"{"title":"矩阵","poster":"/data/cache/poster.jpg","backdrop":"/data/cache/b.jpg","tmdbId":603}"#]).unwrap();
        db.execute("INSERT INTO shortcut(source,raw,node,name,rank,hidden) VALUES('src','root','{}','收藏',1,0)", []).unwrap();
        drop(db);

        let snapshot = export(a.path()).unwrap().unwrap();
        let map = items(&snapshot);
        assert!(!map.is_empty());
        let span = map.iter().find(|(id, _)| id.starts_with("meta:")).unwrap();
        let meta = span.1;
        let details = meta["details"].as_str().unwrap();
        assert!(details.contains("tmdbId"));
        assert!(!details.contains("/data/cache"));
        let lib_item = map.values().find(|data| data.get("policy").is_some()).unwrap();
        assert_eq!(lib_item["policy"], "{\"auto\":true}");
        let override_item = map.values().find(|data| data.get("tmdb").is_some()).unwrap();
        assert_eq!(override_item["title"], "矩阵");

        let b = tempfile::tempdir().unwrap();
        let target = schema(b.path());
        target.execute("INSERT INTO asset(source,raw,node) VALUES('src','file-1','{}')", []).unwrap();
        drop(target);
        assert!(apply(b.path(), &snapshot).unwrap() >= 5);
        let check = Connection::open(db_path(b.path())).unwrap();
        let name: String = check.query_row("SELECT name FROM library LIMIT 1", [], |r| r.get(0)).unwrap();
        assert_eq!(name, "电影");
        let title: String = check.query_row(
            "SELECT title FROM match_override o JOIN asset a ON a.id=o.asset WHERE a.raw='file-1'",
            [], |r| r.get(0)).unwrap();
        assert_eq!(title, "矩阵");
        let details: String = check.query_row("SELECT details FROM catalog_meta LIMIT 1", [], |r| r.get(0)).unwrap();
        assert!(details.contains("矩阵"));
        let member: String = check.query_row("SELECT title FROM member LIMIT 1", [], |r| r.get(0)).unwrap();
        assert_eq!(member, "矩阵");
        drop(check);
        assert_eq!(apply(b.path(), &snapshot).unwrap(), 0);
    }

    #[test]
    fn export_with_namespace_writes_poster_object_reference_before_upload() {
        let dir = tempfile::tempdir().unwrap();
        let db = schema(dir.path());
        db.execute("INSERT INTO library(name,mode,online,rules) VALUES('电影','flat',1,'[]')", []).unwrap();
        let lib = db.last_insert_rowid();
        db.execute("INSERT INTO root(lib,source,raw,node) VALUES(?,'src','root','{}')", [lib]).unwrap();
        db.execute("INSERT INTO asset(source,raw,node) VALUES('src','file-1','{}')", []).unwrap();
        let asset = db.last_insert_rowid();
        db.execute("INSERT INTO member(root,asset,title,kind,parent,added,seen,missing,online) VALUES(1,?,'矩阵','movie','{}',1,1,0,1)", [asset]).unwrap();
        let poster = dir.path().join("poster.png");
        std::fs::write(
            &poster,
            b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x02\x00\x00\x00\x03\x08\x02\x00\x00\x00",
        ).unwrap();
        db.execute(
            "INSERT INTO catalog_meta(lib,asset,details,poster,poster_locked) VALUES(?,?,?,'',0)",
            params![lib, asset, r#"{"title":"矩阵"}"#],
        ).unwrap();
        db.execute("UPDATE catalog_meta SET poster=? WHERE lib=? AND asset=?", params![
            poster.to_string_lossy().to_string(), lib, asset,
        ]).unwrap();
        drop(db);

        let id = "b".repeat(64);
        let id_for = |_: &[u8]| id.clone();
        let snapshot = export_with(dir.path(), Some(&id_for as &dyn Fn(&[u8]) -> String))
            .unwrap().unwrap();
        let meta = snapshot["items"].as_array().unwrap().iter()
            .find(|item| item["id"].as_str().is_some_and(|id| id.starts_with("meta:")))
            .unwrap();
        let details = meta["data"]["details"].as_str().unwrap();
        assert!(details.contains(&id), "{details}");
        assert!(!details.contains("poster.png"), "{details}");
        assert_eq!(object_store::queue_len(dir.path()), 1);
    }

    #[test]
    fn local_device_items_do_not_rewrite_local_details_and_remote_refs_win() {
        let dir = tempfile::tempdir().unwrap();
        let db = schema(dir.path());
        db.execute("INSERT INTO library(name,mode,online,rules) VALUES('电影','flat',1,'[]')", []).unwrap();
        let lib = db.last_insert_rowid();
        db.execute("INSERT INTO root(lib,source,raw,node) VALUES(?,'src','root','{}')", [lib]).unwrap();
        db.execute("INSERT INTO asset(source,raw,node) VALUES('src','file-1','{}')", []).unwrap();
        let asset = db.last_insert_rowid();
        db.execute("INSERT INTO member(root,asset,title,kind,parent,details,added,seen,missing,online) VALUES(1,?,'矩阵','movie','{}','{\"still\":\"/local/still.jpg\"}',1,1,0,1)", [asset]).unwrap();
        db.execute("INSERT INTO catalog_meta(lib,asset,details,poster,poster_locked) VALUES(?,?,?,'/local/poster.jpg',0)",
            params![lib, asset, r#"{"title":"矩阵","backdrop":"/local/backdrop.jpg"}"#]).unwrap();
        drop(db);

        let snapshot = export(dir.path()).unwrap().unwrap();
        let uid = snapshot["items"].as_array().unwrap().iter()
            .find_map(|item| item["data"]["lib"].as_str().map(str::to_owned))
            .unwrap();
        let mut items = snapshot["items"].as_array().unwrap().clone();
        for item in &mut items {
            item["rev"] = json!({"t": 10, "c": 0, "d": "device-a"});
        }
        let local_section = json!({"kind": "map", "items": items});
        assert_eq!(apply_section_value_for_device(dir.path(), &local_section, Some("device-a")).unwrap(), 0);
        let db = Connection::open(db_path(dir.path())).unwrap();
        let details: String = db.query_row("SELECT details FROM catalog_meta", [], |r| r.get(0)).unwrap();
        let poster: String = db.query_row("SELECT poster FROM catalog_meta", [], |r| r.get(0)).unwrap();
        assert!(details.contains("/local/backdrop.jpg"));
        assert_eq!(poster, "/local/poster.jpg");

        let remote_section = json!({"kind": "map", "items": [
            {"id": format!("meta:{}", meta_uid(&uid, "src", "file-1")),
             "rev": {"t": 20, "c": 0, "d": "device-b"},
             "data": {"lib": uid, "source": "src", "raw": "file-1",
                "details": r#"{"title":"矩阵2","poster":"file:///etc/passwd","backdrop":"../secret.jpg","still":"javascript:alert(1)","posterObject":{"objectId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}"#,
                "posterLocked": false}},
            {"id": format!("member:{}", member_uid(&uid, "src", "file-1", "src", "root")),
             "rev": {"t": 20, "c": 0, "d": "device-b"},
             "data": {"uid": member_uid(&uid, "src", "file-1", "src", "root"), "lib": uid,
                "source": "src", "raw": "file-1", "assetNode": "{}",
                "rootSource": "src", "rootRaw": "root",
                "title": "矩阵", "kind": "episode", "season": 1, "episode": 2,
                "series": null, "parent": "{}", "details": "{}", "added": 1, "online": true}}
        ]});
        assert!(apply_section_value_for_device(dir.path(), &remote_section, Some("device-a")).unwrap() >= 2);
        let details: String = db.query_row("SELECT details FROM catalog_meta", [], |r| r.get(0)).unwrap();
        let poster: String = db.query_row("SELECT poster FROM catalog_meta", [], |r| r.get(0)).unwrap();
        assert!(details.contains("aaaaaaaa"));
        assert!(!details.contains("file:"));
        assert!(!details.contains("secret.jpg"));
        assert!(!details.contains("javascript:"));
        assert!(poster.is_empty());
        let kind: String = db.query_row("SELECT kind FROM member", [], |r| r.get(0)).unwrap();
        assert_eq!(kind, "episode");
    }

    #[test]
    fn deleted_items_propagate_as_tombstones() {
        let a = tempfile::tempdir().unwrap();
        let db = schema(a.path());
        db.execute("INSERT INTO library(name,mode,online,rules) VALUES('电影','flat',1,'[]')", []).unwrap();
        let lib = db.last_insert_rowid();
        db.execute("INSERT INTO root(lib,source,raw,node) VALUES(?,'src','root','{}')", [lib]).unwrap();
        db.execute("INSERT INTO shortcut(source,raw,node,name,rank,hidden) VALUES('src','root','{}','收藏',1,0)", []).unwrap();
        drop(db);
        let section = export(a.path()).unwrap().unwrap();
        let b = tempfile::tempdir().unwrap();
        schema(b.path());
        assert!(apply(b.path(), &section).unwrap() >= 3);
        // 删除本地库和快捷入口后导出不再有这两条；合并引擎据基线生成墓碑。
        let db = Connection::open(db_path(a.path())).unwrap();
        db.execute("DELETE FROM library", []).unwrap();
        db.execute("DELETE FROM shortcut", []).unwrap();
        drop(db);
        let next = export(a.path()).unwrap().unwrap();
        assert!(next["items"].as_array().unwrap().is_empty());
        let previous = items(&section);
        let tombstone_items: Vec<Value> = previous
            .keys()
            .filter(|id| id.starts_with("lib:") || id.starts_with("shortcut:"))
            .map(|id| json!({"id": id, "deleted": true}))
            .collect();
        let tombstone = json!({"kind": "map", "items": tombstone_items});
        assert!(apply(b.path(), &tombstone).unwrap() >= 2);
        let check = Connection::open(db_path(b.path())).unwrap();
        let libs: i64 = check.query_row("SELECT count(*) FROM library", [], |r| r.get(0)).unwrap();
        let shortcuts: i64 = check.query_row("SELECT count(*) FROM shortcut", [], |r| r.get(0)).unwrap();
        assert_eq!((libs, shortcuts), (0, 0));
    }
}
