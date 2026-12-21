use super::*;
use crate::scrape::cache::ScrapeCache;
use crate::scrape::tmdb::{Art, TmdbCache, TmdbClient};
use crate::text::normalize_key;
mod batch;
pub(super) use batch::run;
#[cfg(test)]
pub(super) use batch::run_with_client;

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Mode {
    Automatic,
    Missing,
    Retry,
    Update,
    Posters,
    Force,
}
impl Mode {
    pub(super) fn as_str(self) -> &'static str {
        match self {
            Self::Automatic => "automatic",
            Self::Missing => "missing",
            Self::Retry => "retry",
            Self::Update => "update",
            Self::Posters => "posters",
            Self::Force => "force",
        }
    }
    pub(super) fn parse(q: &Value) -> Res<Self> {
        match q["mode"].as_str() {
            Some("missing") => Ok(Self::Missing),
            Some("retry") => Ok(Self::Retry),
            Some("update") => Ok(Self::Update),
            Some("posters") => Ok(Self::Posters),
            Some("force") => Ok(Self::Force),
            _ => Err("未知刮削方式".into()),
        }
    }
}
fn text<'a>(value: &'a Value, fallback: &'a str) -> &'a str {
    value
        .as_str()
        .map(str::trim)
        .filter(|v| !v.is_empty())
        .unwrap_or(fallback)
}
pub(super) fn positive(v: &Value) -> Option<i64> {
    v.as_i64()
        .or_else(|| v.as_str()?.parse().ok())
        .filter(|n| *n > 0)
}
/// 低读：自动刮削只落身份（目录名里的 `{tmdb-123}`、侧车 NFO、已有匹配），
/// 详情、海报和剧照留到打开详情或手动刮削时再读。缺省即低读。
pub(super) fn low_read(prefs: &Value) -> bool {
    text(&prefs["read"], "low") != "full"
}
#[test]
fn low_read_defaults_to_identity_only() {
    assert!(low_read(&json!({})));
    assert!(low_read(&json!({"read": "low"})));
    assert!(!low_read(&json!({"read": "full"})));
}

#[test]
fn object_ref_counts_as_existing_poster_and_survives_refresh() {
    let object_id = "a".repeat(64);
    let old = json!({
        "posterObject": {"objectId": object_id, "size": 1},
        "backdropObject": {"objectId": object_id, "size": 1},
        "stillObject": {"objectId": object_id, "size": 1}
    });
    assert!(has_poster("", &old));
    assert!(has_poster(&format!("syncobj:{object_id}"), &json!({})));
    let mut fresh = json!({"title": "新的详情"});
    preserve_artwork_refs(&mut fresh, &old, false);
    assert_eq!(fresh["posterObject"]["objectId"], object_id);
    assert_eq!(fresh["backdropObject"]["objectId"], object_id);
    assert_eq!(fresh["stillObject"]["objectId"], object_id);
    let mut replaced = json!({"title": "换海报"});
    preserve_artwork_refs(&mut replaced, &old, true);
    assert!(replaced.get("posterObject").is_none());
    assert!(replaced.get("backdropObject").is_some());
}
fn key(s: &str) -> Res<&str> {
    if s.trim().is_empty() {
        Err("请先在刮削设置中填写 TMDB API Key".into())
    } else {
        Ok(s.trim())
    }
}
pub(super) fn test_connection(q: &Value) -> Res<Value> {
    TmdbClient::new(key(text(&q["key"], ""))?, "zh-CN", text(&q["proxy"], "")).test_connection()?;
    Ok(json!({}))
}
fn policy(db: &Connection, id: i64) -> Res<Option<Value>> {
    let raw: Option<String> = db
        .query_row("SELECT prefs FROM scrape_policy WHERE lib=?", [id], |r| {
            r.get(0)
        })
        .optional()
        .map_err(sql_error)?;
    raw.map(|v| serde_json::from_str(&v).map_err(|_| "媒体库刮削设置损坏".into()))
        .transpose()
}
pub(super) fn effective(db: &Connection, id: i64, global: &Value) -> Res<Value> {
    Ok(policy(db, id)?.unwrap_or_else(|| global.clone()))
}
pub(super) fn preferences(db: &mut Connection, id: i64, req: &Request, q: &Value) -> Res<Value> {
    let tx = db
        .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
        .map_err(sql_error)?;
    let (_, roots, mode, mut online, mut rules) = store::plan(&tx, id)?;
    if q["op"] == "savePreferences" {
        let enabled = q["online"].as_bool().ok_or("请选择是否自动刮削")?;
        if enabled && mode == "home" {
            return Err("家庭视频不启用联网刮削".into());
        }
        if q["inherit"] == true {
            tx.execute("DELETE FROM scrape_policy WHERE lib=?", [id])
                .map_err(sql_error)?;
        } else {
            let prefs = q["prefs"].as_object().ok_or("无效的刮削设置")?;
            let mut safe = json!({});
            for k in [
                "autoNew",
                "autoAdded",
                "read",
                "skipLocked",
                "nfo",
                "localPoster",
                "language",
                "posterLanguage",
                "fallback",
                "last",
                "movieSize",
                "tvSize",
                "backdropSize",
                "stillSize",
            ] {
                if let Some(v) = prefs.get(k) {
                    if !v.is_boolean() && !v.as_str().is_some_and(|s| s.len() <= 32) {
                        return Err("无效的刮削选项".into());
                    }
                    safe[k] = v.clone();
                }
            }
            tx.execute("INSERT INTO scrape_policy(lib,prefs) VALUES(?,?) ON CONFLICT(lib) DO UPDATE SET prefs=excluded.prefs",params![id,safe.to_string()]).map_err(sql_error)?;
        }
        if enabled && !online {
            // 旧版在关掉整库联网时也把根目录写成 false。只解除根的旧标记，不放开子目录隐私规则。
            for rule in &mut rules {
                if roots
                    .iter()
                    .any(|r| rule["node"]["raw"] == r.raw && rule["node"]["source"] == r.source)
                    && rule["private"] != true
                {
                    rule["online"] = json!(true);
                }
            }
        }
        online = enabled;
        tx.execute(
            "UPDATE library SET revision=revision+1,online=?,rules=? WHERE id=?",
            params![online, json!(rules).to_string(), id],
        )
        .map_err(sql_error)?;
    }
    let local = policy(&tx, id)?;
    tx.commit().map_err(sql_error)?;
    Ok(
        json!({"inherit":local.is_none(),"prefs":local.as_ref().unwrap_or(&req.prefs),"online":online,"home":mode=="home"}),
    )
}

