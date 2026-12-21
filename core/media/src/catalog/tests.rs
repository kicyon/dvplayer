use super::*;
fn node(source: &str, raw: &str, name: &str, kind: &str) -> Node {
    Node {
        source: source.into(),
        raw: raw.into(),
        name: name.into(),
        kind: kind.into(),
        item_id: format!("{source}:f:{raw}:{name}"),
        size: 1,
        modified: 1,
        thumb: String::new(),
    }
}
fn root() -> Node {
    node("drive", "0", "影视库", "folder")
}
fn movie() -> Node {
    node("drive", "1", "Dune.2021.2160p.mkv", "video")
}
fn db() -> Connection {
    let db = Connection::open_in_memory().unwrap();
    db.execute_batch("PRAGMA foreign_keys=ON").unwrap();
    store::init(&db).unwrap();
    db
}
fn create(db: &mut Connection, roots: &[Node]) -> i64 {
    store::command(db, &json!({"op":"create","name":"影库","roots":roots})).unwrap()["id"]
        .as_i64()
        .unwrap()
}
fn list(db: &mut Connection, id: i64) -> Vec<Value> {
    store::command(db, &json!({"op":"list","id":id})).unwrap()["items"]
        .as_array()
        .unwrap()
        .clone()
}
fn scan(
    db: &mut Connection,
    id: i64,
    read: impl FnMut(&Node, u64) -> Res<Page> + Send,
) -> Res<()> {
    let plan = store::plan(db, id)?;
    let read = std::sync::Mutex::new(read);
    scan::walk(db, &Default::default(), id, plan, None, move |node, cursor| {
        let mut read = read
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        (read)(node, cursor)
    })
}
fn page(nodes: Vec<Node>) -> Res<Page> {
    Ok(Page { nodes, next: None })
}

#[test]
fn upgrade_keeps_old_catalog_and_refuses_future_versions() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("cloud-library.sqlite3");
    let mut old = Connection::open(&path).unwrap();
    store::init(&old).unwrap();
    let id = create(&mut old, &[root()]);
    scan(&mut old, id, |_, _| page(vec![movie()])).unwrap();
    store::command(&mut old, &json!({"op":"pin","node":root()})).unwrap();
    drop(old);
    let dir = dir.path().to_str().unwrap();
    let mut migrated = open(dir).unwrap();
    let mut backup = Connection::open(path.with_extension("v0.sqlite3")).unwrap();
    assert_eq!(list(&mut migrated,id), list(&mut backup,id));
    assert_eq!(store::command(&mut migrated,&json!({"op":"home"})).unwrap()["shortcuts"][0]["name"],"影视库");
    migrated.execute_batch("PRAGMA user_version=99").unwrap();
    assert!(open(dir).is_err());
    assert_eq!(list(&mut backup,id).len(),1);
}

#[test]
fn subset_cannot_expose_other_accounts_or_double_count_overlapping_roots() {
    let mut db = db();
    db.execute_batch("CREATE TABLE catalog_account(source TEXT PRIMARY KEY, owner TEXT)").unwrap();
    let account=SourceConfig { id:"drive".into(),kind:"p115".into(),
        credential:json!({"kind":"p115","cookie":"offline","userId":"a"}).to_string(),..Default::default() };
    authorize(&db,std::slice::from_ref(&account),"drive",true).unwrap();
    let sub = node("drive","2","分组","folder");
    let id = create(&mut db,&[root(),sub.clone(),node("other","0","另一个账号","folder")]);
    let mut calls=0;
    scan(&mut db,id,|n,_| {
        calls+=1;
        match (n.source.as_str(),n.raw.as_str()) {
            ("drive","0") => page(vec![sub.clone()]),
            ("drive",_) => page(vec![movie()]),
            _ => page(vec![node("other","1","私人标题.mp4","video")]),
        }
    }).unwrap();
    assert_eq!(calls,3);
    visible_roots(&db,&[account]).unwrap();
    let home=store::command(&mut db,&json!({"op":"home"})).unwrap();
    assert_eq!(home["libraries"][0]["partial"],true);
    assert_eq!(home["libraries"][0]["count"],1);
    let cards=store::command(&mut db,&json!({"op":"list","browse":true,"id":id})).unwrap();
    assert_eq!(cards["items"],json!(list(&mut db,id)));
    assert!(!cards.to_string().contains("私人标题"));
}

