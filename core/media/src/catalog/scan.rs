use super::*;
use crate::cloud::source::CloudScanSession;
use crate::metrics::TaskMetrics;
use std::collections::{HashMap, HashSet, VecDeque};
use std::time::Instant;
use std::sync::{
    atomic::{AtomicBool, AtomicUsize, Ordering},
    mpsc, Arc, Condvar, LazyLock, Mutex,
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
    pages: Mutex<AdaptivePageSize>,
}

struct ScanSession<'a> {
    job: &'a Job,
    sources: &'a [SourceConfig],
    providers: Mutex<HashMap<String, Arc<ScanProvider>>>,
}

impl<'a> ScanSession<'a> {
    fn new(job: &'a Job, sources: &'a [SourceConfig]) -> Self {
        Self {
            job,
            sources,
            providers: Mutex::new(HashMap::new()),
        }
    }

    fn provider(&self, source_id: &str) -> Res<Arc<ScanProvider>> {
        let mut providers = self
            .providers
            .lock()
            .map_err(|_| "扫描会话不可用".to_string())?;
        if let Some(provider) = providers.get(source_id) {
            return Ok(provider.clone());
        }
        let config = source(self.sources, source_id)?;
        let session = CloudScanSession::open(config)?;
        let pages = Mutex::new(AdaptivePageSize::new(session.max_page_limit()));
        let provider = Arc::new(ScanProvider { session, pages });
        providers.insert(source_id.to_owned(), provider.clone());
        Ok(provider)
    }