#[test]
fn poster_language_order() {
    let mut rows = ["fr", "ja", "en", "zh"].map(|lang| json!({"language":lang}));
    rank_posters(
        &mut rows,
        &json!({"posterLanguage":"zh","fallback":"en"}),
        "ja",
    );
    assert_eq!(
        rows.map(|r| r["language"].clone()),
        ["zh", "en", "ja", "fr"]
    );
}

fn poster_size<'a>(prefs: &'a Value, kind: &str) -> &'a str {
    text(
        &prefs[if kind == "tv" { "tvSize" } else { "movieSize" }],
        "w780",
    )
}
// TMDB 的图片按语言而非地区区分：https://developer.themoviedb.org/docs/image-languages
fn rank_posters(rows: &mut [Value], prefs: &Value, original: &str) {
    let primary = text(&prefs["posterLanguage"], "zh");
    let secondary = text(&prefs["fallback"], "en");
    rows.sort_by_key(|p| {
        let lang = text(&p["language"], "null");
        let matches = |want: &str| match want {
            "original" => lang == original,
            "any" => true,
            _ => want.split('-').next() == Some(lang),
        };
        if matches(primary) {
            0
        } else if matches(secondary) {
            1
        } else if prefs["last"] != "any" && lang == original {
            2
        } else {
            3
        }
    });
}
fn has_object_ref(details: &Value, key: &str) -> bool {
    details
        .get(key)
        .and_then(|value| value.get("objectId"))
        .and_then(Value::as_str)
        .is_some_and(|id| !id.trim().is_empty())
}

/// 判断条目是否已有可用海报：本机文件、远程图片地址或同步对象引用都算。
pub(super) fn has_poster(poster: &str, details: &Value) -> bool {
    let poster = poster.trim();
    (!poster.is_empty() &&
        (Path::new(poster).is_file() ||
            crate::sync::object_store::is_remote_image_url(poster) ||
            poster
                .strip_prefix("syncobj:")
                .is_some_and(crate::sync::object_store::is_valid_object_id)))
        || has_object_ref(details, "posterObject")
}

