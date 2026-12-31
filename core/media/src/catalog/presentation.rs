//! 设备索引的只读投影:把 cloud-library.sqlite3 里的成员映射成媒体源模型。
//!
//! 这里只读打开数据库,不建表、不迁移、不写任何东西。账号绑定校验和
//! 目录浏览用同一套规则:只有 catalog_account 里记录的当前账号才能看到索引,
//! 重新登录成别的账号时投影整体消失,不会串号。
//!
//! 条目 id:
//! - 文件 c:<asset>:asset 按 (source, raw) 建立,改名不换 id,续播不丢。
//! - 合成剧 s:<lib>:<b64(group)>:同一媒体库内按扫描分组聚合。
//! - 季 s:<lib>:<b64(group)>:<season>。

use base64::Engine as _;
use rusqlite::types::Value;
use rusqlite::{params, params_from_iter, Connection, OpenFlags, OptionalExtension};
use serde_json::Value as Json;
use std::path::Path;
use std::time::Duration;

use crate::models::{ListQuery, MediaDetail, MediaItem, MediaKind, Paged, PlayRecord};
use crate::text::year_of;

type Res<T> = Result<T, String>;

/// 一条观看历史的只读快照;进度文件由 ProgressStore 负责读写。
#[derive(Clone, Default)]
pub(crate) struct Watched {
    pub position: u64,
    pub duration: u64,
    pub at: u64,
    pub title: Option<String>,
    pub series: Option<String>,
    pub parent: Option<String>,
    pub season: Option<i32>,
    pub episode: Option<i32>,
    pub poster: Option<String>,
}

/// 一个已绑定的只读索引。
pub(crate) struct Catalog {
    db: Connection,
    source: String,
}

#[derive(Clone, Debug)]
struct Row {
    asset: i64,
    raw: String,
    name: String,
    lib: i64,
    title: String,
    kind: String,
    poster: String,
    details: String,
    season: Option<i32>,
    episode: Option<i32>,
    series: Option<Series>,
    tmdb: Option<i64>,
    year: Option<i32>,
    added: i64,
    missing: bool,
}

#[derive(Clone, Debug)]
struct Series {
    lib: i64,
    group: String,
    title: String,
    year: Option<i32>,
    tmdb: Option<i64>,
}

/// 文件级摘要:版本列表、播放和清历史只需要这些列。
pub(crate) struct Brief {
    pub asset: i64,
    pub item_id: String,
    pub legacy_id: String,
    pub raw: String,
    pub name: String,
    pub title: String,
    pub resolution: Option<String>,
    pub tmdb: Option<i64>,
    pub series_id: Option<String>,
    pub progress: f64,
    pub watched: Option<bool>,
}

