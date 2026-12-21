use super::*;
use crate::metrics::TaskMetrics;
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
#[derive(Clone)]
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
type SearchKey = (String, String, Option<i32>, String);
type WorkKey = (String, i64, String);

struct Prepared {
    local: Value,
    d: Value,
    kind: String,
    id: Option<i64>,
    title: String,
    year: Option<i32>,
    poster: Option<String>,
    poster_replaced: bool,
}

enum LocalAction {
    Done((Value, Option<String>, &'static str)),
    Continue(Prepared),
}

enum IdentityAction {
    Done((Value, Option<String>, &'static str)),
    Ready(i64),
}

#[derive(Default)]
struct MatchCache {
    values: HashMap<SearchKey, Option<i64>>,
    seen: HashSet<SearchKey>,
}

#[derive(Default)]
struct WorkCache {
    values: HashMap<WorkKey, (Value, Option<String>)>,
    seen: HashSet<WorkKey>,
}

struct Batch<'a> {
    client: Option<TmdbClient>,
    metrics: Arc<TaskMetrics>,
    prefs: &'a Value,
    cache: ScrapeCache,
    sidecars: sidecar::SidecarPrefetch,
    tmdb: TmdbCache,
    mode: Mode,
    works: Mutex<WorkCache>,
    matches: Mutex<MatchCache>,
    dropped: Mutex<HashSet<(String, i64)>>,
    low: bool,
}
impl Batch<'_> {
    /// 阶段 A：只使用本地资料（人工锁定、侧车、显式 ID、既有资料/规则）。
    fn local_stage(&self, row: &Item, local: Value) -> Res<LocalAction> {
        if row.conflict && !row.locked {
            return Ok(LocalAction::Done((row.old.clone(), None, "ambiguous")));
        }
        let local_id = positive(&local["tmdbId"]);
        if !row.locked && local_id.is_some() && row.tmdb.is_some() && local_id != row.tmdb {
            return Ok(LocalAction::Done((row.old.clone(), None, "ambiguous")));
        }
        let poster = local["poster"].as_str().map(str::to_owned);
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
        let title = text(&local["title"], &row.title).to_owned();
        let year = local["year"].as_i64().map(|y| y as i32).or(row.year);
        if self.mode == Mode::Posters && poster.is_some() {
            return Ok(LocalAction::Done((d, poster, "ok")));
        }
        if row.locked && row.tmdb.is_none() {
            return Ok(LocalAction::Done((d, poster, "unmatched")));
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
            return Ok(LocalAction::Done((d, poster, "ok")));
        }
        if self.low && self.mode == Mode::Automatic && matches!(kind, "movie" | "tv") {
            // 身份已由目录名、侧车 NFO 或既有匹配确定时，自动刮削不联网就把身份落库。
            if let Some(id) = id {
                return Ok(LocalAction::Done((stub(row, &local, kind, id), poster, "ok")));
            }
        }
        if self.client.is_none() {
            if local.as_object().is_none_or(|m| m.is_empty()) {
                return Err("请配置 TMDB API Key".into());
            }
            for field in ["title", "year", "rating", "overview", "tmdbId"] {
                if !local[field].is_null() && !row.locked {
                    d[field] = local[field].clone()
                }
            }
            preserve_artwork_refs(&mut d, &row.old, false);
            return Ok(LocalAction::Done((d, poster, "ok")));
        }
        if !matches!(kind, "movie" | "tv") {
            return Ok(LocalAction::Done((d, poster, "unmatched")));
        }
        Ok(LocalAction::Continue(Prepared {
            local,
            d,
            kind: kind.to_owned(),
            id,
            title,
            year,
            poster,
            poster_replaced: false,
        }))
    }

    /// 阶段 B：只为没有可靠 ID 的唯一搜索键查询 TMDB 身份。
    fn identity_stage(&self, row: &Item, prepared: &mut Prepared) -> Res<IdentityAction> {
        if prepared.id.is_none() {
            let client = self
                .client
                .as_ref()
                .ok_or_else(|| "请配置 TMDB API Key".to_owned())?;
            let kind = prepared.kind.as_str();
            let k: SearchKey = (
                kind.to_owned(),
                normalize_key(&prepared.title),
                prepared.year,
                client.language().to_owned(),
            );
            let cached = self
                .matches
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .values
                .get(&k)
                .copied();
            if let Some(found) = cached {
                self.metrics.scrape_cache_hit();
                prepared.id = found;
            } else {
                let first = self
                    .matches
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .seen
                    .insert(k.clone());
                if first {
                    self.metrics.scrape_unique_search_key();
                }
                let found = search(
                    client,
                    &self.tmdb,
                    kind,
                    &prepared.title,
                    &row.alternate,
                    prepared.year,
                    self.mode == Mode::Force,
                )?;
                let mut matches = self
                    .matches
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if matches.values.len() > 512 {
                    matches.values.clear();
                }
                matches.values.insert(k, found);
                prepared.id = found;
            }
        }
        let Some(id) = prepared.id else {
            return Ok(IdentityAction::Done((
                prepared.d.clone(),
                prepared.poster.clone(),
                "unmatched",
            )));
        };
        if self.low && self.mode == Mode::Automatic {
            return Ok(IdentityAction::Done((
                stub(row, &prepared.local, &prepared.kind, id),
                prepared.poster.clone(),
                "ok",
            )));
        }
        Ok(IdentityAction::Ready(id))
    }

    /// 阶段 C：作品资料、海报、背景图和分集剧照；作品级去重。
    fn artwork_stage(
        &self,
        row: &Item,
        prepared: &mut Prepared,
    ) -> Res<(Value, Option<String>, &'static str)> {
        let fresh = self.mode == Mode::Force;
        let client = self
            .client
            .as_ref()
            .ok_or_else(|| "请配置 TMDB API Key".to_owned())?;
        let kind = prepared.kind.as_str();
        let id = prepared.id.ok_or_else(|| "尚未匹配到 TMDB 条目".to_owned())?;
        let work: WorkKey = (kind.to_owned(), id, client.language().to_owned());
        if fresh
            && self
                .dropped
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .insert((kind.to_owned(), id))
        {
            self.tmdb.invalidate(&format!("image/{kind}/{id}/"));
        }
        let want_poster = !row.poster_locked && prepared.poster.is_none();
        let cached = self
            .works
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .values
            .get(&work)
            .filter(|(_, p)| !want_poster || p.is_some())
            .cloned();
        let (mut info, artwork) = if let Some(result) = cached {
            self.metrics.scrape_cache_hit();
            result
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
            let mut works = self
                .works
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if works.values.len() >= 256 {
                works.values.clear();
            }
            works.values.insert(work.clone(), (info.clone(), p.clone()));
            let first = works.seen.insert(work);
            drop(works);
            if first {
                self.metrics.scrape_unique_work();
            }
            (info, p)
        };
        if want_poster {
            prepared.poster_replaced = artwork.is_some();
            prepared.poster = artwork;
        }
        if self.mode == Mode::Posters {
            preserve_artwork_refs(&mut prepared.d, &row.old, prepared.poster_replaced);
            return Ok((prepared.d.clone(), prepared.poster.clone(), "ok"));
        }
        if kind == "tv" {
            if let (Some(s), Some(e)) = (row.season, row.episode) {
                let (still, episode_title) = client.episode_cached(&self.tmdb, id, s, e, fresh)?;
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
        prepared.d = info;
        for field in ["title", "year", "rating", "overview", "tmdbId"] {
            if !prepared.local[field].is_null() && !row.locked {
                prepared.d[field] = prepared.local[field].clone()
            }
        }
        preserve_artwork_refs(&mut prepared.d, &row.old, prepared.poster_replaced);
        Ok((prepared.d.clone(), prepared.poster.clone(), "ok"))
    }
}
const TMDB_WORKERS: usize = 8;

struct SaveOutcome {
    details: Value,
    poster: Option<String>,
    state: &'static str,
    message: String,
    identity_state: &'static str,
    artwork_state: &'static str,
    identity_event: bool,
    artwork_event: bool,
    fatal: bool,
}

fn artwork_present(details: &Value, poster: Option<&str>) -> bool {
    poster.is_some_and(|value| !value.trim().is_empty())
        || super::has_object_ref(details, "posterObject")
        || super::has_object_ref(details, "backdropObject")
        || super::has_object_ref(details, "stillObject")
        || details["backdrop"]
            .as_str()
            .is_some_and(|value| !value.trim().is_empty())
        || details["still"]
            .as_str()
            .is_some_and(|value| !value.trim().is_empty())
}

fn fatal_message(message: &str) -> bool {
    message.contains("429")
        || message.contains("401")
        || message.contains("403")
        || message.contains("API Key")
        || message.contains("TMDB 请求超时")
        || message.contains("TMDB 请求失败")
        || message.contains("HTTP 5")
}

fn done_outcome(row: &Item, result: &Res<(Value, Option<String>, &'static str)>) -> SaveOutcome {
    match result {
        Ok((details, poster, state)) => {
            let artwork = *state == "ok" && artwork_present(details, poster.as_deref());
            SaveOutcome {
                details: details.clone(),
                poster: poster.clone(),
                state,
                message: String::new(),
                identity_state: if *state == "ok" { "done" } else { "failed" },
                artwork_state: if artwork { "done" } else { "pending" },
                identity_event: *state == "ok"
                    && positive(&details["tmdbId"]).is_some(),
                artwork_event: artwork,
                fatal: false,
            }
        }
        Err(error) => SaveOutcome {
            details: row.old.clone(),
            poster: None,
            state: "failed",
            message: error.clone(),
            identity_state: "failed",
            artwork_state: "pending",
            identity_event: false,
            artwork_event: false,
            fatal: fatal_message(error),
        },
    }
}

fn artwork_outcome(
    identity: Value,
    identity_poster: Option<String>,
    result: Res<(Value, Option<String>, &'static str)>,
) -> SaveOutcome {
    match result {
        Ok((details, poster, state)) => {
            let artwork = state == "ok" && artwork_present(&details, poster.as_deref());
            SaveOutcome {
                details,
                poster,
                state,
                message: String::new(),
                identity_state: "done",
                artwork_state: if artwork { "done" } else { "pending" },
                identity_event: false,
                artwork_event: artwork,
                fatal: false,
            }
        }
        Err(error) => SaveOutcome {
            details: identity,
            poster: identity_poster,
            state: "failed",
            message: error.clone(),
            identity_state: "done",
            artwork_state: "failed",
            identity_event: false,
            artwork_event: false,
            fatal: fatal_message(&error),
        },
    }
}

struct PendingWrite {
    row: Item,
    outcome: SaveOutcome,
    /// 阶段 A/B 已完成的条目在这里计一次 processed；身份先行落库的中间写入不计。
    count_now: bool,
}

fn save_batch(
    db: &mut Connection,
    lib: i64,
    rev: i64,
    writes: &[PendingWrite],
    metrics: &TaskMetrics,
    job: &scan::Job,
    job_id: Option<i64>,
    cursor: Option<i64>,
) -> Res<()> {
    if writes.is_empty() {
        return Ok(());
    }
    let started = Instant::now();
    let tx = db
        .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
        .map_err(sql_error)?;
    scan::verify(&tx, lib, rev)?;
    job.check()?;
    let mut stmt = tx
        .prepare_cached(
            "INSERT INTO catalog_meta(lib,asset,details,poster,state,message,identity_state,artwork_state)
             VALUES(?,?,?,?,?,?,?,?)
             ON CONFLICT(lib,asset) DO UPDATE SET details=excluded.details,
             poster=CASE WHEN poster_locked OR excluded.poster='' THEN catalog_meta.poster ELSE excluded.poster END,
             state=excluded.state,message=excluded.message,
             identity_state=excluded.identity_state,artwork_state=excluded.artwork_state",
        )
        .map_err(sql_error)?;
    for write in writes {
        if store::match_revision(&tx, lib, write.row.asset)? != write.row.revision {
            continue;
        }
        stmt.execute(params![
            lib,
            write.row.asset,
            write.outcome.details.to_string(),
            write
                .outcome
                .poster
                .as_deref()
                .unwrap_or(&write.row.poster),
            write.outcome.state,
            write.outcome.message,
            write.outcome.identity_state,
            write.outcome.artwork_state
        ])
        .map_err(sql_error)?;
    }
    drop(stmt);
    if let Some(job_id) = job_id {
        let mut processed_delta = 0i64;
        let mut succeeded_delta = 0i64;
        let mut failed_delta = 0i64;
        for write in writes.iter().filter(|write| write.count_now) {
            processed_delta += 1;
            match write.outcome.state {
                "ok" => succeeded_delta += 1,
                "failed" => failed_delta += 1,
                _ => {}
            }
        }
        tx.execute(
            "UPDATE catalog_job SET cursor_or_last_asset=COALESCE(?1,cursor_or_last_asset),
             processed=processed+?2, succeeded=succeeded+?3, failed=failed+?4, updated_at=?5
             WHERE id=?6",
            params![
                cursor,
                processed_delta,
                succeeded_delta,
                failed_delta,
                scan::now_secs(),
                job_id
            ],
        )
        .map_err(sql_error)?;
    }
    job.check()?;
    tx.commit().map_err(sql_error)?;
    metrics.observe_scrape_db_commit(started.elapsed());
    Ok(())
}

fn pause_for(batch: &Batch<'_>, db: &Connection, job_id: Option<i64>, error: &str) -> Res<String> {
    let network = error.contains("TMDB 请求超时")
        || error.contains("TMDB 请求失败")
        || error.contains("HTTP 5");
    let wait = if error.contains("429") {
        batch
            .client
            .as_ref()
            .map(|client| client.cooldown_remaining())
            .unwrap_or_default()
            .max(Duration::from_secs(1))
    } else if network {
        Duration::from_secs(10)
    } else {
        Duration::ZERO
    };
    let message = if wait.is_zero() {
        error.to_owned()
    } else {
        format!("{error}，约 {} 秒后可继续", wait.as_secs(),)
    };
    let next_allowed_at = if wait.is_zero() {
        0
    } else {
        scan::now_secs().saturating_add(wait.as_secs().min(3600) as i64)
    };
    scan::persist_pause(db, job_id, &message, next_allowed_at)?;
    Ok(message)
}

struct Task {
    row: Item,
    identity_started: Instant,
    stage: Stage,
}

enum Stage {
    Identify(Prepared),
    Done(Res<(Value, Option<String>, &'static str)>),
    Artwork {
        prepared: Prepared,
        identity: Value,
        poster: Option<String>,
    },
    Final {
        result: Res<(Value, Option<String>, &'static str)>,
        identity: Value,
        poster: Option<String>,
    },
}

fn parallel_map<T: Send, R: Send>(items: Vec<T>, workers: usize, f: impl Fn(T) -> R + Sync) -> Vec<R> {
    let len = items.len();
    if len == 0 {
        return Vec::new();
    }
    let queue = Mutex::new(
        items
            .into_iter()
            .enumerate()
            .collect::<VecDeque<(usize, T)>>(),
    );
    let results = Mutex::new(
        (0..len)
            .map(|_| None)
            .collect::<Vec<Option<R>>>(),
    );
    let workers = workers.clamp(1, len);
    std::thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| loop {
                let item = queue
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .pop_front();
                let Some((index, item)) = item else {
                    break;
                };
                let result = f(item);
                results
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())[index] = Some(result);
            });
        }
    });
    results
        .into_inner()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .into_iter()
        .map(|result| result.expect("TMDB 批处理缺少结果"))
        .collect()
}

fn record_outcome(
    processed: &mut usize,
    failed: &mut usize,
    pending: &mut usize,
    last_error: &mut String,
    outcome: &SaveOutcome,
    metrics: &TaskMetrics,
    count_identity: bool,
) -> Res<()> {
    *processed += 1;
    if outcome.state == "failed" {
        *failed += 1;
        *last_error = outcome.message.clone();
    } else if outcome.state != "ok" {
        *pending += 1;
    }
    if count_identity && outcome.identity_event {
        metrics.scrape_identity_done();
    }
    if outcome.artwork_event {
        metrics.scrape_artwork_done();
    }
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
    let active_job = scan::active_job(db, lib)?;
    let job_id = active_job.map(|(id, _)| id);
    let mut last = active_job.map(|(_, cursor)| cursor).unwrap_or(0);
    scan::mark_job_phase(db, job_id, "scrape")?;
    let batch = Batch {
        client,
        metrics: metrics.clone(),
        prefs,
        cache: ScrapeCache::open(Path::new(&req.dir)),
        sidecars: sidecar::SidecarPrefetch::default(),
        tmdb: TmdbCache::open(Path::new(&req.dir)),
        mode,
        works: Mutex::new(WorkCache::default()),
        matches: Mutex::new(MatchCache::default()),
        dropped: Mutex::new(HashSet::new()),
        low: low_read(prefs),
    };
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
        let batch_last = rows.last().map(|row| row.asset).unwrap_or(last);
        let mut tasks = Vec::new();
        for row in rows {
            job.progress(processed)?;
            scan::verify(db, lib, rev)?;
            metrics.scrape_item_seen();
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
            let identity_started = Instant::now();
            let local = sidecar::lookup(
                db,
                req,
                row.root,
                row.asset,
                prefs,
                &batch.cache,
                &batch.sidecars,
            );
            let stage = match local {
                Err(error) => {
                    metrics.observe_scrape_identity(identity_started.elapsed());
                    Stage::Done(Err(error))
                }
                Ok(local) => match batch.local_stage(&row, local) {
                    Ok(LocalAction::Done(result)) => {
                        metrics.observe_scrape_identity(identity_started.elapsed());
                        Stage::Done(Ok(result))
                    }
                    Ok(LocalAction::Continue(prepared)) => Stage::Identify(prepared),
                    Err(error) => {
                        metrics.observe_scrape_identity(identity_started.elapsed());
                        Stage::Done(Err(error))
                    }
                },
            };
            tasks.push(Task {
                row,
                identity_started,
                stage,
            });
        }
        if tasks.is_empty() {
            scan::advance_job_cursor(db, job_id, batch_last)?;
            last = batch_last;
            continue;
        }
        job.progress(processed)?;
        scan::verify(db, lib, rev)?;

        // 阶段 B：并发查询唯一搜索键；并发数受 TMDB_WORKERS 和共享限速器双重约束。
        let identified = parallel_map(tasks, TMDB_WORKERS, |mut task| {
            if let Stage::Identify(mut prepared) = task.stage {
                let result = batch.identity_stage(&task.row, &mut prepared);
                batch.metrics.observe_scrape_identity(task.identity_started.elapsed());
                task.stage = match result {
                    Err(error) => Stage::Done(Err(error)),
                    Ok(IdentityAction::Done(result)) => Stage::Done(Ok(result)),
                    Ok(IdentityAction::Ready(id)) => {
                        prepared.id = Some(id);
                        let identity = stub(&task.row, &prepared.local, &prepared.kind, id);
                        let poster = prepared.poster.clone();
                        Stage::Artwork {
                            prepared,
                            identity,
                            poster,
                        }
                    }
                };
            }
            task
        });

        let mut remaining = Vec::new();
        let mut writes = Vec::new();
        let mut fatal = false;
        for task in identified {
            let Task {
                row,
                identity_started,
                stage,
            } = task;
            match stage {
                Stage::Done(result) => {
                    let outcome = done_outcome(&row, &result);
                    let stop = outcome.fatal;
                    writes.push(PendingWrite {
                        row,
                        outcome,
                        count_now: true,
                    });
                    if stop {
                        fatal = true;
                        break;
                    }
                }
                Stage::Artwork {
                    prepared,
                    identity,
                    poster,
                } => {
                    // 身份先落库，条目立刻可搜索；图片在后续阶段补齐。
                    let interim = SaveOutcome {
                        details: identity.clone(),
                        poster: poster.clone(),
                        state: "pending",
                        message: String::new(),
                        identity_state: "done",
                        artwork_state: "running",
                        identity_event: positive(&identity["tmdbId"]).is_some(),
                        artwork_event: false,
                        fatal: false,
                    };
                    writes.push(PendingWrite {
                        row: row.clone(),
                        outcome: interim,
                        count_now: false,
                    });
                    remaining.push(Task {
                        row,
                        identity_started,
                        stage: Stage::Artwork {
                            prepared,
                            identity,
                            poster,
                        },
                    });
                }
                _ => {}
            }
        }
        if !writes.is_empty() {
            let advance = if remaining.is_empty() {
                if fatal {
                    writes.last().map(|write| write.row.asset)
                } else {
                    Some(batch_last)
                }
            } else {
                None
            };
            save_batch(db, lib, rev, &writes, &metrics, job, job_id, advance)?;
            for write in &writes {
                if write.count_now {
                    record_outcome(
                        &mut processed,
                        &mut failed,
                        &mut pending,
                        &mut last_error,
                        &write.outcome,
                        &metrics,
                        true,
                    )?;
                } else if write.outcome.identity_event {
                    metrics.scrape_identity_done();
                }
            }
            job.progress(processed)?;
        }
        if fatal {
            let message = pause_for(&batch, db, job_id, &last_error)?;
            return Err(format!("已暂停：{message}，索引保留"));
        }
        job.progress(processed)?;
        scan::verify(db, lib, rev)?;

        // 阶段 C：按作品去重取资料和图片，失败不回滚已完成的身份。
        let finalized = parallel_map(remaining, TMDB_WORKERS, |mut task| {
            if let Stage::Artwork {
                mut prepared,
                identity,
                poster,
            } = task.stage
            {
                let started = Instant::now();
                let result = batch.artwork_stage(&task.row, &mut prepared);
                batch.metrics.observe_scrape_artwork(started.elapsed());
                task.stage = Stage::Final {
                    result,
                    identity,
                    poster,
                };
            }
            task
        });
        let mut writes = Vec::new();
        let mut fatal = false;
        for task in finalized {
            let Task { row, stage, .. } = task;
            if let Stage::Final {
                result,
                identity,
                poster,
            } = stage
            {
                let outcome = artwork_outcome(identity, poster, result);
                let stop = outcome.fatal;
                writes.push(PendingWrite {
                    row,
                    outcome,
                    count_now: true,
                });
                if stop {
                    fatal = true;
                    break;
                }
            }
        }
        if !writes.is_empty() {
            let advance = if fatal { None } else { Some(batch_last) };
            save_batch(db, lib, rev, &writes, &metrics, job, job_id, advance)?;
            for write in &writes {
                record_outcome(
                    &mut processed,
                    &mut failed,
                    &mut pending,
                    &mut last_error,
                    &write.outcome,
                    &metrics,
                    false,
                )?;
            }
            job.progress(processed)?;
        }
        if fatal {
            let message = pause_for(&batch, db, job_id, &last_error)?;
            return Err(format!("已暂停：{message}，索引保留"));
        }
        last = batch_last;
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

    fn row(asset: i64) -> Item {
        Item {
            asset,
            root: 1,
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
            old: json!({"tmdbId": 77, "kind": "movie", "title": "沙丘"}),
            poster: String::new(),
            state: "pending".into(),
            allowed: true,
        }
    }

    fn outcome(tmdb: i64) -> SaveOutcome {
        SaveOutcome {
            details: json!({"tmdbId": tmdb, "kind": "movie", "title": "沙丘"}),
            poster: Some("/tmp/poster.jpg".into()),
            state: "ok",
            message: String::new(),
            identity_state: "done",
            artwork_state: "done",
            identity_event: true,
            artwork_event: true,
            fatal: false,
        }
    }

    #[test]
    fn cancelled_batch_rolls_back_and_success_updates_checkpoint() {
        let mut db = Connection::open_in_memory().unwrap();
        crate::catalog::store::init(&db).unwrap();
        db.execute(
            "INSERT INTO library(id,name,mode,online,revision,rules) VALUES(1,'影库','movie',1,1,'[]')",
            [],
        )
        .unwrap();
        db.execute(
            "INSERT INTO root(id,lib,source,raw,node) VALUES(1,1,'drive','0','{}')",
            [],
        )
        .unwrap();
        db.execute(
            "INSERT INTO asset(id,source,raw,node) VALUES(1,'drive','1','{}')",
            [],
        )
        .unwrap();
        db.execute(
            "INSERT INTO member(root,asset,title,kind,parent,added,seen,online)
             VALUES(1,1,'沙丘','movie','0',1,1,1)",
            [],
        )
        .unwrap();
        let metrics = TaskMetrics::default();
        let cancelled = scan::Job::default();
        cancelled.cancel_for_test();
        let write = PendingWrite {
            row: row(1),
            outcome: outcome(77),
            count_now: true,
        };
        assert!(save_batch(
            &mut db,
            1,
            1,
            std::slice::from_ref(&write),
            &metrics,
            &cancelled,
            None,
            None
        )
        .is_err());
        let count: i64 = db
            .query_row("SELECT count(*) FROM catalog_meta", [], |r| r.get(0))
            .unwrap();
        assert_eq!(count, 0);

        db.execute(
            "INSERT INTO catalog_job(id,lib,phase,mode,state,updated_at)
             VALUES(1,1,'scrape','update','running',0)",
            [],
        )
        .unwrap();
        let job = scan::Job::default();
        save_batch(
            &mut db,
            1,
            1,
            &[write],
            &metrics,
            &job,
            Some(1),
            Some(1),
        )
        .unwrap();
        let (details, poster, identity_state, artwork_state): (String, String, String, String) =
            db.query_row(
                "SELECT details,poster,identity_state,artwork_state FROM catalog_meta WHERE lib=1 AND asset=1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .unwrap();
        assert_eq!(serde_json::from_str::<Value>(&details).unwrap()["tmdbId"], 77);
        assert_eq!(poster, "/tmp/poster.jpg");
        assert_eq!(identity_state, "done");
        assert_eq!(artwork_state, "done");
        let (cursor, processed, succeeded): (i64, i64, i64) = db
            .query_row(
                "SELECT cursor_or_last_asset,processed,succeeded FROM catalog_job WHERE id=1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert_eq!((cursor, processed, succeeded), (1, 1, 1));
        assert_eq!(metrics.snapshot()["catalog.scrape.db_commits"], 1);
    }
}
