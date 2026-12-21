use super::*;
use crate::cloud::source::CloudScanSession;
use crate::metrics::TaskMetrics;
use std::collections::{HashMap, HashSet, VecDeque};
use std::time::Instant;
use std::sync::{
    atomic::{AtomicBool, AtomicUsize, Ordering},
    Arc, LazyLock, Mutex,
};

const INITIAL_PAGE_LIMIT: u32 = 500;
const MIN_PAGE_LIMIT: u32 = 250;
const MAX_SAFE_PAGE_LATENCY: Duration = Duration::from_secs(3);
const RATE_LIMIT_COOLDOWN: Duration = Duration::from_secs(30);

#[derive(Debug)]
pub(super) struct AdaptivePageSize {
    limit: u32,
    max: u32,
    cooldown_until: Option<Instant>,
}

impl AdaptivePageSize {
    pub(super) fn new(max: u32) -> Self {
        let max = max.max(1);
        Self {
            limit: INITIAL_PAGE_LIMIT.min(max),
            max,
            cooldown_until: None,
        }
    }

    pub(super) fn limit(&self) -> u32 {
        self.limit
    }

    pub(super) fn on_success(
        &mut self,
        items: usize,
        more: bool,
        elapsed: Duration,
        now: Instant,
    ) {
        if elapsed > MAX_SAFE_PAGE_LATENCY {
            self.limit = self.lower();
            return;
        }
        if more && items as u32 >= self.limit && !self.cooling(now) {
            let next = if self.limit < INITIAL_PAGE_LIMIT {
                INITIAL_PAGE_LIMIT
            } else if self.limit < 1000 {
                1000
            } else if self.limit < 1150 {
                1150
            } else {
                self.limit
            };
            self.limit = next.min(self.max).max(1);
        }
    }

    pub(super) fn on_error(&mut self, error: &str, now: Instant) {
        if error.starts_with("RATE_LIMITED") || error.starts_with("RISK_CONTROL") {
            self.cooldown_until = Some(now + RATE_LIMIT_COOLDOWN);
        } else if error.starts_with("RESPONSE_TOO_LARGE")
            || error.starts_with("PROVIDER_RESPONSE_INVALID")
        {
            self.limit = self.lower();
        }
    }

    fn cooling(&mut self, now: Instant) -> bool {
        match self.cooldown_until {
            Some(until) if now < until => true,
            Some(_) => {
                self.cooldown_until = None;
                false
            }
            None => false,
        }
    }

    fn lower(&self) -> u32 {
        if self.limit > INITIAL_PAGE_LIMIT {
            INITIAL_PAGE_LIMIT.min(self.max).max(1)
        } else if self.limit > MIN_PAGE_LIMIT {
            MIN_PAGE_LIMIT.min(self.max).max(1)
        } else {
            self.limit
        }
    }
}

struct ScanProvider {
    session: CloudScanSession,
    pages: AdaptivePageSize,
}

struct ScanSession<'a> {
    job: &'a Job,
    sources: &'a [SourceConfig],
    providers: HashMap<String, ScanProvider>,
}

impl<'a> ScanSession<'a> {
    fn new(job: &'a Job, sources: &'a [SourceConfig]) -> Self {
        Self {
            job,
            sources,
            providers: HashMap::new(),
        }
    }

    fn page(
        &mut self,
        node: &Node,
        cursor: u64,
        sort: &str,
        descending: bool,
    ) -> Res<Page> {
        self.job.check()?;
        if !self.providers.contains_key(&node.source) {
            let config = source(self.sources, &node.source)?;
            let session = CloudScanSession::open(config)?;
            let pages = AdaptivePageSize::new(session.max_page_limit());
            self.providers.insert(
                session.source_id().to_owned(),
                ScanProvider { session, pages },
            );
        }
        let provider = self
            .providers
            .get_mut(&node.source)
            .ok_or_else(|| "扫描会话来源不匹配".to_string())?;
        let limit = provider.pages.limit();
        self.job.metrics.observe_scan_page_limit(limit);
        let started = Instant::now();
        let result = provider
            .session
            .page(&node.raw, cursor, limit, sort, descending);
        let elapsed = started.elapsed();
        let now = Instant::now();
        match &result {
            Ok(page) => provider
                .pages
                .on_success(page.nodes.len(), page.next.is_some(), elapsed, now),
            Err(error) => provider.pages.on_error(error, now),
        }
        result
    }
}