/// 列表查询的入口。
pub(crate) enum Lookup<'a> {
    All,
    Text(&'a str),
    Tmdb(i64),
    Asset(i64),
    Raw(&'a str),
}

const RESOLVED: &str = "SELECT a.id asset,a.raw raw,
        coalesce(json_extract(a.node,'$.name'),'') name,
        coalesce(o.title,json_extract(c.details,'$.title'),m.title) title,
        coalesce(o.kind,json_extract(c.details,'$.kind'),m.kind) kind,
        coalesce(nullif(c.poster,''),m.poster) poster,
        coalesce(c.details,'{}') details,
        m.season,m.episode,m.series,m.missing,m.added,m.root,r.lib,
        CASE WHEN o.title IS NOT NULL THEN o.tmdb
             WHEN coalesce(h.conflict,0)=0 AND m.kind<>'home' THEN
              coalesce(nullif(cast(json_extract(c.details,'$.tmdbId') AS INTEGER),0),h.tmdb,
                  CASE WHEN m.kind='movie' THEN i.tmdb END) END tmdb,
        coalesce(cast(json_extract(c.details,'$.year') AS INTEGER),
                 h.year,
                 cast(json_extract(m.series,'$[3]') AS INTEGER)) year
    FROM root r JOIN member m ON m.root=r.id JOIN asset a ON a.id=m.asset
    LEFT JOIN match_override o ON o.lib=r.lib AND o.asset=m.asset
    LEFT JOIN movie_identity i ON i.asset=m.asset
    LEFT JOIN catalog_hint h ON h.root=m.root AND h.asset=m.asset
    LEFT JOIN catalog_meta c ON c.asset=m.asset AND c.lib=r.lib
    WHERE r.source=?1";

const SELECT: &str = "SELECT asset,raw,name,lib,title,kind,poster,details,season,episode,
        series,tmdb,year,added,missing";

impl Catalog {
    /// 只读打开。数据库不存在、账号未绑定或绑定的是别的账号时返回 None。
    pub(crate) fn open(dir: &str, source: &str, owner: &str) -> Option<Self> {
        let dir = dir.trim();
        if dir.is_empty() || owner.trim().is_empty() {
            return None;
        }
        let path = Path::new(dir).join("cloud-library.sqlite3");
        if !path.is_file() {
            return None;
        }
        let db = Connection::open_with_flags(&path, OpenFlags::SQLITE_OPEN_READ_ONLY).ok()?;
        db.busy_timeout(Duration::from_secs(2)).ok()?;
        let bound: Option<String> = db
            .query_row(
                "SELECT owner FROM catalog_account WHERE source=?1",
                [source],
                |r| r.get(0),
            )
            .optional()
            .ok()?;
        (bound.as_deref() == Some(owner)).then(|| Self {
            db,
            source: source.to_owned(),
        })
    }

    fn rows(
        &self,
        lookup: Lookup<'_>,
        libraries: &[i64],
        offset: usize,
        limit: usize,
        missing: bool,
    ) -> Res<Vec<Row>> {
        let mut args: Vec<Value> = vec![Value::Text(self.source.clone())];
        let mut sql = format!(
            "WITH resolved AS ({RESOLVED}) {SELECT} FROM (
                SELECT resolved.*,row_number() OVER (
                    PARTITION BY asset ORDER BY missing,root) preference
                FROM resolved WHERE 1=1"
        );
        if !libraries.is_empty() {
            sql.push_str(" AND lib IN (");
            sql.push_str(&vec!["?"; libraries.len()].join(","));
            sql.push(')');
            args.extend(libraries.iter().map(|lib| Value::Integer(*lib)));
        }
        sql.push_str(") WHERE preference=1");
        if !missing {
            sql.push_str(" AND missing=0");
        }
        match lookup {
            Lookup::All => {}
            Lookup::Text(text) => {
                let text = text.trim();
                if !text.is_empty() {
                    sql.push_str(
                        " AND (instr(lower(title),lower(?)) OR instr(lower(name),lower(?))
                            OR instr(lower(json_extract(details,'$.originalTitle')),lower(?)))",
                    );
                    for _ in 0..3 {
                        args.push(Value::Text(text.to_owned()));
                    }
                }
            }
            Lookup::Tmdb(id) => {
                sql.push_str(" AND (tmdb=? OR cast(json_extract(series,'$[4]') AS INTEGER)=?)");
                args.push(Value::Integer(id));
                args.push(Value::Integer(id));
            }
            Lookup::Asset(id) => {
                sql.push_str(" AND asset=?");
                args.push(Value::Integer(id));
            }
            Lookup::Raw(raw) => {
                sql.push_str(" AND raw=?");
                args.push(Value::Text(raw.to_owned()));
            }
        }
        sql.push_str(" ORDER BY added DESC,asset DESC LIMIT ? OFFSET ?");
        args.push(Value::Integer(limit.max(1) as i64));
        args.push(Value::Integer(offset as i64));
        let mut stmt = self.db.prepare(&sql).map_err(sql_error)?;
        let rows = stmt
            .query_map(params_from_iter(args), row_of)
            .map_err(sql_error)?
            .collect::<Result<Vec<_>, _>>()
            .map_err(sql_error)?;
        Ok(rows)
    }

    /// 索引列表。query 支持空、tmdb:<id>、c:<asset>、raw:<raw> 和 f:<raw>:<b64>。
    pub(crate) fn items(
        &self,
        source_id: &str,
        watched: &[(String, Watched)],
        query: &str,
        libraries: &[i64],
        offset: usize,
        limit: usize,
    ) -> Res<Vec<MediaItem>> {
        let rows = self.rows(lookup(query), libraries, offset, limit, false)?;
        Ok(rows
            .iter()
            .map(|row| self.list_item(source_id, row, watched))
            .collect())
    }

    fn list_item(&self, source_id: &str, row: &Row, watched: &[(String, Watched)]) -> MediaItem {
        let mut item = self.item(source_id, row, watched);
        if is_episode(row) {
            item.title = row
                .series
                .as_ref()
                .map(|series| series.title.clone())
                .unwrap_or_else(|| row.title.clone());
            item.poster_path = self.poster_path(row, false);
        }
        item
    }

    fn item(&self, source_id: &str, row: &Row, watched: &[(String, Watched)]) -> MediaItem {
        let meta = meta(&row.details);
        let episode = is_episode(row);
        let series = row.series.as_ref();
        let tmdb = if episode {
            series.and_then(|s| s.tmdb).or(row.tmdb)
        } else {
            row.tmdb
        };
        let title = if episode {
            meta.episode_title.clone().unwrap_or_else(|| {
                series
                    .map(|s| s.title.clone())
                    .unwrap_or_else(|| row.title.clone())
            })
        } else {
            row.title.clone()
        };
        let parent = if episode {
            series.map(|s| series_id(s.lib, &s.group))
        } else {
            None
        };
        let entry = history(watched, row);
        MediaItem {
            tmdb_id: tmdb.map(|id| id.to_string()),
            imdb_id: None,
            id: item_id(row.asset),
            title,
            kind: kind(row),
            source_id: source_id.to_owned(),
            poster_path: self.poster_path(row, true),
            parent_id: parent,
            parent_title: if episode { series.map(|s| s.title.clone()) } else { None },
            year: row.year.or_else(|| year_of(&row.name)),
            runtime_seconds: entry
                .filter(|e| e.duration > 0)
                .map(|e| e.duration)
                .or(meta.runtime),
            progress: entry.map(ratio).unwrap_or(0.0),
            is_favorite: false,
            is_watched: entry.map(watched_done),
            overview: meta.overview.clone(),
            resolution: resolution_label(&row.name),
            last_played: entry.filter(|e| e.at > 0).map(|e| e.at as i64),
            season_number: row.season,
            episode_number: row.episode,
            episode_count: None,
            local_episode_count: None,
            season_count: None,
            rating: meta.rating,
            release_date: row.year.map(|year| format!("{year}-01-01")),
            status: None,
            backdrop_path: None,
            group_key: None,
            single_child_id: None,
            sources: Vec::new(),
        }
    }

    /// 某部剧（或某一季）下的条目。非 catalog id 返回 None,调用方走目录浏览。
    pub(crate) fn children(
        &self,
        source_id: &str,
        watched: &[(String, Watched)],
        parent_id: &str,
        page: usize,
        limit: usize,
        query: &ListQuery,
    ) -> Res<Option<Paged<MediaItem>>> {
        let Some((lib, group, season)) = decode_children(parent_id) else {
            return Ok(None);
        };
        let want_episode = query.recursive || query.kinds.iter().any(|kind| kind == "episode");
        if !want_episode {
            return Ok(Some(self.seasons(source_id, watched, lib, &group, page, limit)));
        }
        let mut args: Vec<Value> = vec![
            Value::Text(self.source.clone()),
            Value::Integer(lib),
            Value::Text(group),
        ];
        let mut sql = format!(
            "WITH resolved AS ({RESOLVED}) {SELECT} FROM (
                SELECT resolved.*,row_number() OVER (
                    PARTITION BY asset ORDER BY missing,root) preference
                FROM resolved WHERE missing=0 AND lib=?2 AND json_extract(series,'$[1]')=?3"
        );
        if let Some(season) = season {
            sql.push_str(" AND season=?");
            args.push(Value::Integer(season as i64));
        }
        sql.push_str(") WHERE preference=1 ORDER BY season,episode,added,asset LIMIT ? OFFSET ?");
        args.push(Value::Integer(limit.max(1) as i64));
        args.push(Value::Integer(page as i64));
        let mut stmt = self.db.prepare(&sql).map_err(sql_error)?;
        let rows = stmt
            .query_map(params_from_iter(args), row_of)
            .map_err(sql_error)?
            .collect::<Result<Vec<_>, _>>()
            .map_err(sql_error)?;
        let page_size = limit.max(1);
        let total = if rows.len() >= page_size {
            (page + rows.len() + 1) as i64
        } else {
            (page + rows.len()) as i64
        };
        Ok(Some(Paged {
            items: rows.iter().map(|row| self.item(source_id, row, watched)).collect(),
            total,
            page: (page / page_size + 1) as i32,
            page_size: page_size as i32,
            has_more: None, next_cursor: None, meta: None,
        }))
    }

    fn seasons(
        &self,
        source_id: &str,
        watched: &[(String, Watched)],
        lib: i64,
        group: &str,
        page: usize,
        limit: usize,
    ) -> Paged<MediaItem> {
        let Ok(rows) = self.rows(Lookup::All, &[lib], 0, 4000, false) else {
            return Paged::empty(1, limit as i32);
        };
        let mut items: Vec<MediaItem> = Vec::new();
        for row in rows.iter().filter(|row| {
            is_episode(row) && row.series.as_ref().is_some_and(|s| s.group == group)
        }) {
            let Some(season) = row.season else { continue };
            if items.iter().any(|item| item.season_number == Some(season)) {
                continue;
            }
            let mut item = self.item(source_id, row, watched);
            item.id = season_id(lib, group, season);
            item.kind = MediaKind::Season;
            item.title = format!("第 {season} 季");
            item.parent_id = Some(series_id(lib, group));
            item.parent_title = row.series.as_ref().map(|s| s.title.clone());
            item.season_number = Some(season);
            item.episode_number = None;
            item.progress = 0.0;
            item.is_watched = None;
            item.last_played = None;
            items.push(item);
        }
        let total = items.len() as i64;
        Paged {
            items: items.into_iter().skip(page).take(limit.max(1)).collect(),
            total,
            page: (page / limit.max(1) + 1) as i32,
            page_size: limit as i32,
            has_more: None, next_cursor: None, meta: None,
        }
    }

    /// 详情。c: / s: 之外的 id 返回 None。
    pub(crate) fn detail(
        &self,
        source_id: &str,
        watched: &[(String, Watched)],
        id: &str,
    ) -> Res<Option<MediaDetail>> {
        if let Some(asset) = asset_of(id) {
            let rows = self.rows(Lookup::Asset(asset), &[], 0, 1, true)?;
            return Ok(rows.first().map(|row| self.detail_of(source_id, watched, row)));
        }
        let Some((lib, group, season)) = decode_children(id) else {
            return Ok(None);
        };
        let rows = self.rows(Lookup::All, &[lib], 0, 4000, true)?;
        let mut rows: Vec<&Row> = rows
            .iter()
            .filter(|row| row.series.as_ref().is_some_and(|s| s.group == group))
            .collect();
        rows.sort_by_key(|row| (row.missing, row.season, row.episode, row.asset));
        let Some(first) = rows.first().copied() else {
            return Ok(None);
        };
        let series = first.series.clone().expect("filtered series");
        if let Some(season_number) = season {
            let first = rows
                .iter()
                .find(|row| row.season == Some(season_number))
                .copied()
                .unwrap_or(first);
            let mut detail = self.detail_of(source_id, watched, first);
            detail.id = id.to_owned();
            detail.kind = MediaKind::Season;
            detail.title = format!("第 {season_number} 季");
            detail.parent_id = Some(series_id(series.lib, &series.group));
            detail.play_item_id = None;
            detail.season_count = None;
            detail.episode_count = Some(
                rows.iter().filter(|row| row.season == Some(season_number)).count() as i32
            );
            return Ok(Some(detail));
        }
        let mut detail = self.detail_of(source_id, watched, first);
        detail.id = id.to_owned();
        detail.kind = MediaKind::Series;
        detail.title = series.title.clone();
        detail.parent_id = None;
        detail.tmdb_id = series.tmdb.map(|id| id.to_string()).or(detail.tmdb_id);
        detail.play_item_id = None;
        detail.season_count = Some(
            rows.iter()
                .filter_map(|row| row.season)
                .collect::<std::collections::BTreeSet<_>>()
                .len() as i32,
        );
        detail.episode_count = Some(rows.len() as i32);
        detail.local_episode_count = Some(rows.len() as i32);
        Ok(Some(detail))
    }

    fn detail_of(&self, _source_id: &str, watched: &[(String, Watched)], row: &Row) -> MediaDetail {
        let meta = meta(&row.details);
        let episode = is_episode(row);
        let series = row.series.as_ref();
        let tmdb = if episode {
            series.and_then(|s| s.tmdb).or(row.tmdb)
        } else {
            row.tmdb
        };
        let entry = history(watched, row);
        MediaDetail {
            id: item_id(row.asset),
            title: if episode {
                series.map(|s| s.title.clone()).unwrap_or_else(|| row.title.clone())
            } else {
                row.title.clone()
            },
            kind: kind(row),
            season_number: row.season,
            episode_number: row.episode,
            original_title: meta.original_title.clone(),
            overview: meta.overview.clone(),
            poster_path: self.poster_path(row, false),
            backdrop_path: self.backdrop_path(row),
            logo_path: None,
            rating: meta.rating,
            release_date: row.year.map(|year| format!("{year}-01-01")),
            runtime_seconds: entry
                .filter(|e| e.duration > 0)
                .map(|e| e.duration)
                .or(meta.runtime),
            season_count: None,
            local_season_count: None,
            episode_count: None,
            local_episode_count: None,
            status: None,
            resolution: resolution_label(&row.name),
            audio_type: None,
            color_range: None,
            next_item_id: None,
            play_item_id: Some(item_id(row.asset)),
            single_child_id: None,
            parent_id: if episode {
                series.map(|s| season_id(s.lib, &s.group, row.season.unwrap_or(0)))
            } else {
                None
            },
            is_favorite: None,
            is_watched: entry.map(watched_done),
            tmdb_id: tmdb.map(|id| id.to_string()),
            imdb_id: None,
            genres: meta.genres.clone(),
            series_id: None,
            series_name: None,
            season_name: None,
        }
    }

    /// 继续观看投影:历史是事实,标题和海报用当前索引里的资料补齐。
    pub(crate) fn records(
        &self,
        source_id: &str,
        entries: Vec<(String, Watched)>,
    ) -> Vec<PlayRecord> {
        let mut out: Vec<PlayRecord> = Vec::with_capacity(entries.len());
        for (key, entry) in entries {
            let row = self
                .asset_of(&key)
                .and_then(|asset| self.rows(Lookup::Asset(asset), &[], 0, 1, true).ok())
                .and_then(|rows| rows.into_iter().next());
            let Some(row) = row else {
                out.push(legacy_record(source_id, &key, &entry));
                continue;
            };
            let meta = meta(&row.details);
            let episode = is_episode(&row);
            let series = row.series.as_ref();
            let mut title = if episode {
                series.map(|s| s.title.clone()).unwrap_or_else(|| row.title.clone())
            } else {
                meta.title.clone().unwrap_or_else(|| row.title.clone())
            };
            if !episode {
                if let Some(year) = row.year.or(meta.year) {
                    title = format!("{title} ({year})");
                }
            }
            let report = PlayRecord {
                item_id: item_id(row.asset),
                title,
                source_id: source_id.to_owned(),
                series_title: series.map(|s| s.title.clone()),
                parent_id: if episode {
                    series.map(|s| season_id(s.lib, &s.group, row.season.unwrap_or(0)))
                } else {
                    None
                },
                series_id: if episode {
                    series.map(|s| series_id(s.lib, &s.group))
                } else {
                    None
                },
                season_number: row.season,
                episode_number: row.episode,
                poster_path: self
                    .poster_path(&row, true)
                    .or_else(|| entry.poster.clone()),
                backdrop_path: self.backdrop_path(&row),
                position_seconds: entry.position,
                duration_seconds: entry.duration,
                last_played: (entry.at > 0).then_some(entry.at as i64),
            };
            if let Some(existing) = out
                .iter_mut()
                .find(|record| record.item_id == report.item_id)
            {
                if report.last_played.unwrap_or(0) > existing.last_played.unwrap_or(0) {
                    *existing = report;
                }
            } else {
                out.push(report);
            }
        }
        out.sort_by(|a, b| b.last_played.unwrap_or(0).cmp(&a.last_played.unwrap_or(0)));
        out
    }

    fn asset_of(&self, id: &str) -> Option<i64> {
        if let Some(asset) = asset_of(id) {
            return Some(asset);
        }
        let raw = legacy_raw(id)?;
        self.db
            .query_row(
                "SELECT id FROM asset WHERE source=?1 AND raw=?2",
                params![self.source, raw],
                |r| r.get(0),
            )
            .optional()
            .ok()
            .flatten()
    }

    /// 版本/播放/上报/清历史共用的文件摘要。非 catalog id 返回 None。
    pub(crate) fn brief(&self, id: &str, watched: &[(String, Watched)]) -> Option<Brief> {
        let asset = self.asset_of(id)?;
        let row = self
            .rows(Lookup::Asset(asset), &[], 0, 1, true)
            .ok()?
            .into_iter()
            .next()?;
        let entry = history(watched, &row);
        Some(Brief {
            asset,
            item_id: item_id(asset),
            legacy_id: legacy_id(&row.name, &row.raw),
            raw: row.raw.clone(),
            name: row.name.clone(),
            title: row.title.clone(),
            resolution: resolution_label(&row.name),
            tmdb: if is_episode(&row) {
                row.series.as_ref().and_then(|s| s.tmdb).or(row.tmdb)
            } else {
                row.tmdb
            },
            series_id: if is_episode(&row) {
                row.series.as_ref().map(|s| series_id(s.lib, &s.group))
            } else {
                None
            },
            progress: entry.map(ratio).unwrap_or(0.0),
            watched: entry.map(watched_done),
        })
    }

    /// 历史的两个键:稳定 id 与旧的文件 id。清理记录时都要删。
    pub(crate) fn progress_keys(&self, id: &str) -> Vec<String> {
        let Some(asset) = self.asset_of(id) else {
            return vec![id.to_owned()];
        };
        let mut keys = vec![item_id(asset), id.to_owned()];
        if let Some(row) = self
            .rows(Lookup::Asset(asset), &[], 0, 1, true)
            .ok()
            .and_then(|rows| rows.into_iter().next())
        {
            keys.push(legacy_id(&row.name, &row.raw));
        }
        keys.sort();
        keys.dedup();
        keys
    }

    /// 海报原文(缓存相对路径或 http 地址)。backdrop 为真时取横版。
    pub(crate) fn art(&self, asset: i64, backdrop: bool) -> Option<String> {
        let (poster, poster_obj, back, back_obj): (
            String,
            Option<String>,
            Option<String>,
            Option<String>,
        ) = self
            .db
            .query_row(
                "SELECT coalesce(nullif(c.poster,''),m.poster),
                        nullif(json_extract(c.details,'$.posterObject.objectId'),''),
                        nullif(json_extract(c.details,'$.backdrop'),''),
                        nullif(json_extract(c.details,'$.backdropObject.objectId'),'')
                 FROM member m JOIN root r ON m.root=r.id
                 LEFT JOIN catalog_meta c ON c.asset=m.asset AND c.lib=r.lib
                 WHERE r.source=?1 AND m.asset=?2
                 ORDER BY m.missing,m.root LIMIT 1",
                params![self.source, asset],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()
            .ok()
            .flatten()?;
        if backdrop {
            back.or_else(|| back_obj.map(|id| format!("syncobj:{id}")))
        } else if !poster.is_empty() {
            Some(poster)
        } else {
            poster_obj.map(|id| format!("syncobj:{id}"))
        }
    }

    /// 单集剧照原文（没有时回退剧集海报）。
    pub(crate) fn art_still(&self, asset: i64) -> Option<String> {
        let (still, still_obj, poster, poster_obj): (
            Option<String>,
            Option<String>,
            String,
            Option<String>,
        ) = self
            .db
            .query_row(
                "SELECT nullif(json_extract(c.details,'$.still'),''),
                        nullif(json_extract(c.details,'$.stillObject.objectId'),''),
                        coalesce(nullif(c.poster,''),m.poster),
                        nullif(json_extract(c.details,'$.posterObject.objectId'),'')
                 FROM member m JOIN root r ON m.root=r.id
                 LEFT JOIN catalog_meta c ON c.asset=m.asset AND c.lib=r.lib
                 WHERE r.source=?1 AND m.asset=?2
                 ORDER BY m.missing,m.root LIMIT 1",
                params![self.source, asset],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()
            .ok()
            .flatten()?;
        still
            .or_else(|| still_obj.map(|id| format!("syncobj:{id}")))
            .or_else(|| (!poster.is_empty()).then_some(poster))
            .or_else(|| poster_obj.map(|id| format!("syncobj:{id}")))
    }

    fn poster_path(&self, row: &Row, prefer_still: bool) -> Option<String> {
        let meta = meta(&row.details);
        if prefer_still && is_episode(row) {
            let still = meta
                .still
                .as_deref()
                .map(str::trim)
                .filter(|still| !still.is_empty())
                .or_else(|| meta.still_object.as_deref());
            if still.is_some() {
                return Some(format!("catalog-still/{}", row.asset));
            }
        }
        let raw = row.poster.as_str().trim();
        if !raw.is_empty() {
            return Some(art_key(row.asset, raw, false));
        }
        meta.poster_object
            .as_deref()
            .map(|id| art_key(row.asset, id, false))
    }

    fn backdrop_path(&self, row: &Row) -> Option<String> {
        let meta = meta(&row.details);
        meta.backdrop
            .as_deref()
            .filter(|value| !value.trim().is_empty())
            .or(meta.backdrop_object.as_deref())
            .map(|value| art_key(row.asset, value, true))
    }
}

fn sql_error(error: rusqlite::Error) -> String {
    format!("无法读取本地媒体库:{error}")
}

fn row_of(row: &rusqlite::Row<'_>) -> rusqlite::Result<Row> {
    let lib: i64 = row.get("lib")?;
    let series: Option<String> = row.get("series")?;
    Ok(Row {
        asset: row.get("asset")?,
        raw: row.get("raw")?,
        name: row.get("name")?,
        lib,
        title: row.get("title")?,
        kind: row.get("kind")?,
        poster: row.get("poster")?,
        details: row.get("details")?,
        season: row.get("season")?,
        episode: row.get("episode")?,
        series: series.as_deref().and_then(series_of).map(|mut series| {
            series.lib = lib;
            series
        }),
        tmdb: row.get("tmdb")?,
        year: row.get("year")?,
        added: row.get("added")?,
        missing: row.get("missing")?,
    })
}

fn series_of(text: &str) -> Option<Series> {
    let value: Json = serde_json::from_str(text).ok()?;
    let array = value.as_array()?;
    let group = array.get(1)?.as_str()?.to_owned();
    Some(Series {
        lib: 0,
        group,
        title: array.get(2).and_then(Json::as_str).unwrap_or("").to_owned(),
        year: array.get(3).and_then(Json::as_i64).map(|year| year as i32),
        tmdb: array.get(4).and_then(Json::as_i64),
    })
}

struct Meta {
    title: Option<String>,
    original_title: Option<String>,
    overview: Option<String>,
    rating: Option<f64>,
    runtime: Option<u64>,
    backdrop: Option<String>,
    backdrop_object: Option<String>,
    still: Option<String>,
    still_object: Option<String>,
    poster_object: Option<String>,
    episode_title: Option<String>,
    year: Option<i32>,
    genres: Vec<String>,
}

fn meta(text: &str) -> Meta {
    let value: Json = serde_json::from_str(text).unwrap_or(Json::Null);
    Meta {
        title: value["title"].as_str().map(str::to_owned),
        original_title: value["originalTitle"].as_str().map(str::to_owned),
        overview: value["overview"]
            .as_str()
            .filter(|text| !text.trim().is_empty())
            .map(str::to_owned),
        rating: value["rating"].as_f64().filter(|rating| *rating > 0.0),
        runtime: value["runtime"].as_u64().filter(|seconds| *seconds > 0),
        backdrop: value["backdrop"].as_str().map(str::to_owned),
        backdrop_object: value["backdropObject"]["objectId"].as_str().map(str::to_owned),
        still: value["still"].as_str().map(str::to_owned),
        still_object: value["stillObject"]["objectId"].as_str().map(str::to_owned),
        poster_object: value["posterObject"]["objectId"].as_str().map(str::to_owned),
        episode_title: value["episodeTitle"]
            .as_str()
            .map(str::trim)
            .filter(|title| !title.is_empty())
            .map(str::to_owned),
        year: value["year"].as_i64().map(|year| year as i32),
        genres: value["genres"]
            .as_array()
            .map(|rows| {
                rows.iter()
                    .filter_map(|row| {
                        row.as_str()
                            .or_else(|| row["name"].as_str())
                            .map(str::to_owned)
                    })
                    .collect()
            })
            .unwrap_or_default(),
    }
}

fn kind(row: &Row) -> MediaKind {
    if is_episode(row) {
        MediaKind::Episode
    } else {
        match row.kind.as_str() {
            "movie" => MediaKind::Movie,
            "tv" => MediaKind::Series,
            _ => MediaKind::Video,
        }
    }
}

fn is_episode(row: &Row) -> bool {
    row.kind == "tv" && row.season.is_some() && row.episode.is_some()
}

fn history<'a>(watched: &'a [(String, Watched)], row: &Row) -> Option<&'a Watched> {
    let item = item_id(row.asset);
    let legacy = legacy_id(&row.name, &row.raw);
    watched
        .iter()
        .find(|(key, _)| key == &item)
        .or_else(|| watched.iter().find(|(key, _)| key == &legacy))
        .map(|(_, entry)| entry)
}

