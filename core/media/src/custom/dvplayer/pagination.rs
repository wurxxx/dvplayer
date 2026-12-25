//! v2 的客户端游标只引用本实例的分页记录，不把脚本游标交给客户端。
use super::*;
use sha2::{Digest, Sha256};
use std::{collections::VecDeque, time::Instant};

const MAX_QUERIES: usize = 16;
const MAX_PAGES: usize = 64;
const MAX_IDS: usize = 32_768;
const REPLAY_BYTES: usize = 1024 * 1024;
const TTL: Duration = Duration::from_secs(300);
type Fingerprint = [u8; 32];

pub(super) fn expired() -> MediaError {
    MediaError::Custom {
        code: "INVALID_REQUEST".into(),
        message: "分页已过期，请刷新列表".into(),
        retryable: false,
    }
}

#[derive(Default)]
pub(super) struct Index {
    generation: u64,
    queries: VecDeque<Chain>,
}

struct Chain {
    key: Fingerprint,
    generation: u64,
    at: Instant,
    ids: HashSet<Fingerprint>,
    cursors: HashSet<Fingerprint>,
    pages: VecDeque<Record>,
}

struct Record {
    number: i32,
    digest: Fingerprint,
    // 只有这页的下一页才能使用这一对游标。
    next: Option<(String, String)>,
    more: bool,
    replay: Option<Arc<Vec<u8>>>,
}

impl Index {
    fn begin(&mut self, key: Fingerprint, first: bool) -> Result<&mut Chain> {
        self.queries.retain(|chain| chain.at.elapsed() < TTL);
        let mut chain = match self.queries.iter().position(|chain| chain.key == key) {
            Some(i) => self.queries.remove(i).unwrap(),
            None if first => Chain {
                key,
                generation: 0,
                at: Instant::now(),
                ids: HashSet::new(),
                cursors: HashSet::new(),
                pages: VecDeque::new(),
            },
            None => return Err(expired()),
        };
        if first {
            self.generation += 1;
            chain.generation = self.generation;
        }
        if self.queries.len() == MAX_QUERIES {
            self.queries.pop_front();
        }
        chain.at = Instant::now();
        self.queries.push_back(chain);
        Ok(self.queries.back_mut().unwrap())
    }
}

impl Chain {
    fn record(&self, number: i32) -> Option<&Record> {
        self.pages.iter().find(|record| record.number == number)
    }

    fn previous(&self, page: i32) -> Result<&Record> {
        self.record(page - 1).filter(|record| record.more).ok_or_else(expired)
    }

    fn accept(
        &mut self,
        result: &mut Paged<MediaItem>,
        digest: Fingerprint,
        ids: Vec<Fingerprint>,
        replay: Option<Arc<Vec<u8>>>,
    ) -> Result<()> {
        let number = result.page;
        if number == 1 && self.record(1).is_none_or(|r| r.digest != digest) {
            self.pages.clear();
            self.ids.clear();
            self.cursors.clear();
        }
        if let Some(record) = self.record(number) {
            // 并发请求或重放缓存未命中：不得用变化后的结果改写已签发的下一页。
            if record.digest != digest {
                return Err(expired());
            }
            result.next_cursor = record.next.as_ref().map(|(token, _)| token.clone());
            result.has_more = Some(record.more);
            return Ok(());
        }
        if ids.iter().any(|id| self.ids.contains(id)) {
            return Err(invalid_response("不同分页包含重复条目 ID"));
        }
        if self.ids.len() + ids.len() > MAX_IDS {
            return Err(invalid_response("列表条目过多，请缩小筛选范围"));
        }
        let more = result.has_more();
        let next = if let Some(raw) = result.next_cursor.take() {
            let mut bytes = [0; 16];
            getrandom::fill(&mut bytes).map_err(|_| MediaError::Other("随机源不可用".into()))?;
            if !self.cursors.insert(Sha256::digest(raw.as_bytes()).into()) {
                return Err(invalid_response("分页游标重复"));
            }
            let token = format!("{:032x}", u128::from_be_bytes(bytes));
            result.next_cursor = Some(token.clone());
            Some((token, raw))
        } else {
            None
        };
        self.ids.extend(ids);
        if self.pages.len() == MAX_PAGES {
            self.pages.pop_front();
        }
        self.pages.push_back(Record { number, digest, next, more, replay });
        let mut remaining = REPLAY_BYTES;
        for record in self.pages.iter_mut().rev() {
            if let Some(data) = &record.replay {
                if data.len() <= remaining {
                    remaining -= data.len();
                } else {
                    record.replay = None;
                }
            }
        }
        Ok(())
    }
}