#[test]
#[ignore = "合成目录：按需测量 1k/10k/100k 首屏"]
fn catalog_first_page_timings() {
    use std::time::Instant;
    for count in [1000,10000,100000] {
        let dir=tempfile::tempdir().unwrap();
        let mut db=open(dir.path().to_str().unwrap()).unwrap();
        let id=create(&mut db,&[root(),node("drive","2","子目录","folder")]);
        db.execute("WITH RECURSIVE seq(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM seq WHERE x<?)
            INSERT INTO asset SELECT x,'drive',x,json_object('source','drive','raw',printf('%d',x),
            'name',printf('长标题测试 %d (2021) {tmdb-%d} 2160p.mkv',x,x),'itemId','drive:f:'||x||':x','size',1,
            'modified',1,'kind','video') FROM seq",[count]).unwrap();
        db.execute_batch("BEGIN;
            INSERT INTO member(root,asset,title,kind,parent,added,seen,online)
            SELECT 1,id,'合成电影 '||id,'movie','子目录/深层/电影',id,1,1 FROM asset;
            INSERT INTO member(root,asset,title,kind,parent,added,seen,online)
            SELECT 2,id,'合成电影 '||id,'movie','子目录/深层/电影',id,1,1 FROM asset WHERE id%10=0;
            INSERT INTO movie_identity SELECT id,1+(id-1)/2 FROM asset;
            INSERT INTO catalog_meta(lib,asset,state,details) SELECT 1,id,
                CASE WHEN id%31=0 THEN 'failed' ELSE 'ok' END,json_object('title','合成电影 '||id,'tmdbId',1+(id-1)/2) FROM asset;
            COMMIT;").unwrap();
        for q in [json!({"op":"home"}),json!({"op":"list","browse":true,"id":id,"limit":50})] {
            let mut samples=Vec::new();
            for _ in 0..21 {
                let start=Instant::now();
                let result=store::command(&mut db,&q).unwrap();
                samples.push(start.elapsed().as_micros());
                if q["op"]=="list" {assert_eq!(result["items"].as_array().unwrap().len(),50);}
                else {assert_eq!(result["libraries"][0]["count"],count);}
            }
            let cold=samples.remove(0);
            println!("n={count} op={} cold_us={cold} samples_us={samples:?}",q["op"]);
            samples.sort_unstable();
            println!("p50_us={} p95_us={}",samples[9],samples[18]);
        }
    }
}

#[test]
fn synced_poster_objects_are_visible_in_home_list_and_no_poster_filter() {
    let mut db = db();
    let id = create(&mut db, &[root()]);
    scan(&mut db, id, |_, _| page(vec![movie()])).unwrap();
    let asset: i64 = db
        .query_row("SELECT id FROM asset LIMIT 1", [], |r| r.get(0))
        .unwrap();
    let poster_id = "a".repeat(64);
    let backdrop_id = "b".repeat(64);
    db.execute(
        "INSERT INTO catalog_meta(lib,asset,details,poster,poster_locked,state) VALUES(?,?,?,'',0,'ok')",
        params![
            id,
            asset,
            json!({
                "title": "矩阵",
                "posterObject": {"objectId": poster_id, "mime": "image/jpeg", "size": 1},
                "backdropObject": {"objectId": backdrop_id, "mime": "image/jpeg", "size": 1}
            })
            .to_string()
        ],
    )
    .unwrap();
    let home = store::command(&mut db, &json!({"op": "home"})).unwrap();
    let library = &home["libraries"][0];
    assert!(
        library["posters"]
            .as_array()
            .is_some_and(|items| items.iter().any(|v| v.as_str().is_some_and(|s| s.contains(":catalog/")))),
        "{home}"
    );
    assert!(library["artworks"][0]["poster"].is_string());
    assert!(library["artworks"][0]["backdrop"].is_string());

    let page = store::command(&mut db, &json!({"op": "list", "id": id})).unwrap();
    assert_eq!(page["items"][0]["poster"], format!("syncobj:{poster_id}"));
    assert_eq!(page["counts"]["noPoster"], 0);
    let no_poster = store::command(
        &mut db,
        &json!({"op": "list", "id": id, "status": "noPoster"}),
    )
    .unwrap();
    assert!(no_poster["items"].as_array().is_some_and(Vec::is_empty));
}

#[test]
fn preprocess_mixed_folders_and_release_names() {
    let classify = |dir: &str, file: &str, show: Option<&str>| {
        metadata::classify(
            &node("drive", "1", file, "video"),
            &node("drive", "2", dir, "folder"),
            show,
            "mixed",
        )
    };
    let h = classify(
        "星际穿越 (2014) {tmdbid-157336}",
        "[字幕组]Interstellar.2014.2160p.WEB-DL.x265-GRP.mkv",
        None,
    );
    assert_eq!(
        (h.title.as_str(), h.year, h.tmdb, h.alternate.as_str()),
        ("星际穿越", Some(2014), Some(157336), "Interstellar")
    );
    let h = classify("电影", "1917.2019.1080p.BluRay.mkv", None);
    assert_eq!((h.title.as_str(), h.year), ("1917", Some(2019)));
    let h = classify("电影", "Toy.Story.2.1999.2160p.mkv", None);
    assert_eq!(h.title, "Toy Story 2");
    for (folder, name, show) in [
        ("Season 02", "03.mkv", Some("三体 (2023) [tmdbid=123]")),
        ("S02", "三体.S02E03.1080p.mkv", Some("三体")),
        ("电视剧", "三体 第二季 第三集.mkv", None),
        ("电视剧", "三体.2x03.WEB-DL.mkv", None),
    ] {
        let h = classify(folder, name, show);
        assert_eq!(
            (h.title.as_str(), h.kind, h.season, h.episode),
            ("三体", "tv", Some(2), Some(3)),
            "{h:?}"
        );
        if name == "03.mkv" {
            assert_eq!(h.tmdb, Some(123))
        }
    }
    assert_eq!(classify("电视剧", "三体S02E03.mkv", None).title, "三体");
    assert_eq!(classify("Specials", "01.mkv", Some("三体")).season, Some(0));
    assert_eq!(classify("动漫", "三体.OVA.01.mkv", None).kind, "unknown");
    assert_eq!(classify("合集", "乱名 [tmdbid=12x34].mkv", None).tmdb, None);
    assert_eq!(
        classify("电影 (2021) {tmdb-88}", "Dune {tmdb-99}.mkv", None).kind,
        "unknown"
    );
}

#[test]
fn independent_batch_preserves_locks_and_poster_preferences() {
    let mut db = db();
    let lib = create(&mut db, &[root()]);
    scan(&mut db, lib, |_, _| page(vec![movie()])).unwrap();
    let temp = tempfile::tempdir().unwrap();
    let req: Request = serde_json::from_value(
        json!({"dir":temp.path(),"sources":[],"query":{},"prefs":{"language":"zh-CN"}}),
    )
    .unwrap();
    let config = scraping::preferences(
        &mut db,
        lib,
        &req,
        &json!({"op":"savePreferences","online":true,"inherit":false,"prefs":{"language":"en-US"}}),
    )
    .unwrap();
    assert_eq!(config["prefs"]["language"], "en-US");
    let rev = store::plan(&db, lib).unwrap().0;
    let job = scan::Job::default();
    let error = scraping::run(
        &mut db,
        lib,
        rev,
        &req,
        scraping::Mode::Missing,
        None,
        &req.prefs,
        &job,
    )
    .unwrap_err();
    assert!(error.contains("API Key"));
    let row = &list(&mut db, lib)[0];
    assert_eq!(row["state"], "failed");
    store::command(&mut db,&json!({"op":"match","id":lib,"asset":row["asset"],"revision":0,"name":"沙丘","kind":"movie","tmdb":438631})).unwrap();
    scraping::run(
        &mut db,
        lib,
        rev,
        &req,
        scraping::Mode::Force,
        None,
        &req.prefs,
        &job,
    )
    .unwrap();
    assert_eq!(list(&mut db, lib)[0]["title"], "沙丘");
}

#[test]
fn raw_nonvideo_page_and_interrupted_scan_preserve_members() {
    let mut db = db();
    let id = create(&mut db, &[root(), root()]);
    assert_eq!(store::plan(&db, id).unwrap().1.len(), 1);
    let episode = node("drive", "2", "Show.S02E03.mkv", "video");
    scan(&mut db, id, |_, cursor| match cursor {
        0 => Ok(Page {
            nodes: vec![node("drive", "n", "a.srt", "subtitle")],
            next: Some(1),
        }),
        1 => page(vec![movie(), episode.clone()]),
        _ => panic!(),
    })
    .unwrap();
    let entries = list(&mut db, id);
    assert_eq!(entries[0]["season"], 2);
    assert_eq!(entries[0]["episode"], 3);
    assert_eq!(entries[1]["kind"], "movie");
    for _ in 0..2 {
        assert!(scan(&mut db, id, |_, cursor| if cursor == 0 {
            Ok(Page {
                nodes: vec![movie()],
                next: Some(1),
            })
        } else {
            Err("429".into())
        })
        .is_err());
        assert!(scan(&mut db, id, |_, _| page(vec![])).is_err());
        assert_eq!(list(&mut db, id), entries);
    }
    scan(&mut db, id, |_, _| page(vec![movie()])).unwrap();
    assert_eq!(list(&mut db, id)[0]["missing"], true);
    scan(&mut db, id, |_, _| page(vec![movie()])).unwrap();
    assert_eq!(list(&mut db, id).len(), 1);
}
#[test]
fn roots_accounts_revisions_and_shared_asset_lifetime() {
    let mut db = db();
    let other = node("other", "0", "影视库", "folder");
    let id = create(&mut db, &[root(), other.clone()]);
    let another = create(&mut db, &[root()]);
    for lib in [id, another] {
        scan(&mut db, lib, |dir, _| {
            page(vec![Node {
                source: dir.source.clone(),
                ..movie()
            }])
        })
        .unwrap();
    }
    assert_eq!(list(&mut db, id).len(), 2);
    assert_eq!(
        db.query_row("SELECT count(*) FROM asset", [], |r| r.get::<_, i64>(0))
            .unwrap(),
        2
    );
    let old = store::plan(&db, id).unwrap();
    store::command(&mut db, &json!({"op":"unbind","id":id,"node":other})).unwrap();
    assert!(scan::walk(&mut db, &Default::default(), id, old, None, |_, _| panic!()).is_err());
    store::command(&mut db, &json!({"op":"remove","id":id})).unwrap();
    assert_eq!(list(&mut db, another)[0]["node"]["source"], "drive");
}
#[test]
fn shortcuts_survive_restart_without_creating_libraries_or_crossing_accounts() {
    let dir = tempfile::tempdir().unwrap();
    let request = |owner: &str, q: Value| Request {
        dir: dir.path().to_str().unwrap().to_owned(),
        query: q,
        sources: vec![SourceConfig {
            id: "drive".into(),
            kind: "p115".into(),
            credential: json!({"kind":"p115","cookie":"offline","userId":owner}).to_string(),
            ..Default::default()
        }],
        tmdb_key: String::new(),
        prefs: Value::Null,
        proxy: String::new(),
    };
    for _ in 0..2 {
        call(request("a", json!({"op":"pin","node":root()}))).unwrap();
    }
    let home = call(request("a", json!({"op":"home"}))).unwrap();
    assert_eq!(home["shortcuts"].as_array().unwrap().len(), 1);
    assert_eq!(home["libraries"], json!([]));
    assert_eq!(
        call(request("b", json!({"op":"home"}))).unwrap()["shortcuts"],
        json!([])
    );
    call(request(
        "a",
        json!({"op":"shortcut","action":"remove","id":home["shortcuts"][0]["id"]}),
    ))
    .unwrap();
    assert_eq!(
        call(request("a", json!({"op":"home"}))).unwrap()["shortcuts"],
        json!([])
    );
}
#[test]
fn mixed_library_groups_episodes_without_losing_play_targets() {
    let mut db = db();
    let id = create(&mut db, &[root()]);
    scan(&mut db, id, |_, _| {
        page(vec![
            movie(),
            node("drive", "3", "Series.S02E03.mkv", "video"),
            node("drive", "2", "Series.S01E01.mkv", "video"),
            node("drive", "4", "Series.OVA.01.mkv", "video"),
        ])
    })
    .unwrap();
    let cards = list(&mut db, id);
    assert_eq!(cards.len(), 3);
    let series = cards.iter().find(|r| r["kind"] == "tv").unwrap();
    assert_eq!(series["count"], 2);
    let items = store::command(
        &mut db,
        &json!({"op":"list","id":id,"group":series["group"]}),
    )
    .unwrap();
    assert_eq!(items["items"][0]["node"]["raw"], "2");
    assert_eq!(items["items"][1]["node"]["raw"], "3");
    let found = store::command(
        &mut db,
        &json!({"op":"list","id":id,"search":"Dune","filter":"movie"}),
    )
    .unwrap();
    assert_eq!(found["items"][0]["node"]["itemId"], movie().item_id);
}

#[test]
fn catalog_list_counts_and_split_filters() {
    let mut db = db();
    let id = create(&mut db, &[root()]);
    scan(&mut db, id, |_, _| {
        page(vec![
            movie(),
            node("drive", "2", "Series.S01E01.mkv", "video"),
            node("drive", "3", "Series.S01E02.mkv", "video"),
            node("drive", "4", "Series.OVA.01.mkv", "video"),
        ])
    })
    .unwrap();
    let stats = store::command(&mut db, &json!({"op":"list","id":id})).unwrap();
    assert_eq!(stats["items"].as_array().unwrap().len(), 3);
    let counts = &stats["counts"];
    assert_eq!(counts["all"], 3);
    assert_eq!(counts["movie"], 1);
    assert_eq!(counts["tv"], 1);
    assert_eq!(counts["unmatched"], 1);
    assert_eq!(counts["failed"], 0);
    assert_eq!(counts["noPoster"], 3);
    let kind = store::command(&mut db, &json!({"op":"list","id":id,"kind":"movie"})).unwrap();
    assert_eq!(kind["items"].as_array().unwrap().len(), 1);
    let combined = store::command(
        &mut db,
        &json!({"op":"list","id":id,"kind":"tv","status":"unmatched"}),
    )
    .unwrap();
    assert_eq!(combined["items"].as_array().unwrap().len(), 0);
    assert_eq!(combined["counts"]["unmatched"], 1);
    let legacy = store::command(&mut db, &json!({"op":"list","id":id,"filter":"unmatched"})).unwrap();
    assert_eq!(legacy["items"].as_array().unwrap().len(), 1);
    let searched = store::command(&mut db, &json!({"op":"list","id":id,"search":"Dune"})).unwrap();
    assert_eq!(searched["counts"]["all"], 3);
    assert_eq!(searched["counts"]["unmatched"], 1);
    assert_eq!(searched["items"].as_array().unwrap().len(), 1);
}

#[test]
fn explicit_versions_keep_targets_and_local_locks_survive_rescan() {
    let mut db = db();
    let a = create(&mut db, &[root()]);
    let b = create(&mut db, &[root()]);
    let files = || {
        page(vec![
            node("drive", "10", "Dune (2021) {tmdb-438631} 4K.mkv", "video"),
            node("drive", "11", "Dune (2021) {tmdb-438631} HD.mkv", "video"),
            node("drive", "12", "Dune (2021).mkv", "video"),
        ])
    };
    for id in [a, b] {
        scan(&mut db, id, |_, _| files()).unwrap();
    }
    let cards = list(&mut db, a);
    assert_eq!(cards.len(), 2);
    let versions =
        store::command(&mut db, &json!({"op":"list","id":a,"group":"movie:438631"})).unwrap();
    let rows = versions["items"].as_array().unwrap();
    assert_eq!(rows.len(), 2);
    assert_ne!(rows[0]["node"]["itemId"], rows[1]["node"]["itemId"]);
    let asset = &rows[0]["asset"];
    let change = json!({"op":"match","id":a,"asset":asset,"revision":0,"name":"纠错","kind":"movie","tmdb":123});
    store::command(&mut db, &change).unwrap();
    scan(&mut db, a, |_, _| files()).unwrap();
    let corrected = list(&mut db, a);
    assert_eq!(corrected.len(), 3);
    let locked = corrected.iter().find(|r| r["title"] == "纠错").unwrap();
    assert_eq!(locked["locked"], true);
    assert_eq!(locked["node"]["itemId"], rows[0]["node"]["itemId"]);
    assert_eq!(list(&mut db, b).len(), 2);
    assert!(store::command(&mut db, &change).is_err());
    store::command(
        &mut db,
        &json!({"op":"unlock","id":a,"asset":asset,"revision":1}),
    )
    .unwrap();
    assert_eq!(list(&mut db, a).len(), 2);
    assert!(store::command(&mut db, &change).is_err());
}

#[test]
fn adaptive_page_size_starts_at_500_and_respects_provider_max() {
    let now = std::time::Instant::now();
    let mut p115 = scan::AdaptivePageSize::new(1150);
    assert_eq!(p115.limit(), 500);
    p115.on_success(500, true, Duration::from_millis(10), now);
    assert_eq!(p115.limit(), 1000);
    p115.on_success(1000, true, Duration::from_millis(10), now);
    assert_eq!(p115.limit(), 1150);
    p115.on_success(1150, true, Duration::from_millis(10), now);
    assert_eq!(p115.limit(), 1150);

    let mut quark = scan::AdaptivePageSize::new(100);
    assert_eq!(quark.limit(), 100);
    quark.on_success(100, true, Duration::from_millis(10), now);
    assert_eq!(quark.limit(), 100);
}

#[test]
fn adaptive_page_size_downgrades_and_cools_down_after_rate_limit() {
    let now = std::time::Instant::now();
    let mut pages = scan::AdaptivePageSize::new(1150);
    pages.on_success(500, true, Duration::from_millis(10), now);
    assert_eq!(pages.limit(), 1000);
    pages.on_success(1000, true, Duration::from_secs(4), now);
    assert_eq!(pages.limit(), 500);
    pages.on_success(500, true, Duration::from_secs(4), now);
    assert_eq!(pages.limit(), 250);

    let mut too_large = scan::AdaptivePageSize::new(1150);
    too_large.on_success(500, true, Duration::from_millis(10), now);
    assert_eq!(too_large.limit(), 1000);
    too_large.on_error("RESPONSE_TOO_LARGE: synthetic", now);
    assert_eq!(too_large.limit(), 500);
    too_large.on_error("PROVIDER_RESPONSE_INVALID: synthetic", now);
    assert_eq!(too_large.limit(), 250);

    let mut limited = scan::AdaptivePageSize::new(1150);
    limited.on_error("RATE_LIMITED: synthetic", now);
    limited.on_success(500, true, Duration::from_millis(10), now + Duration::from_secs(1));
    assert_eq!(limited.limit(), 500);
    limited.on_success(500, true, Duration::from_millis(10), now + Duration::from_secs(31));
    assert_eq!(limited.limit(), 1000);

    let mut risk = scan::AdaptivePageSize::new(1150);
    risk.on_success(500, true, Duration::from_millis(10), now);
    assert_eq!(risk.limit(), 1000);
    risk.on_error("RISK_CONTROL: synthetic", now);
    risk.on_success(1000, true, Duration::from_millis(10), now + Duration::from_secs(1));
    assert_eq!(risk.limit(), 1000);
}

#[test]
fn concurrent_directories_stay_bounded_and_keep_cursor_order() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Mutex;

    let mut db = db();
    let id = create(&mut db, &[root()]);
    let plan = store::plan(&mut db, id).unwrap();
    let dirs: Vec<Node> = (0..4)
        .map(|index| {
            node(
                "drive",
                &format!("dir-{index}"),
                &format!("目录 {index}"),
                "folder",
            )
        })
        .collect();
    let root_children = dirs.clone();
    let in_flight = AtomicUsize::new(0);
    let max_in_flight = AtomicUsize::new(0);
    let cursors = Mutex::new(std::collections::HashMap::<String, Vec<u64>>::new());
    let job = scan::Job::default();
    scan::walk(&mut db, &job, id, plan, None, |parent, cursor| {
        if parent.raw == "0" {
            return Ok(Page {
                nodes: root_children.clone(),
                next: None,
            });
        }
        let active = in_flight.fetch_add(1, Ordering::SeqCst) + 1;
        max_in_flight.fetch_max(active, Ordering::SeqCst);
        std::thread::sleep(Duration::from_millis(25));
        cursors
            .lock()
            .unwrap()
            .entry(parent.raw.clone())
            .or_default()
            .push(cursor);
        in_flight.fetch_sub(1, Ordering::SeqCst);
        let name = format!("影片-{}-{cursor}.mkv", parent.raw);
        let raw = format!("video-{}-{cursor}", parent.raw);
        Ok(Page {
            nodes: vec![node("drive", &raw, &name, "video")],
            next: (cursor == 0).then_some(1),
        })
    })
    .unwrap();
    assert_eq!(max_in_flight.load(Ordering::SeqCst), 2);
    let recorded = cursors.lock().unwrap();
    assert_eq!(recorded.len(), 4);
    assert!(recorded.values().all(|values| values.as_slice() == [0, 1]));
    assert_eq!(job.metrics().snapshot()["catalog.scan.videos"], 8);
}

#[test]
fn unchanged_scan_reuses_hint_and_preserves_metadata() {
    let mut db = db();
    let id = create(&mut db, &[root()]);
    let file = node("drive", "1", "旧标题.2020.mkv", "video");
    scan(&mut db, id, |parent, _| {
        page(if parent.raw == "0" { vec![file.clone()] } else { vec![] })
    })
    .unwrap();
    let (asset, root_id): (i64, i64) = db
        .query_row(
            "SELECT a.id,m.root FROM asset a JOIN member m ON m.asset=a.id WHERE a.raw='1'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .unwrap();
    db.execute(
        "INSERT INTO catalog_meta(lib,asset,details,poster,poster_locked,state,message)
         VALUES(?1,?2,'{\"title\":\"已刮削\"}','poster.jpg',1,'ok','')",
        params![id, asset],
    )
    .unwrap();
    db.execute(
        "INSERT INTO match_override(lib,asset,revision,title,kind,tmdb)
         VALUES(?1,?2,0,'人工片名','movie',999)",
        params![id, asset],
    )
    .unwrap();
    db.execute(
        "UPDATE catalog_hint SET alternate='sentinel' WHERE root=?1 AND asset=?2",
        params![root_id, asset],
    )
    .unwrap();

    scan(&mut db, id, |parent, _| {
        page(if parent.raw == "0" { vec![file.clone()] } else { vec![] })
    })
    .unwrap();
    let (details, poster, locked): (String, String, bool) = db
        .query_row(
            "SELECT details,poster,poster_locked FROM catalog_meta WHERE lib=?1 AND asset=?2",
            params![id, asset],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .unwrap();
    assert_eq!(details, "{\"title\":\"已刮削\"}");
    assert_eq!(poster, "poster.jpg");
    assert!(locked);
    let alternate: String = db
        .query_row(
            "SELECT alternate FROM catalog_hint WHERE root=?1 AND asset=?2",
            params![root_id, asset],
            |r| r.get(0),
        )
        .unwrap();
    assert_eq!(alternate, "sentinel");
    let manual: String = db
        .query_row(
            "SELECT title FROM match_override WHERE lib=?1 AND asset=?2",
            params![id, asset],
            |r| r.get(0),
        )
        .unwrap();
    assert_eq!(manual, "人工片名");

    let renamed = node("drive", "1", "新标题.2021.mkv", "video");
    scan(&mut db, id, |parent, _| {
        page(if parent.raw == "0" {
            vec![renamed.clone()]
        } else {
            vec![]
        })
    })
    .unwrap();
    let (title, alternate): (String, String) = db
        .query_row(
            "SELECT m.title,coalesce(h.alternate,'') FROM member m JOIN catalog_hint h
             ON h.root=m.root AND h.asset=m.asset WHERE m.root=?1 AND m.asset=?2",
            params![root_id, asset],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .unwrap();
    assert_eq!(title, "新标题");
    assert_eq!(alternate, "");
    let (details, manual): (String, String) = db
        .query_row(
            "SELECT c.details,o.title FROM catalog_meta c JOIN match_override o
             ON o.lib=c.lib AND o.asset=c.asset WHERE c.lib=?1 AND c.asset=?2",
            params![id, asset],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .unwrap();
    assert_eq!(details, "{\"title\":\"已刮削\"}");
    assert_eq!(manual, "人工片名");
}

#[test]
fn exclusions_and_private_directories_are_inherited() {
    let mut db = db();
    let private = node("drive", "x", "录像", "folder");
    let ignore = node("drive", "y", "临时", "folder");
    let id=store::command(&mut db,&json!({"op":"create","name":"测试","online":true,"roots":[root()],"rules":[{"node":private,"mode":"home"},{"node":ignore,"excluded":true}]})).unwrap()["id"].as_i64().unwrap();
    scan(&mut db, id, |dir, _| match dir.raw.as_str() {
        "0" => page(vec![private.clone(), ignore.clone()]),
        "x" => page(vec![movie()]),
        _ => panic!(),
    })
    .unwrap();
    assert_eq!(list(&mut db, id)[0]["kind"], "home");
    assert!(!db
        .query_row("SELECT online FROM member", [], |r| r.get::<_, bool>(0))
        .unwrap());
}