/// 刷新详情时保留未重新下载的同步图片对象引用，避免把新设备上的海报抹掉。
pub(super) fn preserve_artwork_refs(info: &mut Value, old: &Value, poster_replaced: bool) {
    let Some(object) = info.as_object_mut() else { return };
    if poster_replaced {
        object.remove("posterObject");
    } else if !object.contains_key("posterObject") {
        if let Some(value) = old.get("posterObject") {
            object.insert("posterObject".into(), value.clone());
        }
    }
    let backdrop_new = object
        .get("backdrop")
        .and_then(Value::as_str)
        .is_some_and(|value| !value.trim().is_empty());
    if !backdrop_new && !object.contains_key("backdropObject") {
        if let Some(value) = old.get("backdropObject") {
            object.insert("backdropObject".into(), value.clone());
        } else if let Some(value) = old.get("backdrop") {
            object.insert("backdrop".into(), value.clone());
        }
    }
    let still_new = object
        .get("still")
        .and_then(Value::as_str)
        .is_some_and(|value| !value.trim().is_empty());
    if !still_new && !object.contains_key("stillObject") {
        if let Some(value) = old.get("stillObject") {
            object.insert("stillObject".into(), value.clone());
        } else if let Some(value) = old.get("still") {
            object.insert("still".into(), value.clone());
        }
    }
}

fn art(
    client: &TmdbClient,
    files: &ScrapeCache,
    cache: &TmdbCache,
    prefs: &Value,
    kind: &str,
    id: i64,
    info: &mut Value,
    want_poster: bool,
    want_backdrop: bool,
    fresh: bool,
) -> Res<Option<String>> {
    let mut poster = None;
    if want_poster {
        let mut choices = client.posters_cached(cache, kind, id, fresh)?;
        rank_posters(&mut choices, prefs, text(&info["originalLanguage"], ""));
        if let Some(path) = choices
            .first()
            .and_then(|p| p["path"].as_str())
            .or_else(|| info["posterPath"].as_str())
        {
            let size = poster_size(prefs, kind);
            poster = Some(client.image_cached(
                files,
                cache,
                &Art {
                    kind,
                    id,
                    season: None,
                    episode: None,
                    size,
                },
                path,
                fresh,
            )?);
        }
    }
    if want_backdrop {
        if let Some(path) = info["backdropPath"].as_str() {
            let size = text(&prefs["backdropSize"], "w1280");
            info["backdrop"] = json!(client.image_cached(
                files,
                cache,
                &Art {
                    kind,
                    id,
                    season: None,
                    episode: None,
                    size,
                },
                path,
                fresh,
            )?);
        }
    }
    Ok(poster)
}
fn details(client: &TmdbClient, cache: &TmdbCache, kind: &str, id: i64, fresh: bool) -> Res<Value> {
    let mut d = client.details_cached(cache, kind, id, fresh)?;
    if d["id"] != id || text(&d["title"], "").is_empty() {
        return Err("TMDB 返回的作品与请求不符".into());
    }
    d["tmdbId"] = json!(id);
    d["kind"] = json!(kind);
    Ok(d)
}

