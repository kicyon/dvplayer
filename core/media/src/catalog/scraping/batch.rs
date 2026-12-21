use super::*;
use crate::metrics::TaskMetrics;
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Instant;
struct Item {
    asset: i64,
    root: i64,
    title: String,
    kind: String,
    year: Option<i32>,
    tmdb: Option<i64>,
    alternate: String,
    conflict: bool,
    season: Option<i32>,
    episode: Option<i32>,
    locked: bool,
    poster_locked: bool,
    revision: i64,
    old: Value,
    poster: String,
    state: String,
    allowed: bool,
}
fn next(db: &Connection, lib: i64, after: i64, scope: Option<&Node>) -> Res<Vec<Item>> {
    let mut stmt=db.prepare_cached("SELECT m.asset,m.root,coalesce(o.title,m.title),coalesce(o.kind,m.kind),h.year,coalesce(o.tmdb,h.tmdb,i.tmdb),coalesce(h.alternate,''),coalesce(h.conflict,0),m.season,m.episode,o.title IS NOT NULL,coalesce(c.poster_locked,0),coalesce(o.revision,0),coalesce(c.details,m.details),coalesce(nullif(c.poster,''),m.poster),coalesce(c.state,'pending'),min(m.online),a.node FROM member m JOIN root r ON r.id=m.root JOIN asset a ON a.id=m.asset LEFT JOIN catalog_hint h ON h.root=m.root AND h.asset=m.asset LEFT JOIN movie_identity i ON i.asset=m.asset LEFT JOIN match_override o ON o.lib=r.lib AND o.asset=m.asset LEFT JOIN catalog_meta c ON c.lib=r.lib AND c.asset=m.asset WHERE r.lib=?1 AND m.asset>?2 AND m.missing=0 AND (?3 IS NULL OR (r.source=?3 AND r.raw=?4)) GROUP BY m.asset ORDER BY m.asset LIMIT 64").map_err(sql_error)?;
    let rows = stmt
        .query_map(
            params![lib, after, scope.map(|n| &n.source), scope.map(|n| &n.raw)],
            |r| {
                let mut row = Item {
                    asset: r.get(0)?,
                    root: r.get(1)?,
                    title: r.get(2)?,
                    kind: r.get(3)?,
                    year: r.get(4)?,
                    tmdb: r.get(5)?,
                    alternate: r.get(6)?,
                    conflict: r.get(7)?,
                    season: r.get(8)?,
                    episode: r.get(9)?,
                    locked: r.get(10)?,
                    poster_locked: r.get(11)?,
                    revision: r.get(12)?,
                    old: serde_json::from_str(&r.get::<_, String>(13)?).map_err(|e| {
                        rusqlite::Error::FromSqlConversionFailure(
                            13,
                            rusqlite::types::Type::Text,
                            Box::new(e),
                        )
                    })?,
                    poster: r.get(14)?,
                    state: r.get(15)?,
                    allowed: r.get(16)?,
                };
                if row.year.is_none() && row.kind != "home" {
                    if let Ok(n) = serde_json::from_str::<Node>(&r.get::<_, String>(17)?) {
                        row.year = crate::scrape::name::parse(&n.name).year;
                    }
                }
                Ok(row)
            },
        )
        .map_err(sql_error)?;
    rows.collect::<Result<Vec<_>, _>>().map_err(sql_error)
}
fn exact(rows: &[Value], title: &str, year: Option<i32>) -> Option<i64> {
    let wanted = normalize_key(title);
    if wanted.is_empty() {
        return None;
    }
    let mut ids = rows
        .iter()
        .filter(|v| {
            year.is_none_or(|y| v["year"] == y)
                && ["title", "originalTitle"]
                    .iter()
                    .any(|k| normalize_key(text(&v[*k], "")) == wanted)
        })
        .filter_map(|v| positive(&v["id"]));
    let first = ids.next()?;
    ids.all(|id| id == first).then_some(first)
}
fn search(
    client: &TmdbClient,
    cache: &TmdbCache,
    kind: &str,
    title: &str,
    alternate: &str,
    year: Option<i32>,
    fresh: bool,
) -> Res<Option<i64>> {
    for term in [title, alternate].into_iter().filter(|s| !s.is_empty()) {
        let mut rows = client.candidates_cached(cache, kind, term, year, fresh)?;
        if rows.is_empty() && year.is_some() {
            rows = client.candidates_cached(cache, kind, term, None, fresh)?;
        }
        if !rows.is_empty() {
            return Ok(exact(&rows, term, year));
        }
    }
    Ok(None)
}
/// 低读只落身份；详情、海报和剧照留到用户打开时再补。
fn stub(row: &Item, local: &Value, kind: &str, id: i64) -> Value {
    let mut d = row.old.clone();
    if d["tmdbId"].as_i64() != Some(id) || d["kind"] != json!(kind) {
        d = json!({});
    }
    d["kind"] = json!(kind);
    d["tmdbId"] = json!(id);
    for field in ["title", "year", "rating", "overview"] {
        if d[field].is_null() && !local[field].is_null() && !row.locked {
            d[field] = local[field].clone();
        }
    }
    // 低读条目只保证身份;标记出来,打开详情或手动刮削时再补完整资料。
    d["stub"] = json!(true);
    d
}
struct Batch<'a> {
    client: Option<TmdbClient>,
    metrics: Arc<TaskMetrics>,
    prefs: &'a Value,
    cache: ScrapeCache,
    tmdb: TmdbCache,
    mode: Mode,
    works: HashMap<(String, i64), (Value, Option<String>)>,
    matches: HashMap<(String, String, Option<i32>), Option<i64>>,
    dropped: HashSet<(String, i64)>,
    low: bool,
}
impl Batch<'_> {
    fn process(&mut self, row: &Item, local: Value) -> Res<(Value, Option<String>, &'static str)> {
        let fresh = self.mode == Mode::Force;
        if row.conflict && !row.locked {
            return Ok((row.old.clone(), None, "ambiguous"));
        }
        let local_id = positive(&local["tmdbId"]);
        if !row.locked && local_id.is_some() && row.tmdb.is_some() && local_id != row.tmdb {
            return Ok((row.old.clone(), None, "ambiguous"));
        }
        let mut poster = local["poster"].as_str().map(str::to_owned);
        let mut poster_replaced = false;
        let mut d = row.old.clone();
        let mut kind = row.kind.as_str();
        let mut id = row.tmdb.or(local_id);
        if id.is_none() && self.mode != Mode::Force {
            id = positive(&row.old["tmdbId"]);
        }
        if kind == "unknown" && local["title"].is_string() {
            kind = "movie";
        }
        if kind == "unknown" && id.is_some() && row.old["kind"].is_string() {
            kind = text(&row.old["kind"], "unknown");
        }
        let title = text(&local["title"], &row.title);
        let year = local["year"].as_i64().map(|y| y as i32).or(row.year);
        if self.mode == Mode::Posters && poster.is_some() {
            return Ok((d, poster, "ok"));
        }
        if row.locked && row.tmdb.is_none() {
            return Ok((d, poster, "unmatched"));
        }
        if local["title"].is_string()
            && self.mode != Mode::Posters
            && !row.locked
            && (poster.is_some() || self.client.is_none() || local_id.is_none())
        {
            for k in ["title", "year", "overview", "rating", "tmdbId"] {
                if !local[k].is_null() {
                    d[k] = local[k].clone()
                }
            }
            d["kind"] = json!(kind);
            return Ok((d, poster, "ok"));
        }
        if self.low && self.mode == Mode::Automatic && matches!(kind, "movie" | "tv") {
            // 身份已由目录名、侧车 NFO 或既有匹配确定时，自动刮削不联网就把身份落库。
            if let Some(id) = id {
                return Ok((stub(row, &local, kind, id), poster, "ok"));
            }
        }
        if let Some(client) = self.client.as_ref() {
            if !matches!(kind, "movie" | "tv") {
                return Ok((d, poster, "unmatched"));
            }
            if id.is_none() {
                let k = (kind.to_owned(), title.to_owned(), year);
                if let Some(found) = self.matches.get(&k) {
                    self.metrics.scrape_cache_hit();
                    id = *found
                } else {
                    id = search(client, &self.tmdb, kind, title, &row.alternate, year, fresh)?;
                    if self.matches.len() > 512 {
                        self.matches.clear();
                    }
                    self.matches.insert(k, id);
                }
            }
            let Some(id) = id else {
                return Ok((d, poster, "unmatched"));
            };
            if self.low && self.mode == Mode::Automatic {
                return Ok((stub(row, &local, kind, id), poster, "ok"));
            }
            let work = (kind.to_owned(), id);
            if fresh && self.dropped.insert(work.clone()) {
                self.tmdb.invalidate(&format!("image/{kind}/{id}/"));
            }
            let want_poster = !row.poster_locked && poster.is_none();
            let cached = self
                .works
                .get(&work)
                .filter(|(_, p)| !want_poster || p.is_some());
        let (mut info, artwork) = if let Some(result) = cached {
            self.metrics.scrape_cache_hit();
            result.clone()
        } else {
            let mut info = details(client, &self.tmdb, kind, id, fresh)?;
            let p = art(
                client,
                &self.cache,
                &self.tmdb,
                self.prefs,
                kind,
                id,
                &mut info,
                want_poster,
                self.mode != Mode::Posters,
                fresh,
            )?;
            if self.works.len() >= 256 {
                self.works.clear()
            }
            self.works.insert(work, (info.clone(), p.clone()));
            (info, p)
        };
        if want_poster {
            poster_replaced = artwork.is_some();
            poster = artwork;
        }
        if self.mode == Mode::Posters {
            preserve_artwork_refs(&mut d, &row.old, poster_replaced);
            return Ok((d, poster, "ok"));
        }
            if kind == "tv" {
                if let (Some(s), Some(e)) = (row.season, row.episode) {
                    let (still, episode_title) =
                        client.episode_cached(&self.tmdb, id, s, e, fresh)?;
                    if let Some(title) = episode_title {
                        info["episodeTitle"] = json!(title);
                    }
                    if let Some(path) = still {
                        let size = text(&self.prefs["stillSize"], "w300");
                        info["still"] = json!(client.image_cached(
                            &self.cache,
                            &self.tmdb,
                            &Art {
                                kind,
                                id,
                                season: Some(s),
                                episode: Some(e),
                                size
                            },
                            &path,
                            fresh,
                        )?);
                    }
                }
            }
            d = info;
        } else if local.as_object().is_none_or(|m| m.is_empty()) {
            return Err("请配置 TMDB API Key".into());
        }
        for field in ["title", "year", "rating", "overview", "tmdbId"] {
            if !local[field].is_null() && !row.locked {
                d[field] = local[field].clone()
            }
        }
        preserve_artwork_refs(&mut d, &row.old, poster_replaced);
        Ok((d, poster, "ok"))
    }
}
fn save(
    db: &mut Connection,
    lib: i64,
    rev: i64,
    row: &Item,
    result: Res<(Value, Option<String>, &str)>,
    metrics: &TaskMetrics,
) -> Res<()> {
    let started = Instant::now();
    let tx = db
        .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
        .map_err(sql_error)?;
    scan::verify(&tx, lib, rev)?;
    if store::match_revision(&tx, lib, row.asset)? != row.revision {
        return Ok(());
    }
    let (details, poster, state, message) = match result {
        Ok((d, p, s)) => (d, p, s, "".to_owned()),
        Err(err) => (row.old.clone(), None, "failed", err),
    };
    tx.execute("INSERT INTO catalog_meta(lib,asset,details,poster,state,message) VALUES(?,?,?,?,?,?) ON CONFLICT(lib,asset) DO UPDATE SET details=excluded.details,poster=CASE WHEN poster_locked OR excluded.poster='' THEN catalog_meta.poster ELSE excluded.poster END,state=excluded.state,message=excluded.message",params![lib,row.asset,details.to_string(),poster.as_deref().unwrap_or(&row.poster),state,message]).map_err(sql_error)?;
    tx.commit().map_err(sql_error)?;
    metrics.observe_scrape_db_commit(started.elapsed());
    Ok(())
}
fn run_impl(
    db: &mut Connection,
    lib: i64,
    rev: i64,
    req: &Request,
    mode: Mode,
    scope: Option<&Node>,
    prefs: &Value,
    job: &scan::Job,
    client: impl FnOnce(&Value) -> Option<TmdbClient>,
) -> Res<String> {
    let (_, roots, kind, online, rules) = store::plan(db, lib)?;
    if kind == "home" {
        return Err("家庭视频不自动刮削".into());
    }
    let metrics = job.metrics();
    let client = client(prefs).map(|client| client.with_metrics(metrics.clone()));
    let mut batch = Batch {
        client,
        metrics: metrics.clone(),
        prefs,
        cache: ScrapeCache::open(Path::new(&req.dir)),
        mode,
        works: HashMap::new(),
        matches: HashMap::new(),
        tmdb: TmdbCache::open(Path::new(&req.dir)),
        dropped: HashSet::new(),
        low: low_read(prefs),
    };
    let mut last = 0;
    let mut processed = 0usize;
    let mut failed = 0;
    let mut pending = 0;
    let mut skipped = 0;
    let mut last_error = String::new();
    let legacy_safe = rules.iter().all(|r| {
        r["private"] != true
            && r["mode"] != "home"
            && (r["online"] != false
                || (!online
                    && mode != Mode::Automatic
                    && roots.iter().any(|root| {
                        r["node"]["source"] == root.source && r["node"]["raw"] == root.raw
                    })))
    });
    job.progress(0)?;
    loop {
        let rows = next(db, lib, last, scope)?;
        if rows.is_empty() {
            break;
        }
        for row in rows {
            job.progress(processed)?;
            scan::verify(db, lib, rev)?;
            metrics.scrape_item_seen();
            last = row.asset;
            if row.kind == "home"
                || (!row.allowed && !legacy_safe)
                || (row.locked && prefs["skipLocked"] != false && mode != Mode::Posters)
                || (mode == Mode::Posters && row.poster_locked)
                || match mode {
                    Mode::Automatic => {
                        row.state != "pending"
                            || has_poster(&row.poster, &row.old)
                                && row.old["tmdbId"].is_number()
                    }
                    Mode::Missing => {
                        has_poster(&row.poster, &row.old)
                            && row.old["overview"].is_string()
                    }
                    Mode::Retry => row.state != "failed",
                    _ => false,
                }
            {
                metrics.scrape_item_skipped();
                skipped += 1;
                continue;
            }
            let result = sidecar::lookup(db, req, row.root, row.asset, prefs, &batch.cache)
                .and_then(|v| batch.process(&row, v));
            match &result {
                Err(e) => {
                    failed += 1;
                    last_error = e.clone()
                }
                Ok((_, _, state)) if *state != "ok" => pending += 1,
                _ => {}
            }
            processed += 1;
            job.progress(processed)?;
            let identity_done = matches!(&result, Ok((d, _, state))
                if *state == "ok" && positive(&d["tmdbId"]).is_some());
            let artwork_done = matches!(&result, Ok((d, p, state))
                if *state == "ok"
                    && (p.as_ref().is_some_and(|s| !s.trim().is_empty())
                        || super::has_object_ref(d, "posterObject")
                        || super::has_object_ref(d, "backdropObject")
                        || super::has_object_ref(d, "stillObject")
                        || d["backdrop"].as_str().is_some_and(|s| !s.trim().is_empty())
                        || d["still"].as_str().is_some_and(|s| !s.trim().is_empty())));
            let stop = result.as_ref().is_err_and(|e| {
                e.contains("429") || e.contains("401") || e.contains("403") || e.contains("API Key")
            });
            save(db, lib, rev, &row, result, &metrics)?;
            if identity_done {
                metrics.scrape_identity_done();
            }
            if artwork_done {
                metrics.scrape_artwork_done();
            }
            if stop {
                return Err(format!("已暂停：{last_error}，索引保留"));
            }
        }
    }
    let error = if failed == 0 {
        String::new()
    } else {
        format!(" · {last_error}")
    };
    Ok(format!(
        "刮削完成：处理 {processed}，待确认 {pending}，失败 {failed}，跳过 {skipped}{error}"
    ))
}
pub(in crate::catalog) fn run(
    db: &mut Connection,
    lib: i64,
    rev: i64,
    req: &Request,
    mode: Mode,
    scope: Option<&Node>,
    prefs: &Value,
    job: &scan::Job,
) -> Res<String> {
    run_impl(db, lib, rev, req, mode, scope, prefs, job, |prefs| {
        key(&req.tmdb_key)
            .ok()
            .map(|k| TmdbClient::new(k, text(&prefs["language"], "zh-CN"), &req.proxy))
    })
}
#[cfg(test)]
pub(in crate::catalog) fn run_with_client(
    db: &mut Connection,
    lib: i64,
    rev: i64,
    req: &Request,
    mode: Mode,
    scope: Option<&Node>,
    prefs: &Value,
    job: &scan::Job,
    client: Option<TmdbClient>,
) -> Res<String> {
    run_impl(db, lib, rev, req, mode, scope, prefs, job, |_| client)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ambiguity_is_not_a_match() {
        let v = [
            json!({"id":1,"title":"沙丘","year":1984}),
            json!({"id":2,"title":"沙丘","year":2021}),
        ];
        assert_eq!(exact(&v, "沙丘", None), None);
        assert_eq!(exact(&v, "沙丘", Some(2021)), Some(2));
        assert_eq!(exact(&v, "沙丘", Some(2001)), None);
    }

    #[test]
    fn stub_records_identity_and_keeps_local_text() {
        let row = Item {
            asset: 1,
            root: 2,
            title: "沙丘 (2021)".into(),
            kind: "movie".into(),
            year: Some(2021),
            tmdb: None,
            alternate: String::new(),
            conflict: false,
            season: None,
            episode: None,
            locked: false,
            poster_locked: false,
            revision: 0,
            old: json!({"tmdbId": 1, "kind": "movie", "title": "旧标题", "overview": "旧简介"}),
            poster: String::new(),
            state: "pending".into(),
            allowed: true,
        };
        let local = json!({"title": "沙丘", "year": 2021, "overview": "NFO 简介"});
        let kept = stub(&row, &local, "movie", 1);
        assert_eq!(kept["title"], "旧标题");
        assert_eq!(kept["stub"], true);
        let moved = stub(&row, &local, "movie", 438631);
        assert_eq!(moved["tmdbId"], 438631);
        assert_eq!(moved["kind"], "movie");
        assert_eq!(moved["title"], "沙丘");
        assert_eq!(moved["overview"], "NFO 简介");
        assert_eq!(moved["year"], 2021);
        assert_eq!(moved["stub"], true);
    }
}