impl DvPlayerAdapter {
    pub(super) fn fetch_page(
        &self,
        method: Method,
        mut req: Map<String, Value>,
        page: i32,
        page_size: i32,
        query: &ListQuery,
        parent: Option<&str>,
    ) -> Result<Paged<MediaItem>> {
        req.insert("pageSize".into(), json!(page_size));
        req.insert("refresh".into(), json!(false));
        let filters = self.query_filters(query);
        if !filters.is_empty() {
            req.insert("filters".into(), Value::Object(filters));
        }
        let fetch = |mut req: Map<String, Value>, cursor: Option<&str>| {
            req.insert("page".into(), json!(page));
            if let Some(raw) = cursor {
                req.insert("cursor".into(), json!(raw));
            }
            let value = self.call_auto(method, Value::Object(req), NORMAL_TIMEOUT, self.policy())?;
            self.parse_paged(&value, page, page_size, parent.map(str::to_owned), cursor)
        };
        if self.definition.schema != protocol::SCHEMA_V2 {
            return fetch(req, query.cursor.as_deref().filter(|s| !s.is_empty()));
        }
        if let Some(sort) = query.sort.as_deref().filter(|sort| !sort.is_empty()) {
            req.insert("sort".into(), json!(sort));
        }
        req.insert("descending".into(), json!(query.descending));
        let mut hash = Sha256::new();
        serde_json::to_writer(&mut hash, &(
            &self.source_id, &self.manifest.fingerprint, self.definition.schema,
            self.definition.revision, &self.definition.version, method.as_str(),
            &req, &query.kinds, query.recursive,
        ))?;
        let key = hash.finalize().into();
        if page == 1 && query.cursor.is_some() {
            return Err(expired());
        }
        let (generation, previous) = {
            let mut index = self.pages.lock().unwrap_or_else(|p| p.into_inner());
            let chain = index.begin(key, page == 1)?;
            let previous = if page == 1 {
                None
            } else {
                // 旧客户端只传页码，也必须有前一页签发的记录。
                let previous = chain.previous(page)?;
                if let Some(token) = query.cursor.as_ref() {
                    if previous.next.as_ref().is_none_or(|(issued, _)| issued != token) {
                        return Err(expired());
                    }
                }
                if let Some(record) = chain.record(page) {
                    if let Some(bytes) = &record.replay {
                        let bytes = Arc::clone(bytes);
                        let next = record.next.as_ref().map(|(token, _)| token.clone());
                        let more = record.more;
                        drop(index);
                        let mut result: Paged<MediaItem> = serde_json::from_slice(&bytes)?;
                        result.next_cursor = next;
                        result.has_more = Some(more);
                        return Ok(result);
                    }
                }
                previous.next.clone()
            };
            (chain.generation, previous)
        };
        let mut result = fetch(req, previous.as_ref().map(|(_, raw)| raw.as_str()))?;
        let bytes = serde_json::to_vec(&result)?;
        let digest = Sha256::digest(&bytes).into();
        let replay = (page > 1 && bytes.len() <= REPLAY_BYTES).then(|| Arc::new(bytes));
        let ids = result.items.iter().map(|item| Sha256::digest(item.id.as_bytes()).into()).collect();
        let mut index = self.pages.lock().unwrap_or_else(|p| p.into_inner());
        let chain = index.queries.iter_mut().find(|c| c.generation == generation).ok_or_else(expired)?;
        if let Some(pair) = previous {
            let issued = chain.previous(page)?;
            if issued.next.as_ref() != Some(&pair) {
                return Err(expired());
            }
        }
        chain.accept(&mut result, digest, ids, replay)?;
        Ok(result)
    }
}