fn ratio(entry: &Watched) -> f64 {
    if entry.duration == 0 {
        0.0
    } else {
        (entry.position as f64 / entry.duration as f64).clamp(0.0, 1.0)
    }
}

fn watched_done(entry: &Watched) -> bool {
    entry.duration > 0 && entry.position * 100 >= entry.duration.saturating_mul(95)
}

fn legacy_record(source_id: &str, key: &str, entry: &Watched) -> PlayRecord {
    PlayRecord {
        item_id: key.to_owned(),
        title: entry
            .title
            .clone()
            .or_else(|| legacy_name(key))
            .unwrap_or_else(|| key.to_owned()),
        source_id: source_id.to_owned(),
        series_title: entry.series.clone(),
        parent_id: entry.parent.clone(),
        series_id: None,
        season_number: entry.season,
        episode_number: entry.episode,
        poster_path: entry.poster.clone(),
        backdrop_path: None,
        position_seconds: entry.position,
        duration_seconds: entry.duration,
        last_played: (entry.at > 0).then_some(entry.at as i64),
    }
}

fn legacy_name(id: &str) -> Option<String> {
    let (_, encoded) = id.strip_prefix("f:")?.split_once(':')?;
    let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(encoded)
        .ok()?;
    String::from_utf8(bytes).ok()
}