    fn page(
        &self,
        node: &Node,
        cursor: u64,
        sort: &str,
        descending: bool,
    ) -> Res<Page> {
        self.job.check()?;
        let provider = self.provider(&node.source)?;
        let limit = provider
            .pages
            .lock()
            .map_err(|_| "分页状态不可用".to_string())?
            .limit();
        self.job.metrics.observe_scan_page_limit(limit);
        let started = Instant::now();
        let result = provider
            .session
            .page(&node.raw, cursor, limit, sort, descending);
        let elapsed = started.elapsed();
        let now = Instant::now();
        let mut pages = provider
            .pages
            .lock()
            .map_err(|_| "分页状态不可用".to_string())?;
        match &result {
            Ok(page) => pages.on_success(page.nodes.len(), page.next.is_some(), elapsed, now),
            Err(error) => pages.on_error(error, now),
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
    pub(super) fn check(&self) -> Res<()> {
        if self.cancel.load(Ordering::Acquire) {
            Err("扫描已取消，已入库内容保留".into())
        } else {
            Ok(())
        }
    }
    #[cfg(test)]
    pub(super) fn cancel_for_test(&self) {
        self.cancel.store(true, Ordering::Release);
    }
}
type Jobs = HashMap<(String, i64), Arc<Job>>;
static JOBS: LazyLock<Mutex<Jobs>> = LazyLock::new(Default::default);

pub(super) fn now_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

#[derive(Clone, Debug)]
pub(super) struct StoredJob {
    pub(super) id: i64,
    pub(super) root_scope: String,
    pub(super) phase: String,
    pub(super) mode: String,
    pub(super) cursor: i64,
    pub(super) processed: i64,
    pub(super) succeeded: i64,
    pub(super) failed: i64,
    pub(super) next_allowed_at: i64,
    pub(super) state: String,
    pub(super) message: String,
}

fn load_job(db: &Connection, lib: i64) -> Res<Option<StoredJob>> {
    db.query_row(
        "SELECT id,root_scope,phase,mode,cursor_or_last_asset,processed,succeeded,failed,
         next_allowed_at,state,message FROM catalog_job WHERE lib=? ORDER BY id DESC LIMIT 1",
        [lib],
        |r| {
            Ok(StoredJob {
                id: r.get(0)?,
                root_scope: r.get(1)?,
                phase: r.get(2)?,
                mode: r.get(3)?,
                cursor: r.get(4)?,
                processed: r.get(5)?,
                succeeded: r.get(6)?,
                failed: r.get(7)?,
                next_allowed_at: r.get(8)?,
                state: r.get(9)?,
                message: r.get(10)?,
            })
        },
    )
    .optional()
    .map_err(sql_error)
}

fn scope_key(scope: Option<&Node>) -> String {
    scope
        .map(|node| format!("{}:{}", node.source, node.raw))
        .unwrap_or_default()
}

pub(super) fn prepare_job(
    db: &mut Connection,
    lib: i64,
    scope: Option<&Node>,
    mode: Option<scraping::Mode>,
    resume: bool,
    restart: bool,
) -> Res<StoredJob> {
    let now = now_secs();
    let phase = if mode.is_some() { "scrape" } else { "scan" };
    let mode_name = mode.map(|mode| mode.as_str().to_owned()).unwrap_or_default();
    let root_scope = scope_key(scope);
    if let Some(job) = load_job(db, lib)? {
        if job.state == "running" {
            // 进程内没有活动任务；说明上次应用退出时任务中断了。
            db.execute(
                "UPDATE catalog_job SET state='interrupted', message=?, updated_at=? WHERE id=?",
                params!["任务已中断，可继续或重新开始", now, job.id],
            )
            .map_err(sql_error)?;
        }
        let job = load_job(db, lib)?.unwrap_or(job);
        if matches!(job.state.as_str(), "paused" | "interrupted") {
            if restart {
                db.execute(
                    "UPDATE catalog_job SET state='cancelled', message=?, updated_at=? WHERE id=?",
                    params!["已重新开始", now, job.id],
                )
                .map_err(sql_error)?;
            } else {
                if job.next_allowed_at > now {
                    let remaining = job.next_allowed_at - now;
                    return Err(format!("任务冷却中，{remaining} 秒后可继续"));
                }
                let same_scope = job.root_scope == root_scope;
                let same_phase = job.phase == phase;
                let same_mode = job.mode == mode_name;
                if !resume && !(same_scope && same_phase && same_mode) {
                    return Err("已有未完成任务，请继续或重新开始".into());
                }
                db.execute(
                    "UPDATE catalog_job SET state='running', message='', updated_at=? WHERE id=?",
                    params![now, job.id],
                )
                .map_err(sql_error)?;
                return Ok(StoredJob {
                    state: "running".into(),
                    message: String::new(),
                    ..job
                });
            }
        }
    }
    db.execute(
        "DELETE FROM catalog_job WHERE lib=? AND state NOT IN ('running','paused','interrupted')",
        [lib],
    )
    .map_err(sql_error)?;
    db.execute(
        "INSERT INTO catalog_job(lib,root_scope,phase,mode,cursor_or_last_asset,processed,
         succeeded,failed,next_allowed_at,state,message,updated_at)
         VALUES(?,?,?,?,0,0,0,0,0,'running','',?)",
        params![lib, root_scope, phase, mode_name, now],
    )
    .map_err(sql_error)?;
    let id = db.last_insert_rowid();
    load_job(db, lib)?.ok_or_else(|| "无法读取任务状态".into()).map(|_| StoredJob {
        id,
        root_scope,
        phase: phase.to_owned(),
        mode: mode_name,
        cursor: 0,
        processed: 0,
        succeeded: 0,
        failed: 0,
        next_allowed_at: 0,
        state: "running".into(),
        message: String::new(),
    })
}

pub(super) fn active_job(db: &Connection, lib: i64) -> Res<Option<(i64, i64)>> {
    let Some(job) = load_job(db, lib)? else {
        return Ok(None);
    };
    if matches!(job.state.as_str(), "running" | "paused" | "interrupted") {
        Ok(Some((job.id, job.cursor)))
    } else {
        Ok(None)
    }
}

pub(super) fn mark_job_phase(db: &Connection, job_id: Option<i64>, phase: &str) -> Res<()> {
    if let Some(job_id) = job_id {
        db.execute(
            "UPDATE catalog_job SET phase=?, updated_at=? WHERE id=?",
            params![phase, now_secs(), job_id],
        )
        .map_err(sql_error)?;
    }
    Ok(())
}

pub(super) fn advance_job_cursor(
    db: &Connection,
    job_id: Option<i64>,
    cursor: i64,
) -> Res<()> {
    if let Some(job_id) = job_id {
        db.execute(
            "UPDATE catalog_job SET cursor_or_last_asset=?, updated_at=? WHERE id=?",
            params![cursor, now_secs(), job_id],
        )
        .map_err(sql_error)?;
    }
    Ok(())
}

fn reset_running_artwork(db: &Connection, job_id: i64) -> Res<()> {
    let lib: Option<i64> = db
        .query_row("SELECT lib FROM catalog_job WHERE id=?", [job_id], |r| r.get(0))
        .optional()
        .map_err(sql_error)?;
    if let Some(lib) = lib {
        db.execute(
            "UPDATE catalog_meta SET artwork_state='pending' WHERE lib=? AND artwork_state='running'",
            [lib],
        )
        .map_err(sql_error)?;
    }
    Ok(())
}

pub(super) fn persist_pause(
    db: &Connection,
    job_id: Option<i64>,
    message: &str,
    next_allowed_at: i64,
) -> Res<()> {
    if let Some(job_id) = job_id {
        db.execute(
            "UPDATE catalog_job SET state='paused', message=?, next_allowed_at=?, updated_at=? WHERE id=?",
            params![message, next_allowed_at, now_secs(), job_id],
        )
        .map_err(sql_error)?;
        reset_running_artwork(db, job_id)?;
    }
    Ok(())
}

pub(super) fn finalize_job(db: &mut Connection, job_id: i64, result: &Res<String>) -> Res<()> {
    let now = now_secs();
    match result {
        Ok(message) => db
            .execute(
                "UPDATE catalog_job SET state='done', message=?, next_allowed_at=0, updated_at=? WHERE id=?",
                params![message, now, job_id],
            )
            .map_err(sql_error)?,
        Err(error) if error.starts_with("已暂停") => db
            .execute(
                "UPDATE catalog_job SET state='paused', message=?, updated_at=? WHERE id=?",
                params![error, now, job_id],
            )
            .map_err(sql_error)?,
        Err(error) if error.contains("取消") => db
            .execute(
                "UPDATE catalog_job SET state='cancelled', message=?, next_allowed_at=0, updated_at=? WHERE id=?",
                params![error, now, job_id],
            )
            .map_err(sql_error)?,
        Err(error)
            if error.contains("429")
                || error.contains("RATE_LIMITED")
                || error.contains("RISK_CONTROL") =>
        {
            let wait = RATE_LIMIT_COOLDOWN.as_secs() as i64;
            let next = now + wait;
            let message = format!("{error}，约 {wait} 秒后可继续");
            db.execute(
                "UPDATE catalog_job SET state='paused', message=?, next_allowed_at=CASE WHEN next_allowed_at>? THEN next_allowed_at ELSE ? END, updated_at=? WHERE id=?",
                params![message, now, next, now, job_id],
            )
            .map_err(sql_error)?
        }
        Err(error) if error.contains("401") || error.contains("403") || error.contains("API Key") => {
            db.execute(
                "UPDATE catalog_job SET state='paused', message=?, next_allowed_at=0, updated_at=? WHERE id=?",
                params![error, now, job_id],
            )
            .map_err(sql_error)?
        }
        Err(error) => db
            .execute(
                "UPDATE catalog_job SET state='failed', message=?, next_allowed_at=0, updated_at=? WHERE id=?",
                params![error, now, job_id],
            )
            .map_err(sql_error)?,
    };
    // 正常完成也复位一次：阶段 B 已提交、阶段 C 因 revision 变化跳过最终写入时，
    // 会残留 artwork_state='running'，复位后 UI 不会恒显「图片处理中」。
    reset_running_artwork(db, job_id)?;
    Ok(())
}

pub(super) fn status(dir: &str, id: i64, cancel: bool) -> Res<Value> {
    let live = {
        let jobs = JOBS.lock().map_err(|_| "任务状态不可用")?;
        let live = jobs.get(&(dir.to_owned(), id)).cloned();
        if let Some(job) = &live {
            if cancel {
                job.cancel.store(true, Ordering::Release);
            }
        }
        live
    };
    if let Some(job) = live {
        let result = job.result.lock().map_err(|_| "无法读取任务状态")?;
        let running = result.is_none();
        let message = result
            .as_deref()
            .unwrap_or(if job.cancel.load(Ordering::Acquire) {
                "正在停止"
            } else if job.phase.load(Ordering::Acquire) {
                "正在刮削"
            } else {
                "等待或扫描中"
            })
            .to_owned();
        drop(result);
        let mut payload = json!({
            "running": running,
            "message": message,
            "files": job.files.load(Ordering::Relaxed),
            "dirs": job.dirs.load(Ordering::Relaxed),
            "scraped": job.scraped.load(Ordering::Relaxed),
            "metrics": job.metrics.snapshot(),
            "jobState": if running { "running" } else { "done" },
            "resumable": false
        });
        if !running {
            if let Ok(db) = open(dir) {
                if let Ok(Some(stored)) = load_job(&db, id) {
                    if let Some(object) = payload.as_object_mut() {
                        object.insert("jobState".into(), json!(stored.state));
                        object.insert("phase".into(), json!(stored.phase));
                        object.insert(
                            "resumable".into(),
                            json!(matches!(stored.state.as_str(), "paused" | "interrupted")),
                        );
                        object.insert("nextAllowedAt".into(), json!(stored.next_allowed_at));
                        object.insert("processed".into(), json!(stored.processed));
                        object.insert("succeeded".into(), json!(stored.succeeded));
                        object.insert("failed".into(), json!(stored.failed));
                    }
                }
            }
        }
        return Ok(payload);
    }
    let Ok(db) = open(dir) else {
        return Ok(json!({"running":false,"message":"","files":0,"dirs":0}));
    };
    let Some(mut job) = load_job(&db, id)? else {
        return Ok(json!({"running":false,"message":"","files":0,"dirs":0,"jobState":"none","resumable":false}));
    };
    if job.state == "running" {
        job.state = "interrupted".into();
        job.message = "任务已中断，可继续或重新开始".into();
        db.execute(
            "UPDATE catalog_job SET state='interrupted', message=?, updated_at=? WHERE id=?",
            params![job.message, now_secs(), job.id],
        )
        .map_err(sql_error)?;
    }
    if cancel && matches!(job.state.as_str(), "paused" | "interrupted") {
        job.state = "cancelled".into();
        job.message = "任务已取消，已入库内容保留".into();
        db.execute(
            "UPDATE catalog_job SET state='cancelled', message=?, next_allowed_at=0, updated_at=? WHERE id=?",
            params![job.message, now_secs(), job.id],
        )
        .map_err(sql_error)?;
    }
    let resumable = matches!(job.state.as_str(), "paused" | "interrupted");
    Ok(json!({
        "running": false,
        "message": job.message,
        "files": 0,
        "dirs": 0,
        "scraped": job.processed,
        "jobState": job.state,
        "phase": job.phase,
        "resumable": resumable,
        "nextAllowedAt": job.next_allowed_at,
        "processed": job.processed,
        "succeeded": job.succeeded,
        "failed": job.failed
    }))
}

pub(super) fn start(
    req: Request,
    id: i64,
    plan: store::Plan,
    mode: Option<scraping::Mode>,
    initial: bool,
    scope: Option<Node>,
    resume: bool,
    restart: bool,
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
    let mut db = open(&req.dir)?;
    let stored = prepare_job(&mut db, id, scope.as_ref(), mode, resume, restart)?;
    let job_row_id = stored.id;
    drop(db);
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
    jobs.insert(key.clone(), job.clone());
    let enqueued = WORKER.try_send(Box::new(move || {
        let mut result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let mut db = open(&req.dir)?;
            let rev = plan.0;
            let online = plan.3;
            let prefs = scraping::effective(&db, id, &req.prefs)?;
            if mode.is_none() {
                let session = ScanSession::new(work.as_ref(), &req.sources);
                walk(&mut db, &work, id, plan, scope.clone(), |node, cursor| {
                    session.page(&node, cursor, "name", false)
                })?;
                // 扫描页结束后立即释放云端 client 和连接池，再进入刮削。
                drop(session);
                mark_job_phase(&db, Some(job_row_id), "scrape")?;
                if !online || !initial && prefs["autoAdded"] == false {
                    return Ok("扫描完成".into());
                }
            } else {
                mark_job_phase(&db, Some(job_row_id), "scrape")?;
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
        if let Ok(mut db) = open(&req.dir) {
            if let Err(error) = finalize_job(&mut db, job_row_id, &result) {
                if result.is_ok() {
                    result = Err(error);
                }
            }
        }
        crate::sync::catalog_sync::mark_dirty(std::path::Path::new(&req.dir), "scan");
        if let Ok(mut message) = work.result.lock() {
            *message = Some(result.unwrap_or_else(|e| e));
        }
    }));
    if enqueued.is_err() {
        jobs.remove(&key);
        return Err("扫描队列已满，请稍后重试".into());
    }
    drop(jobs);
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

const SCAN_DIR_WORKERS: usize = 2;

struct DirTask {
    parent: Node,
    kind: String,
    allow: bool,
    ancestor: Option<(String, String)>,
    recursive: bool,
}

enum WorkerEvent {
    Page {
        task: Arc<DirTask>,
        cursor: u64,
        batch: Page,
    },
    Done,
    Error(String),
}

struct DirQueueState {
    tasks: VecDeque<Arc<DirTask>>,
    closed: bool,
}

struct DirQueue {
    state: Mutex<DirQueueState>,
    ready: Condvar,
}

impl DirQueue {
    fn new() -> Self {
        Self {
            state: Mutex::new(DirQueueState {
                tasks: VecDeque::new(),
                closed: false,
            }),
            ready: Condvar::new(),
        }
    }

    fn push(&self, task: Arc<DirTask>) -> Res<()> {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if state.tasks.len() >= 100_000 {
            return Err("待扫描目录过多，请缩小范围".into());
        }
        state.tasks.push_back(task);
        self.ready.notify_one();
        Ok(())
    }

    fn pop(&self) -> Option<Arc<DirTask>> {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        loop {
            if let Some(task) = state.tasks.pop_front() {
                return Some(task);
            }
            if state.closed {
                return None;
            }
            state = self
                .ready
                .wait(state)
                .unwrap_or_else(|poisoned| poisoned.into_inner());
        }
    }

    fn close(&self) {
        let mut state = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state.closed = true;
        self.ready.notify_all();
    }
}

struct SharedPages {
    pages: HashMap<(String, String, u64), Page>,
    budget: usize,
}

fn prepare_dir_task(
    node: Node,
    inherited_kind: String,
    inherited_allow: bool,
    ancestor: Option<(String, String)>,
    rules: &[Value],
    online: bool,
) -> Option<DirTask> {
    let mut kind = inherited_kind;
    let mut allow = inherited_allow;
    let mut recursive = true;
    if let Some(rule) = rules
        .iter()
        .find(|r| r["node"]["raw"] == node.raw && r["node"]["source"] == node.source)
    {
        if rule["excluded"] == true {
            return None;
        }
        if let Some(m) = rule["mode"].as_str() {
            kind = m.to_owned();
        }
        allow &= rule["private"] != true
            && (rule["online"] != false || ancestor.is_none() && !online)
            && kind != "home";
        recursive = rule["recursive"] != false;
    }
    Some(DirTask {
        parent: node,
        kind,
        allow,
        ancestor,
        recursive,
    })
}

fn worker_fetch(
    page: &(impl Fn(&Node, u64) -> Res<Page> + Sync),
    task: &DirTask,
    cursor: u64,
    shared: Option<&Mutex<SharedPages>>,
    metrics: &TaskMetrics,
) -> Res<Page> {
    if let Some(shared) = shared {
        let key = (task.parent.source.clone(), task.parent.raw.clone(), cursor);
        let cached = shared
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .pages
            .get(&key)
            .map(|page| Page {
                nodes: page.nodes.clone(),
                next: page.next,
            });
        if let Some(page) = cached {
            return Ok(page);
        }
        let started = Instant::now();
        let result = page(&task.parent, cursor);
        let elapsed = started.elapsed();
        match &result {
            Ok(batch) => metrics.observe_scan_page(Some(batch.nodes.len()), elapsed, None),
            Err(error) => metrics.observe_scan_page(None, elapsed, Some(error)),
        }
        let fetched = result?;
        if !fetched.nodes.is_empty() {
            let mut shared = shared
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if !shared.pages.contains_key(&key) && fetched.nodes.len() <= shared.budget {
                shared.budget -= fetched.nodes.len();
                shared.pages.insert(
                    key,
                    Page {
                        nodes: fetched.nodes.clone(),
                        next: fetched.next,
                    },
                );
            }
        }
        Ok(fetched)
    } else {
        let started = Instant::now();
        let result = page(&task.parent, cursor);
        let elapsed = started.elapsed();
        match &result {
            Ok(batch) => metrics.observe_scan_page(Some(batch.nodes.len()), elapsed, None),
            Err(error) => metrics.observe_scan_page(None, elapsed, Some(error)),
        }
        result
    }
}

fn scan_worker(
    queue: &DirQueue,
    stop: &AtomicBool,
    job: &Job,
    page: &(impl Fn(&Node, u64) -> Res<Page> + Sync),
    shared: Option<&Mutex<SharedPages>>,
    metrics: &TaskMetrics,
    tx: &mpsc::SyncSender<WorkerEvent>,
) {
    while let Some(task) = queue.pop() {
        if stop.load(Ordering::Acquire) {
            return;
        }
        if let Err(error) = job.check() {
            let _ = tx.send(WorkerEvent::Error(error));
            return;
        }
        let mut cursor = 0;
        let mut first_ids = HashSet::new();
        loop {
            if stop.load(Ordering::Acquire) {
                return;
            }
            if let Err(error) = job.check() {
                let _ = tx.send(WorkerEvent::Error(error));
                return;
            }
            let batch = match worker_fetch(page, &task, cursor, shared, metrics) {
                Ok(batch) => batch,
                Err(error) => {
                    let _ = tx.send(WorkerEvent::Error(error));
                    return;
                }
            };
            if let Some(first) = batch.nodes.first() {
                if !first_ids.insert(first.raw.clone()) {
                    let _ = tx.send(WorkerEvent::Error(
                        "网盘重复返回同一页，已停止更新".into(),
                    ));
                    return;
                }
            }
            if batch.next.is_some_and(|next| next <= cursor) || first_ids.len() > 100_000 {
                if batch.nodes.is_empty() {
                    let _ = tx.send(WorkerEvent::Page {
                        task: task.clone(),
                        cursor,
                        batch,
                    });
                } else {
                    let _ = tx.send(WorkerEvent::Error("分页异常，已停止更新".into()));
                }
                return;
            }
            let next = batch.next;
            if tx
                .send(WorkerEvent::Page {
                    task: task.clone(),
                    cursor,
                    batch,
                })
                .is_err()
            {
                return;
            }
            match next {
                Some(next) => cursor = next,
                None => break,
            }
        }
        if stop.load(Ordering::Acquire) || tx.send(WorkerEvent::Done).is_err() {
            return;
        }
    }
}

pub(super) fn walk(
    db: &mut Connection,
    job: &Job,
    id: i64,
    plan: store::Plan,
    scope: Option<Node>,
    page: impl Fn(&Node, u64) -> Res<Page> + Send + Sync,
) -> Res<()> {
    walk_with_workers(db, job, id, plan, scope, SCAN_DIR_WORKERS, page)
}

pub(super) fn walk_with_workers(
    db: &mut Connection,
    job: &Job,
    id: i64,
    plan: store::Plan,
    scope: Option<Node>,
    workers: usize,
    page: impl Fn(&Node, u64) -> Res<Page> + Send + Sync,
) -> Res<()> {
    let (rev, roots, mode, online, rules) = plan;
    let metrics = job.metrics();
    let has_shared = roots.len() > 1;
    let shared = has_shared.then(|| {
        Mutex::new(SharedPages {
            pages: HashMap::new(),
            budget: 4096,
        })
    });
    for root in roots {
        if scope.as_ref().is_some_and(|n| !same(n, &root)) {
            continue;
        }
        job.check()?;
        verify(db, id, rev)?;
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
        let mut visited = HashSet::new();
        visited.insert(root.raw.clone());
        let root_task = prepare_dir_task(root, mode.clone(), true, None, &rules, online);
        let mut observed = false;
        if let Some(root_task) = root_task {
            let queue = DirQueue::new();
            queue.push(Arc::new(root_task))?;
            let stop = AtomicBool::new(false);
            let worker_count = if has_shared {
                1
            } else {
                workers.clamp(1, SCAN_DIR_WORKERS)
            };
            let (tx, rx) = mpsc::sync_channel::<WorkerEvent>(16);
            let mut outstanding = 1usize;
            let result: Res<()> = std::thread::scope(|threads| {
                for _ in 0..worker_count {
                    let tx = tx.clone();
                    let queue = &queue;
                    let stop = &stop;
                    let page = &page;
                    let shared = shared.as_ref();
                    let metrics = &metrics;
                    threads.spawn(move || {
                        scan_worker(queue, stop, job, page, shared, metrics, &tx)
                    });
                }
                drop(tx);
                let mut result: Res<()> = Ok(());
                while result.is_ok() && outstanding > 0 {
                    match rx.recv() {
                        Ok(WorkerEvent::Done) => {
                            outstanding -= 1;
                            job.dirs.fetch_add(1, Ordering::Relaxed);
                            metrics.add_scan_directories(1);
                        }
                        Ok(WorkerEvent::Error(error)) => {
                            result = Err(error);
                        }
                        Ok(WorkerEvent::Page { task, cursor, batch }) => {
                            let page_result: Res<()> = (|| {
                                job.check()?;
                                verify(db, id, rev)?;
                                if batch.nodes.is_empty()
                                    && (batch.next.is_some()
                                        || cursor != 0
                                        || db
                                            .query_row(
                                                "SELECT EXISTS(SELECT 1 FROM member WHERE root=? AND parent=?)",
                                                params![rid, task.parent.raw],
                                                |row| row.get::<_, bool>(0),
                                            )
                                            .map_err(sql_error)?)
                                {
                                    return Err("网盘返回异常空页，保留原有条目".into());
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
                                sidecar::record(&tx, rid, &task.parent, epoch, &batch.nodes)?;
                                let mut count = 0;
                                for n in batch.nodes {
                                    if n.kind == "folder" && task.recursive {
                                        if !visited.insert(n.raw.clone()) {
                                            return Err("检测到重复目录，本次不清理旧内容".into());
                                        }
                                        if visited.len() > 200_000 {
                                            return Err("目录数量过多，请分目录建库".into());
                                        }
                                        let child = prepare_dir_task(
                                            n,
                                            task.kind.clone(),
                                            task.allow,
                                            Some((task.parent.raw.clone(), task.parent.name.clone())),
                                            &rules,
                                            online,
                                        );
                                        if let Some(child) = child {
                                            queue.push(Arc::new(child))?;
                                            outstanding += 1;
                                        }
                                    } else if n.kind == "video" && !metadata::extra(&n.name) {
                                        let unchanged = tx
                                            .query_row(
                                                "SELECT a.id,a.node,m.parent,m.online,h.asset IS NOT NULL
                                                 FROM asset a
                                                 LEFT JOIN member m ON m.root=?1 AND m.asset=a.id
                                                 LEFT JOIN catalog_hint h ON h.root=?1 AND h.asset=a.id
                                                 WHERE a.source=?2 AND a.raw=?3",
                                                params![rid, &n.source, &n.raw],
                                                |r| {
                                                    Ok((
                                                        r.get::<_, i64>(0)?,
                                                        r.get::<_, String>(1)?,
                                                        r.get::<_, Option<String>>(2)?,
                                                        r.get::<_, Option<bool>>(3)?,
                                                        r.get::<_, bool>(4)?,
                                                    ))
                                                },
                                            )
                                            .optional()
                                            .map_err(sql_error)?
                                            .and_then(|(asset, node, parent, online, has_hint)| {
                                                if has_hint
                                                    && parent.as_deref() == Some(task.parent.raw.as_str())
                                                    && online == Some(task.allow)
                                                {
                                                    let old: Node =
                                                        serde_json::from_str(&node).ok()?;
                                                    (old.source == n.source
                                                        && old.raw == n.raw
                                                        && old.kind == n.kind
                                                        && old.name == n.name
                                                        && old.size == n.size
                                                        && old.modified == n.modified)
                                                        .then_some(asset)
                                                } else {
                                                    None
                                                }
                                            });
                                        if let Some(asset) = unchanged {
                                            tx.prepare_cached(
                                                "UPDATE member SET seen=?1,missing=0 WHERE root=?2 AND asset=?3",
                                            )
                                            .map_err(sql_error)?
                                            .execute(params![epoch, rid, asset])
                                            .map_err(sql_error)?;
                                            count += 1;
                                            continue;
                                        }
                                        let parse_started = Instant::now();
                                        let hint = metadata::classify(
                                            &n,
                                            &task.parent,
                                            task.ancestor.as_ref().map(|v| v.1.as_str()),
                                            &task.kind,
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
                                        let series = if category == "tv"
                                            && episode.is_some()
                                            && season.is_some()
                                        {
                                            let group = if hint.season_dir {
                                                task.ancestor
                                                    .as_ref()
                                                    .map(|v| &v.0)
                                                    .unwrap_or(&task.parent.raw)
                                            } else {
                                                &task.parent.raw
                                            };
                                            Some(
                                                json!([n.source, group, title, year, tmdb_id])
                                                    .to_string(),
                                            )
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
                                                    serde_json::to_string(&n)
                                                        .map_err(|e| e.to_string())?
                                                ],
                                                |r| r.get(0),
                                            )
                                            .map_err(sql_error)?;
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
                                            tx.prepare_cached(
                                                "DELETE FROM movie_identity WHERE asset=?",
                                            )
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
                                            series,task.parent.raw,epoch,task.allow]).map_err(sql_error)?;
                                        tx.prepare_cached("INSERT INTO catalog_hint(root,asset,year,tmdb,alternate,conflict,ancestor)
                                            VALUES(?,?,?,?,?,?,?) ON CONFLICT(root,asset) DO UPDATE SET year=excluded.year,
                                            tmdb=excluded.tmdb,alternate=excluded.alternate,conflict=excluded.conflict,ancestor=excluded.ancestor")
                                            .map_err(sql_error)?.execute(params![rid,asset,year,tmdb_id,hint.alternate,hint.conflict,task.ancestor.as_ref().filter(|_|hint.season_dir).map(|v|&v.0)]).map_err(sql_error)?;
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
                                job.check()?;
                                verify(db, id, rev)?;
                                Ok(())
                            })();
                            if let Err(error) = page_result {
                                result = Err(error);
                            }
                        }
                        Err(_) => {
                            if outstanding > 0 {
                                result = Err("扫描异常终止，请重试".into());
                            }
                        }
                    }
                }
                if result.is_err() {
                    stop.store(true, Ordering::Release);
                    queue.close();
                    while rx.recv().is_ok() {}
                } else {
                    queue.close();
                }
                result
            });
            result?;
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