// 在网络前取出目标及修订，事务内再次核对；不能让较慢的请求覆盖后一次选择。
fn targets(db: &Connection, lib: i64, asset: i64, whole: bool) -> Res<Vec<(i64, i64)>> {
    let rev = store::match_revision(db, lib, asset)?;
    if !whole {
        return Ok(vec![(asset, rev)]);
    }
    let mut stmt=db.prepare("WITH members AS (
        SELECT m.asset,m.series,coalesce(o.revision,0) rev,
          CASE WHEN o.title IS NOT NULL THEN o.tmdb WHEN m.kind='movie' THEN i.tmdb END tmdb,
          coalesce(o.kind,m.kind) kind FROM member m JOIN root r ON m.root=r.id
          LEFT JOIN movie_identity i ON i.asset=m.asset LEFT JOIN match_override o ON o.lib=r.lib AND o.asset=m.asset
          WHERE r.lib=?1 AND m.missing=0), chosen AS (SELECT * FROM members WHERE asset=?2 LIMIT 1)
        SELECT DISTINCT f.asset,f.rev FROM members f,chosen c WHERE f.asset=c.asset OR
         (f.kind=c.kind AND (f.tmdb=c.tmdb OR (f.tmdb IS NULL AND c.tmdb IS NULL AND f.series=c.series))) ORDER BY f.asset").map_err(sql_error)?;
    let rows = stmt
        .query_map([lib, asset], |r| Ok((r.get(0)?, r.get(1)?)))
        .map_err(sql_error)?
        .collect::<Result<Vec<_>, _>>()
        .map_err(sql_error)?;
    if rows.is_empty() {
        return Err("资源不可用，请刷新后再试".into());
    }
    Ok(rows)
}
struct Edit<'a> {
    kind: &'a str,
    tmdb: i64,
    info: Option<Value>,
    lock_match: bool,
    poster: Option<String>,
    poster_only: bool,
    clear_poster: bool,
}
fn commit_edit(
    db: &mut Connection,
    lib: i64,
    rev: i64,
    items: &[(i64, i64)],
    edit: Edit<'_>,
) -> Res<Value> {
    let tx = db
        .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
        .map_err(sql_error)?;
    scan::verify(&tx, lib, rev)?;
    for &(asset, expected) in items {
        if store::match_revision(&tx, lib, asset)? != expected {
            return Err("匹配已修改，请刷新后重试".into());
        }
        if edit.poster_only {
            tx.execute("INSERT INTO match_override(lib,asset,revision) VALUES(?,?,1) ON CONFLICT(lib,asset) DO UPDATE SET revision=revision+1",[lib,asset]).map_err(sql_error)?;
            tx.execute("INSERT INTO catalog_meta(lib,asset,poster,poster_locked) VALUES(?,?,?,?) ON CONFLICT(lib,asset) DO UPDATE SET poster=coalesce(?5,catalog_meta.poster),poster_locked=excluded.poster_locked",params![lib,asset,edit.poster.as_deref().unwrap_or(""),!edit.clear_poster,edit.poster]).map_err(sql_error)?;
        } else if let Some(info) = edit.info.as_ref() {
            let title = info["title"].as_str().filter(|_| edit.lock_match);
            tx.execute("INSERT INTO match_override(lib,asset,revision,title,kind,tmdb) VALUES(?,?,1,?,?,?) ON CONFLICT(lib,asset) DO UPDATE SET revision=revision+1,title=excluded.title,kind=excluded.kind,tmdb=excluded.tmdb",params![lib,asset,title,title.map(|_|edit.kind),title.map(|_|edit.tmdb)]).map_err(sql_error)?;
            tx.execute("INSERT INTO catalog_meta(lib,asset,details,poster,state) VALUES(?,?,?,?,'ok') ON CONFLICT(lib,asset) DO UPDATE SET details=excluded.details,poster=CASE WHEN poster_locked OR ?5 IS NULL THEN catalog_meta.poster ELSE excluded.poster END,state='ok',message=''",params![lib,asset,info.to_string(),edit.poster.as_deref().unwrap_or(""),edit.poster]).map_err(sql_error)?;
        }
    }
    tx.commit().map_err(sql_error)?;
    Ok(json!({"changed":items.len()}))
}

/// 低读默认下按需补一条作品：只写当前条目的详情与图片，不动匹配、不锁、不推进修订。
fn read_work(
    db: &mut Connection,
    lib: i64,
    asset: i64,
    client: &TmdbClient,
    files: &ScrapeCache,
    cache: &TmdbCache,
    prefs: &Value,
    fresh: bool,
) -> Res<Value> {
    let row = db
        .query_row(
            "SELECT coalesce(o.kind,m.kind),coalesce(o.tmdb,h.tmdb,i.tmdb),c.details,c.poster FROM member m JOIN root r ON r.id=m.root LEFT JOIN movie_identity i ON i.asset=m.asset LEFT JOIN catalog_hint h ON h.root=m.root AND h.asset=m.asset LEFT JOIN match_override o ON o.lib=r.lib AND o.asset=m.asset LEFT JOIN catalog_meta c ON c.lib=r.lib AND c.asset=m.asset WHERE r.lib=? AND m.asset=? AND m.missing=0 LIMIT 1",
            params![lib, asset],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, Option<i64>>(1)?,
                    r.get::<_, Option<String>>(2)?,
                    r.get::<_, Option<String>>(3)?,
                ))
            },
        )
        .optional()
        .map_err(sql_error)?
        .ok_or("资源不可用，请刷新后再试")?;
    let (kind, tmdb, stored, poster) = row;
    let kind = if kind == "tv" { "tv" } else { "movie" };
    let tmdb = tmdb.ok_or("尚未匹配到作品，请先选择 TMDB 条目")?;
    let rev = store::match_revision(db, lib, asset)?;
    let old: Value = stored
        .as_deref()
        .and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or(Value::Null);
    let mut info = details(client, cache, kind, tmdb, fresh)?;
    // 侧车 NFO 和用户的手工纠错优先于 TMDB 的字段。
    for field in ["title", "year", "rating", "overview"] {
        if !old[field].is_null() {
            info[field] = old[field].clone();
        }
    }
    if let Some(object) = info.as_object_mut() {
        object.remove("stub");
    }
    let current = has_poster(poster.as_deref().unwrap_or(""), &old);
    let picked = art(
        client,
        files,
        cache,
        prefs,
        kind,
        tmdb,
        &mut info,
        !current,
        true,
        fresh,
    )?;
    preserve_artwork_refs(&mut info, &old, picked.is_some());
    let tx = db
        .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
        .map_err(sql_error)?;
    if store::match_revision(&tx, lib, asset)? != rev {
        return Err("匹配已修改，请刷新后重试".into());
    }
    let picked = picked.as_deref().unwrap_or("");
    tx.execute("INSERT INTO catalog_meta(lib,asset,details,poster,state) VALUES(?,?,?,?,'ok') ON CONFLICT(lib,asset) DO UPDATE SET details=excluded.details,poster=CASE WHEN poster_locked OR ?5='' THEN catalog_meta.poster ELSE excluded.poster END,state='ok',message=''",params![lib,asset,info.to_string(),picked,picked]).map_err(sql_error)?;
    tx.commit().map_err(sql_error)?;
    Ok(json!({"changed":1,"details":info,"poster":picked}))
}