fn lookup(query: &str) -> Lookup<'_> {
    let query = query.trim();
    if let Some(id) = query.strip_prefix("tmdb:") {
        if let Ok(id) = id.trim().parse() {
            return Lookup::Tmdb(id);
        }
    }
    if let Some(asset) = asset_of(query) {
        return Lookup::Asset(asset);
    }
    if let Some(raw) = query.strip_prefix("raw:") {
        if !raw.is_empty() {
            return Lookup::Raw(raw);
        }
    }
    if let Some(raw) = legacy_raw(query) {
        return Lookup::Raw(raw);
    }
    if query.is_empty() {
        Lookup::All
    } else {
        Lookup::Text(query)
    }
}

/// 文件条目 id。asset 由 (source, raw) 唯一决定,改名不换 id。
pub(crate) fn item_id(asset: i64) -> String {
    format!("c:{asset}")
}

pub(crate) fn asset_of(id: &str) -> Option<i64> {
    id.strip_prefix("c:")?.parse().ok()
}

fn legacy_id(name: &str, raw: &str) -> String {
    format!(
        "f:{raw}:{}",
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(name.as_bytes())
    )
}

fn legacy_raw(id: &str) -> Option<&str> {
    let mut parts = id.strip_prefix("f:")?.split(':');
    let raw = parts.next()?;
    parts.next()?;
    (!raw.is_empty()).then_some(raw)
}