#[derive(Default)]
pub(super) struct Job {
    cancel: AtomicBool,
    files: AtomicUsize,
    dirs: AtomicUsize,
    result: Mutex<Option<String>>,
    scraped: AtomicUsize,
    phase: AtomicBool,
    metrics: Arc<TaskMetrics>,
}
impl Job {
    pub(super) fn metrics(&self) -> Arc<TaskMetrics> {
        self.metrics.clone()
    }
    pub(super) fn progress(&self, processed: usize) -> Res<()> {
        self.phase.store(true, Ordering::Release);
        self.scraped.store(processed, Ordering::Relaxed);
        self.check()
    }
    fn check(&self) -> Res<()> {
        if self.cancel.load(Ordering::Acquire) {
            Err("扫描已取消，已入库内容保留".into())
        } else {
            Ok(())
        }
    }
}
type Jobs = HashMap<(String, i64), Arc<Job>>;
static JOBS: LazyLock<Mutex<Jobs>> = LazyLock::new(Default::default);

pub(super) fn status(dir: &str, id: i64, cancel: bool) -> Res<Value> {
    let jobs = JOBS.lock().map_err(|_| "任务状态不可用")?;
    let Some(job) = jobs.get(&(dir.to_owned(), id)) else {
        return Ok(json!({"running":false,"message":"","files":0,"dirs":0}));
    };
    if cancel {
        job.cancel.store(true, Ordering::Release);
    }
    let result = job.result.lock().map_err(|_| "无法读取任务状态")?;
    Ok(
        json!({"running":result.is_none(),"message":result.as_deref().unwrap_or(if job.cancel.load(Ordering::Acquire){"正在停止"}else if job.phase.load(Ordering::Acquire){"正在刮削"}else{"等待或扫描中"}),"files":job.files.load(Ordering::Relaxed),"dirs":job.dirs.load(Ordering::Relaxed),"scraped":job.scraped.load(Ordering::Relaxed),"metrics":job.metrics.snapshot()}),
    )
}

pub(super) fn start(
    req: Request,
    id: i64,
    plan: store::Plan,
    mode: Option<scraping::Mode>,
    initial: bool,
    scope: Option<Node>,
) -> Res<Value> {
    if scope
        .as_ref()
        .is_some_and(|n| !plan.1.iter().any(|r| same(n, r)))
    {
        return Err("请从已绑定的目录开始扫描".into());
    }
    let mut jobs = JOBS.lock().map_err(|_| "任务状态不可用")?;
    let key = (req.dir.clone(), id);
    if jobs
        .get(&key)
        .is_some_and(|j| j.result.lock().is_ok_and(|r| r.is_none()))
    {
        return Err("此库已有扫描任务".into());
    }
    // 用有界队列串行访问网盘，避免批量拆库时同时请求几十个目录。
    type Work = Box<dyn FnOnce() + Send>;
    static WORKER: LazyLock<std::sync::mpsc::SyncSender<Work>> = LazyLock::new(|| {
        let (tx, rx) = std::sync::mpsc::sync_channel::<Work>(128);
        std::thread::spawn(move || {
            for run in rx {
                run()
            }
        });
        tx
    });
    let job = Arc::new(Job::default());
    let work = job.clone();
    WORKER
        .try_send(Box::new(move || {
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                let mut db = open(&req.dir)?;
                let rev = plan.0;
                let online = plan.3;
                let prefs = scraping::effective(&db, id, &req.prefs)?;
                if mode.is_none() {
                    let mut session = ScanSession::new(work.as_ref(), &req.sources);
                    walk(&mut db, &work, id, plan, scope.clone(), |node, cursor| {
                        session.page(&node, cursor, "name", false)
                    })?;
                    // 扫描页结束后立即释放云端 client 和连接池，再进入刮削。
                    drop(session);
                    if !online || !initial && prefs["autoAdded"] == false {
                        return Ok("扫描完成".into());
                    }
                }
                scraping::run(
                    &mut db,
                    id,
                    rev,
                    &req,
                    mode.unwrap_or(scraping::Mode::Automatic),
                    scope.as_ref(),
                    &prefs,
                    &work,
                )
            }))
            .unwrap_or_else(|_| Err("扫描异常终止，请重试".to_string()));
            crate::sync::catalog_sync::mark_dirty(std::path::Path::new(&req.dir), "scan");
            if let Ok(mut message) = work.result.lock() {
                *message = Some(result.unwrap_or_else(|e| e));
            }
        }))
        .map_err(|_| "扫描队列已满，请稍后重试")?;
    jobs.insert(key, job);
    Ok(json!({"id":id}))
}

