use super::*;

pub(super) fn init(db: &Connection) -> Res<()> {
    db.execute_batch(
        "CREATE TABLE IF NOT EXISTS shortcut(
        id INTEGER PRIMARY KEY, source TEXT NOT NULL, raw TEXT NOT NULL, node TEXT NOT NULL,
        name TEXT NOT NULL, rank INTEGER NOT NULL, hidden INTEGER DEFAULT 0, UNIQUE(source,raw));
    CREATE TABLE IF NOT EXISTS library(
        id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, mode TEXT NOT NULL,
        online INTEGER NOT NULL, revision INTEGER NOT NULL DEFAULT 1, rules TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS root(
        id INTEGER PRIMARY KEY, lib INTEGER NOT NULL REFERENCES library ON DELETE CASCADE,
        source TEXT NOT NULL, raw TEXT NOT NULL, node TEXT NOT NULL, UNIQUE(lib,source,raw));
    CREATE TABLE IF NOT EXISTS asset(
        id INTEGER PRIMARY KEY, source TEXT NOT NULL, raw TEXT NOT NULL, node TEXT NOT NULL,
        UNIQUE(source,raw));
    CREATE TABLE IF NOT EXISTS member(
        root INTEGER NOT NULL REFERENCES root ON DELETE CASCADE,
        asset INTEGER NOT NULL REFERENCES asset, title TEXT NOT NULL, kind TEXT NOT NULL,
        season INTEGER, episode INTEGER, series TEXT, parent TEXT NOT NULL,
        poster TEXT NOT NULL DEFAULT '', details TEXT NOT NULL DEFAULT '{}', added INTEGER NOT NULL,
        seen INTEGER NOT NULL, missing INTEGER NOT NULL DEFAULT 0, online INTEGER NOT NULL,
        PRIMARY KEY(root,asset));
    CREATE INDEX IF NOT EXISTS member_parent ON member(root,parent);
    CREATE INDEX IF NOT EXISTS member_by_asset ON member(asset,root);
    CREATE INDEX IF NOT EXISTS member_active ON member(root,asset) WHERE missing=0;
    CREATE INDEX IF NOT EXISTS member_series ON member(root,series,season,episode);
    CREATE TABLE IF NOT EXISTS movie_identity(
        asset INTEGER PRIMARY KEY REFERENCES asset ON DELETE CASCADE, tmdb INTEGER NOT NULL CHECK(tmdb>0));
    CREATE TABLE IF NOT EXISTS match_override(
        lib INTEGER NOT NULL REFERENCES library ON DELETE CASCADE,
        asset INTEGER NOT NULL REFERENCES asset, revision INTEGER NOT NULL,
        title TEXT, kind TEXT, tmdb INTEGER,
        PRIMARY KEY(lib,asset));
    CREATE TABLE IF NOT EXISTS catalog_hint(
        root INTEGER NOT NULL,asset INTEGER NOT NULL,year INTEGER,tmdb INTEGER,alternate TEXT,
        conflict INTEGER NOT NULL,ancestor TEXT,PRIMARY KEY(root,asset),
        FOREIGN KEY(root,asset) REFERENCES member(root,asset) ON DELETE CASCADE);
    CREATE TABLE IF NOT EXISTS scrape_policy(
        lib INTEGER PRIMARY KEY REFERENCES library ON DELETE CASCADE,prefs TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS catalog_meta(
        lib INTEGER NOT NULL REFERENCES library ON DELETE CASCADE,asset INTEGER NOT NULL REFERENCES asset,
        details TEXT NOT NULL DEFAULT '{}',poster TEXT NOT NULL DEFAULT '',poster_locked INTEGER NOT NULL DEFAULT 0,
        state TEXT NOT NULL DEFAULT 'pending',message TEXT NOT NULL DEFAULT '',
        identity_state TEXT NOT NULL DEFAULT 'pending',artwork_state TEXT NOT NULL DEFAULT 'pending',
        PRIMARY KEY(lib,asset));
    CREATE TABLE IF NOT EXISTS catalog_job(
        id INTEGER PRIMARY KEY AUTOINCREMENT,lib INTEGER NOT NULL REFERENCES library ON DELETE CASCADE,
        root_scope TEXT NOT NULL DEFAULT '',phase TEXT NOT NULL,mode TEXT NOT NULL,
        cursor_or_last_asset INTEGER NOT NULL DEFAULT 0,processed INTEGER NOT NULL DEFAULT 0,
        succeeded INTEGER NOT NULL DEFAULT 0,failed INTEGER NOT NULL DEFAULT 0,
        next_allowed_at INTEGER NOT NULL DEFAULT 0,state TEXT NOT NULL DEFAULT 'pending',
        message TEXT NOT NULL DEFAULT '',updated_at INTEGER NOT NULL DEFAULT 0);
    CREATE INDEX IF NOT EXISTS catalog_job_lib ON catalog_job(lib,id DESC);
    CREATE TABLE IF NOT EXISTS epoch(id INTEGER PRIMARY KEY AUTOINCREMENT);",
    )
    .map_err(sql_error)?;
    sidecar::init(db)
}

pub(super) type Plan = (i64, Vec<Node>, String, bool, Vec<Value>);
fn decode(s: String) -> Res<Node> {
    serde_json::from_str(&s).map_err(|_| "目录记录损坏".into())
}
fn encode(n: &Node) -> Res<String> {
    serde_json::to_string(n).map_err(|e| e.to_string())
}

pub(super) fn plan(db: &Connection, id: i64) -> Res<Plan> {
    let (rev, mode, online, rules): (i64, String, bool, String) = db
        .query_row(
            "SELECT revision,mode,online,rules FROM library WHERE id=?",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()
        .map_err(sql_error)?
        .ok_or("媒体库已移除")?;
    let mut stmt = db
        .prepare("SELECT node FROM root WHERE lib=? ORDER BY id")
        .map_err(sql_error)?;
    let roots = stmt
        .query_map([id], |r| r.get(0))
        .map_err(sql_error)?
        .map(|r| decode(r.map_err(sql_error)?))
        .collect::<Res<Vec<_>>>()?;
    Ok((
        rev,
        roots,
        mode,
        online,
        serde_json::from_str(&rules).map_err(|_| "目录规则损坏")?,
    ))
}

fn home(db: &Connection) -> Res<Value> {
    let mut shortcuts = vec![];
    let mut stmt = db
        .prepare("SELECT id,name,hidden,node FROM shortcut ORDER BY rank,id")
        .map_err(sql_error)?;
    let mut rows = stmt.query([]).map_err(sql_error)?;
    while let Some(r) = rows.next().map_err(sql_error)? {
        shortcuts.push(json!({"id":r.get::<_,i64>(0).map_err(sql_error)?,"name":r.get::<_,String>(1).map_err(sql_error)?,"hidden":r.get::<_,bool>(2).map_err(sql_error)?,"node":decode(r.get(3).map_err(sql_error)?)?}));
    }
    let mut libraries = vec![];
    let mut stmt=db.prepare("SELECT id,name,
        (SELECT count(DISTINCT m.asset) FROM root r JOIN member m ON m.root=r.id WHERE r.lib=l.id AND m.missing=0),
        (SELECT count(*) FROM main.root WHERE lib=l.id) FROM library l ORDER BY id").map_err(sql_error)?;
    // 首页库卡拼贴同样要看 posterObject/backdropObject：同步到新设备的
    // 刮削元数据只带对象 ID，catalog_meta.poster 本来就是空的。
    let mut art = db.prepare("SELECT c.asset,c.poster,
        coalesce(json_extract(c.details,'$.backdrop'),''),
        nullif(json_extract(c.details,'$.posterObject.objectId'),''),
        nullif(json_extract(c.details,'$.backdropObject.objectId'),''),
        (SELECT m.kind FROM root r JOIN member m ON m.root=r.id
         WHERE r.lib=c.lib AND m.asset=c.asset AND m.missing=0
         ORDER BY m.missing,m.root LIMIT 1) kind,
        (SELECT r.source FROM root r JOIN member m ON m.root=r.id
         WHERE r.lib=c.lib AND m.asset=c.asset AND m.missing=0
         ORDER BY m.missing,m.root LIMIT 1) source
        FROM catalog_meta c
        WHERE c.lib=? AND (
            c.poster<>''
            OR coalesce(json_extract(c.details,'$.posterObject.objectId'),'')<>''
            OR coalesce(json_extract(c.details,'$.backdrop'),'')<>''
            OR coalesce(json_extract(c.details,'$.backdropObject.objectId'),'')<>''
        ) AND EXISTS (
            SELECT 1 FROM member m JOIN root r ON m.root=r.id
            WHERE m.asset=c.asset AND r.lib=c.lib AND m.missing=0)
        ORDER BY c.asset DESC LIMIT 24").map_err(sql_error)?;
    let mut rows = stmt.query([]).map_err(sql_error)?;
    while let Some(row) = rows.next().map_err(sql_error)? {
        let id: i64 = row.get(0).map_err(sql_error)?;
        let (_, roots, mode, online, rules) = plan(db, id)?;
        let partial = roots.len() < row.get::<_,usize>(3).map_err(sql_error)?;
        let mut posters = Vec::new();
        let mut artworks = Vec::new();
        let art_rows = art.query_map([id], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, Option<String>>(3)?,
                r.get::<_, Option<String>>(4)?,
                r.get::<_, String>(5)?,
                r.get::<_, Option<String>>(6)?,
            ))
        }).map_err(sql_error)?
            .collect::<rusqlite::Result<Vec<_>>>().map_err(sql_error)?;
        for (asset, poster, backdrop, poster_obj, backdrop_obj, kind, source) in art_rows {
            let Some(source) = source.filter(|source| !source.is_empty()) else { continue; };
            let poster_raw = if !poster.is_empty() {
                Some(poster)
            } else {
                poster_obj
                    .filter(|id| !id.is_empty())
                    .map(|id| format!("syncobj:{id}"))
            };
            let backdrop_raw = if !backdrop.is_empty() {
                Some(backdrop)
            } else {
                backdrop_obj
                    .filter(|id| !id.is_empty())
                    .map(|id| format!("syncobj:{id}"))
            };
            let poster_key = poster_raw
                .as_deref()
                .map(|raw| format!("{source}:{}", presentation::art_key(asset, raw, false)));
            let backdrop_key = backdrop_raw
                .as_deref()
                .map(|raw| format!("{source}:{}", presentation::art_key(asset, raw, true)));
            if poster_key.is_none() && backdrop_key.is_none() { continue; }
            if let Some(key) = &poster_key { posters.push(key.clone()); }
            artworks.push(json!({"kind":kind,"poster":poster_key,"backdrop":backdrop_key}));
        }
        let rules = if partial { Vec::new() } else { rules };
        libraries.push(json!({"id":id,"name":row.get::<_,String>(1).map_err(sql_error)?,"count":row.get::<_,i64>(2).map_err(sql_error)?,"roots":roots,"mode":mode,"online":online,"rules":rules,"partial":partial,"posters":posters,"artworks":artworks}));
    }
    Ok(json!({"shortcuts":shortcuts,"libraries":libraries}))
}

fn list(db: &Connection, id: i64, q: &Value) -> Res<Value> {
    let limit = q["limit"].as_i64().unwrap_or(60).clamp(1, 200);
    let offset = q["offset"].as_i64().unwrap_or(0).max(0);
    let search = q["search"].as_str().unwrap_or("").trim();
    let filter = q["filter"].as_str().unwrap_or("all");
    // kind/status 是筛选栏拆开后的新参数；旧调用方仍按 filter 传。
    let kind = q["kind"].as_str().unwrap_or(match filter {
        "movie" | "tv" => filter,
        _ => "all",
    });
    let status = q["status"].as_str().unwrap_or(match filter {
        "unmatched" | "failed" | "noPoster" => filter,
        _ => "all",
    });
    let group = q["group"].as_str().unwrap_or("");
    // 只按明确的电影 ID 合并，不用在线搜索的猜测结果。手工修改只作用于当前库。
    const RESOLVED: &str = "SELECT a.id,a.node,coalesce(o.title,json_extract(c.details,'$.title'),m.title) title,
        coalesce(o.kind,json_extract(c.details,'$.kind'),m.kind) kind,
        CASE
            WHEN coalesce(c.poster,'')<>'' THEN c.poster
            WHEN coalesce(json_extract(c.details,'$.posterObject.objectId'),'')<>'' THEN
                'syncobj:' || json_extract(c.details,'$.posterObject.objectId')
            WHEN coalesce(json_extract(c.details,'$.stillObject.objectId'),'')<>'' THEN
                'syncobj:' || json_extract(c.details,'$.stillObject.objectId')
            WHEN o.title IS NULL OR (o.kind=m.kind AND o.tmdb=i.tmdb) THEN
                CASE
                    WHEN coalesce(m.poster,'')<>'' THEN m.poster
                    WHEN coalesce(json_extract(m.details,'$.posterObject.objectId'),'')<>'' THEN
                        'syncobj:' || json_extract(m.details,'$.posterObject.objectId')
                    WHEN coalesce(json_extract(m.details,'$.stillObject.objectId'),'')<>'' THEN
                        'syncobj:' || json_extract(m.details,'$.stillObject.objectId')
                    ELSE ''
                END
            ELSE ''
        END poster,
        coalesce(c.details,CASE WHEN o.title IS NULL OR (o.kind=m.kind AND o.tmdb=i.tmdb) THEN m.details ELSE '{}' END) details,
        coalesce(c.poster_locked,0) poster_locked,coalesce(c.state,'pending') state,coalesce(c.message,'') message,
        m.season,m.episode,m.series,m.missing,m.added,m.root,
        CASE WHEN o.title IS NOT NULL THEN o.tmdb
             WHEN coalesce(h.conflict,0)=0 AND m.kind<>'home' THEN
              coalesce(nullif(cast(json_extract(c.details,'$.tmdbId') AS INTEGER),0),h.tmdb,
                  CASE WHEN m.kind='movie' THEN i.tmdb END) END tmdb,
        h.year hint_year,h.tmdb hint_tmdb,
        o.title IS NOT NULL locked,coalesce(o.revision,0) revision
    FROM root r JOIN member m ON m.root=r.id JOIN asset a ON a.id=m.asset
    LEFT JOIN match_override o ON o.lib=r.lib AND o.asset=m.asset
    LEFT JOIN movie_identity i ON i.asset=m.asset
    LEFT JOIN catalog_hint h ON h.root=m.root AND h.asset=m.asset
    LEFT JOIN catalog_meta c ON c.asset=m.asset AND c.lib=r.lib
    WHERE r.lib=?1";
    // 普通浏览先按轻量键分组，只为当前页读取完整资料和图片路径。
    // 管理筛选需要先确定每个文件的有效成员，再计算各状态计数。
    let resolved = format!("SELECT *,row_number() OVER (PARTITION BY id ORDER BY missing,root) preference FROM ({RESOLVED})");
    let items_sql = if q["browse"] == true && group.is_empty() && search.is_empty() && status == "all" {
        format!("WITH keys AS NOT MATERIALIZED (
            SELECT id,root,added,missing,locked,CASE
                WHEN kind IN ('movie','tv') AND tmdb IS NOT NULL THEN kind||':'||tmdb
                WHEN kind='tv' AND NOT locked THEN series END grouping
            FROM ({RESOLVED}) WHERE (?2='all' OR kind=?2)
        ), page AS MATERIALIZED (
            SELECT id,root,grouping,count(DISTINCT id) total,
                min(printf('%d%d%020d%020d',missing,NOT locked,id,root)) choice
            FROM keys GROUP BY coalesce(grouping,id)
            ORDER BY added DESC,id DESC LIMIT ?5 OFFSET ?6
        )
        SELECT v.node,v.title,v.kind,v.poster,v.season,v.episode,v.missing,p.grouping,p.total,
               v.details,v.id,v.revision,v.locked,v.tmdb,v.poster_locked,v.state,v.message,v.hint_year,v.hint_tmdb
        FROM page p CROSS JOIN ({RESOLVED}) v ON v.id=p.id AND v.root=p.root
        WHERE ?3='all' AND ?4='' AND ?7='' ORDER BY v.added DESC,v.id DESC")
    } else { format!(
        "WITH resolved AS ({resolved}), files AS (
            SELECT *, CASE
                WHEN kind='movie' AND tmdb IS NOT NULL THEN 'movie:'||tmdb
                WHEN kind='tv' AND tmdb IS NOT NULL THEN 'tv:'||tmdb
                WHEN kind='tv' AND NOT locked THEN series END grouping
            FROM resolved WHERE preference=1 AND (?2='all' OR kind=?2)
              AND (?3='all' OR (?3='unmatched' AND (kind='unknown' OR state IN ('unmatched','ambiguous')))
                OR (?3='failed' AND state='failed') OR (?3='noPoster' AND poster=''))
              AND (?4='' OR instr(lower(title),lower(?4)) OR instr(lower(json_extract(node,'$.name')),lower(?4))
                  OR instr(lower(json_extract(details,'$.originalTitle')),lower(?4)))
        ), cards AS (
            SELECT *,count(*) OVER card total,
                   row_number() OVER (card ORDER BY missing,locked DESC,id) representative
            FROM files WHERE ?7='' OR grouping=?7
            WINDOW card AS (PARTITION BY CASE WHEN ?7='' AND grouping IS NOT NULL THEN grouping ELSE id END)
        )
        SELECT node,title,kind,poster,season,episode,missing,grouping,total,details,
               id,revision,locked,tmdb,poster_locked,state,message,hint_year,hint_tmdb
        FROM cards WHERE representative=1
        ORDER BY CASE WHEN ?7<>'' THEN season END, CASE WHEN ?7<>'' THEN episode END,
                 added DESC,id DESC LIMIT ?5 OFFSET ?6"
    ) };
    let mut stmt = db.prepare(&items_sql).map_err(sql_error)?;
    let mut rows = stmt
        .query(params![id, kind, status, search, limit + 1, offset, group])
        .map_err(sql_error)?;
    let mut items = vec![];
    let mut more = false;
    while let Some(row) = rows.next().map_err(sql_error)? {
        if items.len() == limit as usize {
            more = true;
            break;
        }
        let node = decode(row.get(0).map_err(sql_error)?)?;
        let details: Value = serde_json::from_str(&row.get::<_, String>(9).map_err(sql_error)?)
            .map_err(|_| "影片资料损坏")?;
        let explicit = row.get::<_, Option<i64>>(13).map_err(sql_error)?;
        let year = details["year"]
            .as_i64()
            .or(row.get::<_, Option<i64>>(17).map_err(sql_error)?)
            .or_else(|| crate::scrape::name::parse(&node.name).year.map(i64::from));
        items.push(json!({
            "node":node,
            "year":year,
            "matchedId":scraping::positive(&details["tmdbId"]).or(explicit).or(row.get::<_,Option<i64>>(18).map_err(sql_error)?),
            "posterLocked":row.get::<_,bool>(14).map_err(sql_error)?,
            "state":row.get::<_,String>(15).map_err(sql_error)?,
            "message":row.get::<_,String>(16).map_err(sql_error)?,
            "title":row.get::<_,String>(1).map_err(sql_error)?,
            "kind":row.get::<_,String>(2).map_err(sql_error)?,
            "poster":row.get::<_,String>(3).map_err(sql_error)?,
            "season":row.get::<_,Option<i32>>(4).map_err(sql_error)?,
            "episode":row.get::<_,Option<i32>>(5).map_err(sql_error)?,
            "missing":row.get::<_,bool>(6).map_err(sql_error)?,
            "group":row.get::<_,Option<String>>(7).map_err(sql_error)?,
            "asset":row.get::<_,i64>(10).map_err(sql_error)?,
            "revision":row.get::<_,i64>(11).map_err(sql_error)?,
            "locked":row.get::<_,bool>(12).map_err(sql_error)?,
            "tmdb":row.get::<_,Option<i64>>(13).map_err(sql_error)?,
            "count":row.get::<_,i64>(8).map_err(sql_error)?,
            "details":details
        }));
    }
    if q["browse"] == true {
        return Ok(json!({"items":items,"more":more}));
    }
    let counts_sql = format!(
        "WITH resolved AS ({resolved}), files AS (
            SELECT *, CASE
                WHEN kind='movie' AND tmdb IS NOT NULL THEN 'movie:'||tmdb
                WHEN kind='tv' AND tmdb IS NOT NULL THEN 'tv:'||tmdb
                WHEN kind='tv' AND NOT locked THEN series END grouping
            FROM resolved WHERE preference=1
        ), cards AS (
            SELECT *, row_number() OVER (
                PARTITION BY CASE WHEN grouping IS NOT NULL THEN grouping ELSE id END) representative
            FROM files
        )
        SELECT
            coalesce(sum(representative=1),0),
            coalesce(sum(representative=1 AND kind='movie'),0),
            coalesce(sum(representative=1 AND kind='tv'),0),
            coalesce(sum(representative=1 AND kind='home'),0),
            coalesce(sum(representative=1 AND (kind='unknown' OR state IN ('unmatched','ambiguous'))),0),
            coalesce(sum(representative=1 AND state='failed'),0),
            coalesce(sum(representative=1 AND poster=''),0)
        FROM cards"
    );
    let (all, movie, tv, home, unmatched, failed, no_poster): (i64, i64, i64, i64, i64, i64, i64) = db
        .query_row(&counts_sql, [id], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?))
        })
        .map_err(sql_error)?;
    Ok(json!({"items":items,"more":more,"counts":{
        "all":all,"movie":movie,"tv":tv,"home":home,
        "unmatched":unmatched,"failed":failed,"noPoster":no_poster
    }}))
}