/// 合成剧 id。分组来自扫描时的 series 列,同一库里稳定。
pub(crate) fn series_id(lib: i64, group: &str) -> String {
    format!(
        "s:{lib}:{}",
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(group.as_bytes())
    )
}

pub(crate) fn season_id(lib: i64, group: &str, season: i32) -> String {
    format!("{}:{season}", series_id(lib, group))
}

/// 解析 s: id:库、分组、可选的季号。
fn decode_children(id: &str) -> Option<(i64, String, Option<i32>)> {
    let rest = id.strip_prefix("s:")?;
    let (lib, rest) = rest.split_once(':')?;
    let lib = lib.parse().ok()?;
    let (group, season) = match rest.split_once(':') {
        Some((group, season)) => (group, Some(season.parse().ok()?)),
        None => (rest, None),
    };
    let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(group)
        .ok()?;
    Some((lib, String::from_utf8(bytes).ok()?, season))
}

/// 图片键带上海报摘要,换图后界面缓存自然失效。
pub(crate) fn art_key(asset: i64, art: &str, backdrop: bool) -> String {
    let mut hash: u64 = 0xcbf29ce484222325;
    for byte in art.as_bytes() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x100000001b3);
    }
    format!(
        "{}/{asset}-{hash:016x}",
        if backdrop { "catalogb" } else { "catalog" }
    )
}