pub(super) fn interactive(db: &mut Connection, lib: i64, req: &Request, q: &Value) -> Res<Value> {
    let asset = positive(&q["asset"]).ok_or("请选择视频")?;
    let op = text(&q["op"], "");
    let rev = store::plan(db, lib)?.0;
    let items = targets(db, lib, asset, q["wholeGroup"] == true)?;
    let prefs = effective(db, lib, &req.prefs)?;
    let poster_only = op == "applyPoster";
    let unlock = poster_only && q["path"].is_null();
    if poster_only || op == "applyMatch" {
        if !items.contains(&(asset, q["revision"].as_i64().ok_or("请刷新条目")?)) {
            return Err("匹配已修改，请刷新后重试".into());
        }
    }
    if unlock {
        return commit_edit(
            db,
            lib,
            rev,
            &items,
            Edit {
                kind: "",
                tmdb: 0,
                info: None,
                poster: None,
                poster_only: true,
                lock_match: false,
                clear_poster: true,
            },
        );
    }
    let client = TmdbClient::new(
        key(&req.tmdb_key)?,
        text(&prefs["language"], "zh-CN"),
        &req.proxy,
    );
    let fresh = q["refresh"] == true;
    let files = ScrapeCache::open(Path::new(&req.dir));
    let cache = TmdbCache::open(Path::new(&req.dir));
    if op == "readWork" {
        return read_work(db, lib, asset, &client, &files, &cache, &prefs, fresh);
    }
    if op == "preview" {
        let path = text(&q["path"], "");
        return Ok(json!({"path":client.image_cached(&files,&cache,&Art{kind:"preview",id:0,season:None,episode:None,size:"w185"},path,fresh)?}));
    }
    let kind = q["kind"]
        .as_str()
        .filter(|k| matches!(*k, "movie" | "tv"))
        .ok_or("请选择电影或剧集")?;
    if op == "searchTmdb" && q["tmdb"].is_null() {
        let title = text(&q["title"], "");
        if title.is_empty() || title.len() > 1024 {
            return Err("请输入片名或 TMDB ID".into());
        }
        let year = if q["year"].is_null() {
            None
        } else {
            Some(
                positive(&q["year"])
                    .filter(|y| (1000..=9999).contains(y))
                    .ok_or("年份应为四位数字")? as i32,
            )
        };
        return Ok(json!({"items":client.candidates_cached(&cache,kind,title,year,fresh)?}));
    }
    let tmdb = positive(&q["tmdb"]).ok_or("请输入有效的 TMDB ID")?;
    if op == "posters" {
        let mut rows = client.posters_cached(&cache, kind, tmdb, fresh)?;
        rank_posters(&mut rows, &prefs, "");
        return Ok(json!({"items":rows}));
    }
    let mut edit = Edit {
        kind,
        tmdb,
        info: None,
        lock_match: q["lockMatch"] != false,
        poster: None,
        poster_only,
        clear_poster: false,
    };
    if poster_only {
        let path = text(&q["path"], "");
        if !client
            .posters_cached(&cache, kind, tmdb, false)?
            .iter()
            .any(|p| p["path"] == path)
        {
            return Err("海报已不可用，请重新选择".into());
        }
        let size = poster_size(&prefs, kind);
        edit.poster = Some(client.image_cached(
            &files,
            &cache,
            &Art {
                kind,
                id: tmdb,
                season: None,
                episode: None,
                size,
            },
            path,
            false,
        )?);
    } else {
        let mut info = details(&client, &cache, kind, tmdb, fresh)?;
        if op == "searchTmdb" {
            return Ok(json!({"items":[info]}));
        }
        if q["artwork"] != false {
            edit.poster = art(
                &client,
                &files,
                &cache,
                &prefs,
                kind,
                tmdb,
                &mut info,
                true,
                true,
                fresh,
            )?;
        }
        edit.info = Some(info);
    }
    commit_edit(db, lib, rev, &items, edit)
}