pub(super) fn match_revision(db: &Connection, id: i64, asset: i64) -> Res<i64> {
    db.query_row(
        "SELECT coalesce(o.revision,0) FROM member m
        JOIN root r ON r.id=m.root LEFT JOIN match_override o ON o.asset=m.asset AND o.lib=r.lib
        WHERE r.lib=? AND m.asset=? LIMIT 1",
        [id, asset],
        |r| r.get(0),
    )
    .optional()
    .map_err(sql_error)?
    .ok_or_else(|| "视频已移出这个媒体库".into())
}

fn name(q: &Value) -> Res<&str> {
    q["name"]
        .as_str()
        .map(str::trim)
        .filter(|v| !v.is_empty() && v.len() <= 1024)
        .ok_or_else(|| "请填写有效名称".into())
}
fn bind(db: &Connection, id: i64, n: Node) -> Res<usize> {
    db.execute("INSERT INTO root(lib,source,raw,node) VALUES(?,?,?,?) ON CONFLICT(lib,source,raw) DO NOTHING",params![id,n.source,n.raw,encode(&n)?]).map_err(sql_error)
}

pub(super) fn command(db: &mut Connection, q: &Value) -> Res<Value> {
    let op = q["op"].as_str().ok_or("缺少操作")?;
    let mut id = q["id"].as_i64().unwrap_or(0);
    if op == "home" {
        return home(db);
    }
    if op == "list" {
        return list(db, id, q);
    }
    let tx = db
        .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
        .map_err(sql_error)?;
    match op {
        "pin" => {
            let n = folder(&q["node"])?;
            id=tx.query_row("INSERT INTO shortcut(source,raw,node,name,rank) VALUES(?,?,?,?,(SELECT coalesce(max(rank),0)+1 FROM shortcut)) ON CONFLICT(source,raw) DO UPDATE SET hidden=0,node=excluded.node RETURNING id",params![n.source,n.raw,encode(&n)?,n.name],|r|r.get(0)).map_err(sql_error)?;
        }
        "shortcut" => match q["action"].as_str().ok_or("无效的快捷操作")? {
            "remove" => {
                tx.execute("DELETE FROM shortcut WHERE id=?", [id])
                    .map_err(sql_error)?;
            }
            "rebind" => {
                let n = folder(&q["node"])?;
                let changed = tx.execute("UPDATE shortcut SET raw=?1,node=?2
                    WHERE id=?3 AND source=?4 AND NOT EXISTS(
                        SELECT 1 FROM shortcut WHERE source=?4 AND raw=?1 AND id<>?3)",
                    params![n.raw,encode(&n)?,id,n.source]).map_err(sql_error)?;
                if changed == 0 { return Err("请选择同一账号下尚未固定的目录".into()); }
            }
            "rename" => {
                tx.execute(
                    "UPDATE shortcut SET name=? WHERE id=?",
                    params![name(q)?, id],
                )
                .map_err(sql_error)?;
            }
            action @ ("hide" | "show") => {
                tx.execute(
                    "UPDATE shortcut SET hidden=? WHERE id=?",
                    params![action == "hide", id],
                )
                .map_err(sql_error)?;
            }
            action @ ("up" | "down") => {
                let rank: i64 = tx
                    .query_row("SELECT rank FROM shortcut WHERE id=?", [id], |r| r.get(0))
                    .map_err(sql_error)?;
                let other: Option<i64> = tx
                    .query_row(
                        if action == "up" {
                            "SELECT max(rank) FROM shortcut WHERE rank<?"
                        } else {
                            "SELECT min(rank) FROM shortcut WHERE rank>?"
                        },
                        [rank],
                        |r| r.get(0),
                    )
                    .map_err(sql_error)?;
                if let Some(next) = other {
                    tx.execute("UPDATE shortcut SET rank=CASE rank WHEN ?1 THEN ?2 ELSE ?1 END WHERE rank IN (?1,?2)",[rank,next]).map_err(sql_error)?;
                }
            }
            _ => return Err("未知快捷操作".into()),
        },
        "create" => {
            let roots = q["roots"]
                .as_array()
                .filter(|v| !v.is_empty())
                .ok_or("请选择目录")?;
            let mode = q["mode"].as_str().unwrap_or("auto");
            if !matches!(mode, "auto" | "movie" | "tv" | "home" | "anime") {
                return Err("未知识别类型".into());
            }
            let online = mode != "home" && q["online"].as_bool() == Some(true);
            let rules = q["rules"]
                .as_array()
                .map_or_else(|| "[]".into(), |_| q["rules"].to_string());
            tx.execute(
                "INSERT INTO library(name,mode,online,rules) VALUES(?,?,?,?)",
                params![name(q)?, mode, online, rules],
            )
            .map_err(sql_error)?;
            id = tx.last_insert_rowid();
            for root in roots {
                bind(&tx, id, folder(root)?)?;
            }
        }
        "bind" | "unbind" => {
            let n = folder(&q["node"])?;
            if op == "bind" {
                if bind(&tx, id, n)? == 0 {
                    return Err("该目录已经加入这个库".into());
                }
            } else {
                if plan(&tx, id)?.1.len() <= 1 {
                    return Err("最后一个目录不能解绑，请移除媒体库".into());
                }
                if tx
                    .execute(
                        "DELETE FROM root WHERE lib=? AND source=? AND raw=?",
                        params![id, n.source, n.raw],
                    )
                    .map_err(sql_error)?
                    == 0
                {
                    return Err("目录未绑定".into());
                }
            }
            tx.execute("UPDATE library SET revision=revision+1 WHERE id=?", [id])
                .map_err(sql_error)?;
        }
        "match" | "unlock" => {
            let asset = q["asset"].as_i64().ok_or("未选择视频")?;
            let revision = q["revision"].as_i64().ok_or("请重新打开条目")?;
            let current = match_revision(&tx, id, asset)?;
            if current != revision {
                return Err("匹配已修改，请刷新后重试".into());
            }
            let mut title = None;
            let mut kind = None;
            let mut tmdb = None;
            if op == "match" {
                title = Some(name(q)?);
                kind = Some(
                    q["kind"]
                        .as_str()
                        .filter(|k| matches!(*k, "movie" | "tv" | "home" | "unknown"))
                        .ok_or("请选择内容类型")?,
                );
                if !q["tmdb"].is_null() {
                    tmdb = Some(
                        q["tmdb"]
                            .as_i64()
                            .filter(|n| *n > 0)
                            .ok_or("TMDB ID 必须是正整数")?,
                    );
                    if !matches!(kind, Some("movie" | "tv")) {
                        return Err("仅电影或剧集可指定 TMDB ID".into());
                    }
                }
            }
            tx.execute(
                "DELETE FROM catalog_meta WHERE lib=? AND asset=? AND NOT poster_locked",
                [id, asset],
            )
            .map_err(sql_error)?;
            tx.execute("UPDATE catalog_meta SET details='{}',state='pending',message='' WHERE lib=? AND asset=?",[id,asset]).map_err(sql_error)?;
            // 解锁保留修订号，避免旧编辑窗口覆盖后来的修改。
            tx.execute("INSERT INTO match_override(lib,asset,revision,title,kind,tmdb)
                        VALUES(?,?,?,?,?,?) ON CONFLICT(lib,asset) DO UPDATE SET
                        revision=excluded.revision,title=excluded.title,kind=excluded.kind,tmdb=excluded.tmdb",
                       params![id,asset,current+1,title,kind,tmdb]).map_err(sql_error)?;
        }
        "remove" => {
            tx.execute("DELETE FROM library WHERE id=?", [id])
                .map_err(sql_error)?;
        }
        _ => return Err("未知媒体库操作".into()),
    }
    tx.commit().map_err(sql_error)?;
    Ok(json!({"id":id}))
}