/// 索引图片键里的 asset;不是 catalog 键时返回 None。
pub(crate) fn art_asset(key: &str) -> Option<(i64, bool)> {
    let (rest, backdrop) = match key.split_once('/') {
        Some(("catalog", rest)) => (rest, false),
        Some(("catalogb", rest)) => (rest, true),
        _ => return None,
    };
    let asset = rest.split('-').next()?.parse().ok()?;
    Some((asset, backdrop))
}

/// 网盘文件名里的分辨率标签。目录浏览、索引投影和播放共用一套。
pub(crate) fn resolution_label(name: &str) -> Option<String> {
    let lower = name.to_lowercase();
    if lower.contains("2160p") || lower.contains("4k") {
        Some("4K".to_owned())
    } else if lower.contains("1080p") {
        Some("1080p".to_owned())
    } else if lower.contains("720p") {
        Some("720p".to_owned())
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> (tempfile::TempDir, Catalog) {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("cloud-library.sqlite3");
        let db = Connection::open(&path).unwrap();
        db.execute_batch(
            "CREATE TABLE catalog_account(source TEXT PRIMARY KEY, owner TEXT NOT NULL);",
        )
        .unwrap();
        super::super::store::init(&db).unwrap();
        db.execute("INSERT INTO catalog_account VALUES('src','p115:hash')", [])
            .unwrap();
        db.execute_batch(
            "INSERT INTO library VALUES(1,'电影','auto',1,1,'[]');
             INSERT INTO root VALUES(1,1,'src','dro','{}');",
        )
        .unwrap();
        let catalog = Catalog::open(dir.path().to_str().unwrap(), "src", "p115:hash").unwrap();
        (dir, catalog)
    }

    fn write(dir: &tempfile::TempDir, sql: &str) {
        let db = Connection::open(dir.path().join("cloud-library.sqlite3")).unwrap();
        db.execute_batch(sql).unwrap();
    }

    fn movie(dir: &tempfile::TempDir, details: &str) {
        write(dir, &format!(
                "INSERT INTO asset VALUES(10,'src','f1','{{\"name\":\"流浪地球 (2019) 2160p.mkv\"}}');
                 INSERT INTO member(root,asset,title,kind,season,episode,series,parent,poster,details,added,seen,missing,online)
                 VALUES(1,10,'流浪地球','movie',NULL,NULL,NULL,'dro','','{{}}',5,5,0,0);
                 INSERT INTO catalog_meta(lib,asset,details,poster,poster_locked,state,message)
                 VALUES(1,10,'{details}','posters/a.jpg',0,'ok','');"
            ));
    }

    #[test]
    fn owner_mismatch_hides_the_whole_index() {
        let (dir, catalog) = fixture();
        movie(&dir, "{\"title\":\"流浪地球\",\"year\":2019,\"tmdbId\":535167}");
        assert!(Catalog::open(dir.path().to_str().unwrap(), "src", "p115:other").is_none());
        assert!(Catalog::open(dir.path().to_str().unwrap(), "src2", "p115:hash").is_none());
    }

    #[test]
    fn items_use_stable_ids_and_local_art_keys() {
        let (dir, catalog) = fixture();
        movie(&dir, "{\"title\":\"流浪地球\",\"year\":2019,\"tmdbId\":535167}");
        let items = catalog.items("src", &[], "", &[1], 0, 20).unwrap();
        assert_eq!(items.len(), 1);
        let item = &items[0];
        assert_eq!(item.id, "c:10");
        assert_eq!(item.tmdb_id.as_deref(), Some("535167"));
        assert_eq!(item.year, Some(2019));
        assert!(item.poster_path.as_deref().unwrap().starts_with("catalog/10-"));
        assert_eq!(item.parent_id, None);
    }

    #[test]
    fn episodes_project_the_series_id_and_parent() {
        let (dir, catalog) = fixture();
        write(&dir,
            "INSERT INTO asset VALUES(20,'src','e1','{\"name\":\"三体 S01E01.mkv\"}');
             INSERT INTO asset VALUES(21,'src','e2','{\"name\":\"三体 S01E02.mkv\"}');
             INSERT INTO member(root,asset,title,kind,season,episode,series,parent,poster,details,added,seen,missing,online)
             VALUES(1,20,'三体','tv',1,1,'[\"src\",\"grp\",\"三体\",2023,108225]','dro','','{}',2,2,0,0),
                   (1,21,'三体','tv',1,2,'[\"src\",\"grp\",\"三体\",2023,108225]','dro','','{}',3,3,0,0);",
        );
        let series = series_id(1, "grp");
        let items = catalog.items("src", &[], "", &[1], 0, 20).unwrap();
        assert_eq!(items.len(), 2);
        assert!(items
            .iter()
            .all(|item| item.tmdb_id.as_deref() == Some("108225")));
        assert!(items
            .iter()
            .all(|item| item.parent_id.as_deref() == Some(series.as_str())));
        assert_eq!(items[0].season_number, Some(1));

        let episodes = catalog
            .children(
                "src",
                &[],
                &series,
                0,
                50,
                &ListQuery {
                    kinds: vec!["episode".into()],
                    recursive: true,
                    ..ListQuery::default()
                },
            )
            .unwrap()
            .unwrap();
        assert_eq!(episodes.items.len(), 2);
        assert_eq!(episodes.items[1].episode_number, Some(2));

        let seasons = catalog
            .children("src", &[], &series, 0, 50, &ListQuery::default())
            .unwrap()
            .unwrap();
        assert_eq!(seasons.items.len(), 1);
        assert_eq!(seasons.items[0].kind, MediaKind::Season);
        assert_eq!(seasons.items[0].parent_id.as_deref(), Some(series.as_str()));
        assert_eq!(seasons.items[0].season_number, Some(1));
    }

    #[test]
    fn rename_keeps_history_under_the_stable_id_and_removes_both_keys() {
        let (dir, catalog) = fixture();
        movie(&dir, "{\"title\":\"流浪地球\",\"year\":2019,\"tmdbId\":535167}");
        let old = legacy_id("流浪地球 (2019) 2160p.mkv", "f1");
        let records = catalog.records(
            "src",
            vec![(
                old.clone(),
                Watched {
                    position: 600,
                    duration: 7200,
                    at: 99,
                    ..Watched::default()
                },
            )],
        );
        assert_eq!(records.len(), 1);
        assert_eq!(records[0].item_id, "c:10");
        assert_eq!(records[0].title, "流浪地球 (2019)");
        assert_eq!(records[0].position_seconds, 600);
        let keys = catalog.progress_keys("c:10");
        assert!(keys.contains(&"c:10".to_owned()));
        assert!(keys.contains(&old));
    }
}