fn same(a: &Node, b: &Node) -> bool {
    a.raw == b.raw && a.source == b.source
}
pub(super) fn verify(db: &Connection, id: i64, rev: i64) -> Res<()> {
    if db
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM library WHERE id=? AND revision=?)",
            [id, rev],
            |r| r.get::<_, bool>(0),
        )
        .map_err(sql_error)?
    {
        Ok(())
    } else {
        Err("库的目录已变更，请重新扫描".into())
    }
}

pub(super) fn walk(
    db: &mut Connection,
    job: &Job,
    id: i64,
    plan: store::Plan,
    scope: Option<Node>,
    mut page: impl FnMut(&Node, u64) -> Res<Page>,
) -> Res<()> {
    let (rev, roots, mode, online, rules) = plan;
    let metrics = job.metrics();
    let mut fetch_page = |parent: &Node, cursor: u64| -> Res<Page> {
        let started = Instant::now();
        let result = page(parent, cursor);
        let elapsed = started.elapsed();
        match &result {
            Ok(batch) => metrics.observe_scan_page(Some(batch.nodes.len()), elapsed, None),
            Err(error) => metrics.observe_scan_page(None, elapsed, Some(error)),
        }
        result
    };
    // 重叠根按各自规则建立成员，但同一轮不必反复拉相同目录。
    let mut shared = HashMap::<(String, String, u64), Page>::new();
    let mut budget = if roots.len() > 1 { 4096usize } else { 0 };
    for root in roots {
        if scope.as_ref().is_some_and(|n| !same(n, &root)) {
            continue;
        }
        job.check()?;
        let rid: i64 = db
            .query_row(
                "SELECT id FROM root WHERE lib=? AND source=? AND raw=?",
                params![id, root.source, root.raw],
                |r| r.get(0),
            )
            .map_err(sql_error)?;
        db.execute("INSERT INTO epoch DEFAULT VALUES", [])
            .map_err(sql_error)?;
        let epoch = db.last_insert_rowid();
        db.execute("DELETE FROM epoch WHERE id=?", [epoch])
            .map_err(sql_error)?;
        let mut queue = VecDeque::from([(root, mode.clone(), true, None::<(String, String)>)]);
        let mut visited = HashSet::new();
        let mut observed = false;
        while let Some((parent, mut kind, mut allow, ancestor)) = queue.pop_front() {
            if !visited.insert(parent.raw.clone()) {
                return Err("检测到重复目录，本次不清理旧内容".into());
            }
            if visited.len() > 200_000 {
                return Err("目录数量过多，请分目录建库".into());
            }
            let mut recursive = true;
            if let Some(rule) = rules
                .iter()
                .find(|r| r["node"]["raw"] == parent.raw && r["node"]["source"] == parent.source)
            {
                if rule["excluded"] == true {
                    continue;
                }
                if let Some(m) = rule["mode"].as_str() {
                    kind = m.to_owned();
                }
                allow &= rule["private"] != true
                    && (rule["online"] != false || ancestor.is_none() && !online)
                    && kind != "home";
                recursive = rule["recursive"] != false;
            }
            let mut cursor = 0;
            let mut first_ids = HashSet::new();
            loop {
                job.check()?;
                verify(db, id, rev)?;
                let batch = if budget == 0 && shared.is_empty() {
                    fetch_page(&parent, cursor)?
                } else {
                    let key = (parent.source.clone(), parent.raw.clone(), cursor);
                    if let Some(cached) = shared.get(&key) {
                        Page { nodes: cached.nodes.clone(), next: cached.next }
                    } else {
                        let fetched = fetch_page(&parent, cursor)?;
                        if !fetched.nodes.is_empty() && fetched.nodes.len() <= budget {
                            budget -= fetched.nodes.len();
                            shared.insert(key, Page { nodes: fetched.nodes.clone(), next: fetched.next });
                        }
                        fetched
                    }
                };
                job.check()?;
                if let Some(first) = batch.nodes.first() {
                    if !first_ids.insert(first.raw.clone()) {
                        return Err("网盘重复返回同一页，已停止更新".into());
                    }
                } else if batch.next.is_some()
                    || cursor != 0
                    || db
                        .query_row(
                            "SELECT EXISTS(SELECT 1 FROM member WHERE root=? AND parent=?)",
                            params![rid, parent.raw],
                            |row| row.get::<_, bool>(0),
                        )
                        .map_err(sql_error)?
                {
                    return Err("网盘返回异常空页，保留原有条目".into());
                }
                if batch.next.is_some_and(|n| n <= cursor) || first_ids.len() > 100_000 {
                    return Err("分页异常，已停止更新".into());
                }
                let db_started = Instant::now();
                let sidecar_count = batch
                    .nodes
                    .iter()
                    .filter(|n| matches!(n.kind.as_str(), "nfo" | "image"))
                    .count();
                let tx = db
                    .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
                    .map_err(sql_error)?;
                verify(&tx, id, rev)?;
                sidecar::record(&tx, rid, &parent, epoch, &batch.nodes)?;
                let mut count = 0;
                for n in batch.nodes {
                    if n.kind == "folder" && recursive {
                        if queue.len() >= 100_000 {
                            return Err("待扫描目录过多，请缩小范围".into());
                        }
                        queue.push_back((
                            n,
                            kind.clone(),
                            allow,
                            Some((parent.raw.clone(), parent.name.clone())),
                        ));
                    } else if n.kind == "video" && !metadata::extra(&n.name) {
                        let parse_started = Instant::now();
                        let hint = metadata::classify(
                            &n,
                            &parent,
                            ancestor.as_ref().map(|v| v.1.as_str()),
                            &kind,
                        );
                        metrics.observe_scan_parse(parse_started.elapsed());
                        let (title, category, season, episode, year, tmdb_id) = (
                            hint.title,
                            hint.kind,
                            hint.season,
                            hint.episode,
                            hint.year,
                            hint.tmdb,
                        );
                        let series = if category == "tv" && episode.is_some() && season.is_some() {
                            let group = if hint.season_dir {
                                ancestor.as_ref().map(|v| &v.0).unwrap_or(&parent.raw)
                            } else {
                                &parent.raw
                            };
                            Some(json!([n.source, group, title, year, tmdb_id]).to_string())
                        } else {
                            None
                        };
                        let asset: i64 = tx
                            .prepare_cached(
                                "INSERT INTO asset(source,raw,node) VALUES(?,?,?)
                             ON CONFLICT(source,raw) DO UPDATE SET node=excluded.node RETURNING id",
                            )
                            .map_err(sql_error)?
                            .query_row(
                                params![
                                    n.source,
                                    n.raw,
                                    serde_json::to_string(&n).map_err(|e| e.to_string())?
                                ],
                                |r| r.get(0),
                            )
                            .map_err(sql_error)?;
                        // 改名或移动到另一个明确作品时，撤销本库旧的自动资料；
                        // 人工匹配和独立海报锁都不能被扫描覆盖。
                        tx.prepare_cached("UPDATE catalog_meta SET details='{}', state='pending',message='',
                            poster=CASE WHEN poster_locked THEN poster ELSE '' END
                            WHERE lib=?1 AND asset=?2 AND NOT EXISTS(
                                SELECT 1 FROM match_override WHERE lib=?1 AND asset=?2 AND title IS NOT NULL)
                            AND EXISTS(SELECT 1 FROM catalog_hint h JOIN member m USING(root,asset)
                                WHERE h.root=?3 AND h.asset=?2 AND (h.tmdb IS NOT ?4 OR h.conflict<>?5
                                OR m.kind<>?6 OR m.episode IS NOT ?7 OR m.season IS NOT ?8))")
                            .map_err(sql_error)?.execute(params![id,asset,rid,tmdb_id,hint.conflict,category,episode,season]).map_err(sql_error)?;
                        let explicit_id = tmdb_id.filter(|_| category == "movie");
                        if let Some(tmdb) = explicit_id {
                            tx.prepare_cached(
                                "INSERT INTO movie_identity(asset,tmdb) VALUES(?,?)
                                ON CONFLICT(asset) DO UPDATE SET tmdb=excluded.tmdb",
                            )
                            .map_err(sql_error)?
                            .execute([asset, tmdb])
                            .map_err(sql_error)?;
                        } else if category != "home" {
                            tx.prepare_cached("DELETE FROM movie_identity WHERE asset=?")
                                .map_err(sql_error)?
                                .execute([asset])
                                .map_err(sql_error)?;
                        }
                        tx.prepare_cached(
                            "INSERT INTO member(root,asset,title,kind,season,episode,series,parent,added,seen,online)
                             VALUES(?,?,?,?,?,?,?,?,unixepoch(),?,?)
                             ON CONFLICT(root,asset) DO UPDATE SET
                               title=excluded.title,kind=excluded.kind,season=excluded.season,
                               episode=excluded.episode,series=excluded.series,parent=excluded.parent,
                               seen=excluded.seen,missing=0,online=excluded.online,
                               details=CASE WHEN member.title=excluded.title AND member.kind=excluded.kind
                                 AND member.series IS excluded.series AND excluded.online THEN member.details ELSE '{}' END,
                               poster=CASE WHEN member.title=excluded.title AND member.kind=excluded.kind
                                 AND member.series IS excluded.series AND excluded.online THEN member.poster ELSE '' END"
                        ).map_err(sql_error)?.execute(params![rid,asset,title,category,season,episode,
                            series,parent.raw,epoch,allow]).map_err(sql_error)?;
                        tx.prepare_cached("INSERT INTO catalog_hint(root,asset,year,tmdb,alternate,conflict,ancestor)
                            VALUES(?,?,?,?,?,?,?) ON CONFLICT(root,asset) DO UPDATE SET year=excluded.year,
                            tmdb=excluded.tmdb,alternate=excluded.alternate,conflict=excluded.conflict,ancestor=excluded.ancestor")
                            .map_err(sql_error)?.execute(params![rid,asset,year,tmdb_id,hint.alternate,hint.conflict,ancestor.as_ref().filter(|_|hint.season_dir).map(|v|&v.0)]).map_err(sql_error)?;
                        count += 1;
                    }
                }
                job.check()?;
                tx.commit().map_err(sql_error)?;
                metrics.observe_scan_db_batch(db_started.elapsed());
                observed |= count > 0;
                job.files.fetch_add(count, Ordering::Relaxed);
                metrics.add_scan_videos(count);
                metrics.add_scan_sidecars(sidecar_count);
                match batch.next {
                    Some(next) => cursor = next,
                    None => break,
                }
            }
            job.dirs.fetch_add(1, Ordering::Relaxed);
            metrics.add_scan_directories(1);
        }
        job.check()?;
        let cleanup_started = Instant::now();
        let tx = db
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(sql_error)?;
        verify(&tx, id, rev)?;
        if !observed
            && tx
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM member WHERE root=?)",
                    [rid],
                    |r| r.get::<_, bool>(0),
                )
                .map_err(sql_error)?
        {
            return Err("未发现视频，保留上次索引，请检查权限或目录".into());
        }
        tx.execute(
            "DELETE FROM member WHERE root=? AND seen<>? AND missing=1",
            [rid, epoch],
        )
        .map_err(sql_error)?;
        tx.execute(
            "UPDATE member SET missing=1 WHERE root=? AND seen<>?",
            [rid, epoch],
        )
        .map_err(sql_error)?;
        tx.commit().map_err(sql_error)?;
        metrics.observe_scan_db_batch(cleanup_started.elapsed());
    }
    Ok(())
}
