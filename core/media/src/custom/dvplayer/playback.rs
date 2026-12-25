use super::*;

impl DvPlayerAdapter {
    pub(super) fn remember_lines(&self, item_id: &str, lines: &[Value]) {
        if self.definition.schema != protocol::SCHEMA_V2 {
            return;
        }
        let mut cache = self.lines.lock().unwrap_or_else(|p| p.into_inner());
        if lines.len() < 2 {
            cache.remove(item_id);
            return;
        }
        if cache.len() >= 64 && !cache.contains_key(item_id) {
            cache.pop_first();
        }
        let rows = lines.iter().enumerate().map(|(index, line)| {
            let id = line["id"].as_str().expect("validated line");
            crate::models::ItemSource {
                item_id: if index == 0 { item_id.to_owned() } else {
                    format!("{item_id}!{}", codec::encode("r", &[id.to_owned()]))
                },
                label: Some(line["name"].as_str().filter(|s| !s.is_empty()).unwrap_or(id).to_owned()),
                source_id: self.source_id.clone(),
                source_name: self.definition.name.clone(),
                resolution: None,
                progress: 0.0,
                available: true,
            }
        }).collect();
        cache.insert(item_id.to_owned(), rows);
    }

    pub(in crate::custom) fn versions(&self, item_id: &str) -> Vec<crate::models::ItemSource> {
        self.lines.lock().unwrap_or_else(|p| p.into_inner())
            .get(play_unit(item_id)).cloned().unwrap_or_default()
    }

    pub fn play_plan(&self, item_id: &str) -> Result<PlayPlan> {
        let line = if let Some((_, suffix)) = item_id.split_once('!') {
            let (tag, mut parts) = codec::decode(suffix)?;
            if self.definition.schema != protocol::SCHEMA_V2 || tag != "r" || parts.len() != 1 || parts[0].is_empty() {
                return Err(not_found("播放线路无效，请重新选择"));
            }
            parts.pop()
        } else {
            None
        };
        let item_id = play_unit(item_id);
        let (raw_id, kind) = decode_item_id(item_id, self.definition.schema, "条目标识无效，请重新打开")?;
        let raw_id = &raw_id;
        let reference = request_ref(raw_id, kind, self.definition.schema);
        let mut req = json!({ "itemId": reference.clone(), "id": reference, "purpose": "play" });
        if let Some(id) = &line {
            req["lineId"] = json!(id);
        }
        // 播放解析阶段可能预读媒体初始化数据；与 protocol_policy(Method::Play) 保持一致。
        let value = self.call_auto(Method::Play, req, PLAY_TIMEOUT, self.protocol_policy(Method::Play))?;
        let sources = value
            .get("sources")
            .and_then(Value::as_array)
            .ok_or_else(|| invalid_response("播放响应缺少 sources"))?;
        if sources.is_empty() || sources.len() > MAX_STREAMS {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "没有可播放的媒体线路".into(),
                retryable: false,
            });
        }
        let policy = self.media_policy();
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let progress = state.progress.get(item_id).cloned();
        let meta = state.meta.get(item_id).cloned();
        drop(state);
        if line.is_none() && sources.len() > 1 {
            self.remember_lines(item_id, sources);
        }
        let mut last_error: Option<MediaError> = None;
        for source in sources {
            if let Some(id) = &line {
                if source.get("id").and_then(Value::as_str) != Some(id.as_str()) {
                    continue;
                }
            } else if self.definition.schema == protocol::SCHEMA_V2 && last_error.is_some() {
                break;
            }
            let Some(obj) = source.as_object() else { continue };
            let raw_url = obj.get("url").and_then(Value::as_str).unwrap_or("").trim();
            if raw_url.is_empty() {
                continue;
            }
            let url = match net::authorize_url(&policy, raw_url) {
                Ok(url) => url,
                Err(err) => {
                    last_error = Some(err);
                    continue;
                }
            };
            let (audio_url, decryption_key) = match cenc_playback(obj, &policy) {
                Ok(value) => value,
                Err(err) => {
                    last_error = Some(err);
                    continue;
                }
            };
            let headers = parse_headers(obj.get("headers"))?;
            let name = obj.get("name").and_then(Value::as_str).map(|s| s.chars().take(160).collect::<String>());
            let mime = obj.get("mime").and_then(Value::as_str).unwrap_or("").to_string();
            let stream_id = obj.get("id").and_then(codec::scalar_to_string).unwrap_or_else(|| "main".into());
            let manifest = obj.get("manifest").and_then(Value::as_str).map(|s| s.to_string());
            let processor = obj.get("processor").and_then(Value::as_object).map(|proc| MediaProcessor {
                playlist: proc.get("playlist").and_then(Value::as_bool).unwrap_or(false),
                request: proc.get("request").and_then(Value::as_bool).unwrap_or(false),
                context: proc.get("context").cloned().unwrap_or(Value::Null),
            });
            let source = PlaySource {
                item_id: item_id.to_string(),
                title: name.clone().unwrap_or_else(|| meta.as_ref().map(|m| m.title.clone()).unwrap_or_default()),
                url,
                headers: headers.clone(),
                is_direct: true,
                disc: false,
                media_guid: codec::encode("m", &[self.source_id.clone(), raw_id.to_string(), stream_id]),
                video_guid: None,
                audio_guid: None,
                subtitle_guid: None,
                position_seconds: progress.as_ref().map(|p| p.position_seconds).unwrap_or(0),
                duration_seconds: progress.as_ref().map(|p| p.duration_seconds).unwrap_or(0),
                overview: meta.as_ref().and_then(|m| m.overview.clone()),
                poster_path: meta.as_ref().and_then(|m| m.poster_path.clone()),
                resolution: name.as_deref().and_then(parse_resolution),
                color_range: None,
                dolby_vision: false,
                dv_profile: None,
                video_codec: None,
                audio_codec: None,
                audio_streams: Vec::new(),
                subtitle_streams: Vec::new(),
                proxy: self.proxy.clone(),
                audio_url,
                decryption_key,
            };
            return Ok(PlayPlan {
                source,
                processor,
                manifest,
                mime,
                stream_headers: headers,
            });
        }
        Err(last_error.unwrap_or_else(|| MediaError::Custom {
            code: "UNSUPPORTED".into(),
            message: "没有可播放的媒体线路".into(),
            retryable: false,
        }))
    }

    pub fn media_playlist(&self, context: &Value) -> Result<Value> {
        if !self.definition.has_media_playlist {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个源没有动态媒体清单".into(),
                retryable: false,
            });
        }
        let req = json!({ "context": context });
        self.call_auto(Method::MediaPlaylist, req, PROBE_TIMEOUT, self.media_policy())
    }

    pub fn media_request(&self, context: &Value, url: &str, headers: &BTreeMap<String, String>) -> Result<(String, BTreeMap<String, String>)> {
        if !self.definition.has_media_request {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "这个源没有逐请求媒体回调".into(),
                retryable: false,
            });
        }
        let req = json!({ "context": context, "url": url, "headers": headers });
        let value = self.call_auto(Method::MediaRequest, req, NORMAL_TIMEOUT, self.media_policy())?;
        let obj = value.as_object().ok_or_else(|| invalid_response("媒体回调响应不是对象"))?;
        let out_url = obj.get("url").and_then(Value::as_str).unwrap_or(url);
        let out_url = net::authorize_url(&self.media_policy(), out_url.trim())?;
        let mut out_headers = BTreeMap::new();
        if let Some(map) = obj.get("headers") {
            let parsed = parse_headers(Some(map))?;
            for header in parsed {
                out_headers.insert(header.name, header.value);
            }
        }
        Ok((out_url, out_headers))
    }
}

/// 受保护媒体（ClearKey CENC）的播放参数：
/// - `cencDash`：音视频各一条自初始化 fMP4，播放端把音轨通过 mpv `--audio-file`
///   挂到视频轨上，并把 ClearKey 交给 lavf 的 mov 解封装解密；
/// - `cenc`：原生单个加密 MP4，直接原地址 + ClearKey 解密；
/// 解密只使用源脚本返回的短时密钥，不固化到配置或日志。
fn cenc_playback(obj: &Map<String, Value>, policy: &NetworkPolicy) -> Result<(String, String)> {
    if let Some(dash) = obj.get("cencDash").and_then(Value::as_object) {
        let audio_raw = dash
            .get("audio")
            .and_then(Value::as_object)
            .and_then(|audio| audio.get("url"))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|value| !value.is_empty())
            .ok_or_else(|| invalid_response("加密 DASH 缺少音轨地址"))?;
        let audio_url = net::authorize_url(policy, audio_raw)?;
        let mut key: Option<String> = None;
        let keys = dash
            .get("keys")
            .and_then(Value::as_array)
            .ok_or_else(|| invalid_response("加密 DASH 缺少密钥"))?;
        for item in keys {
            let raw = item.get("key").and_then(Value::as_str).unwrap_or("").trim().to_ascii_lowercase();
            if raw.len() != 32 || !raw.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(invalid_response("加密 DASH 密钥无效"));
            }
            if let Some(existing) = &key {
                if existing != &raw {
                    return Err(MediaError::Custom {
                        code: "UNSUPPORTED".into(),
                        message: "多密钥受保护媒体暂不支持播放".into(),
                        retryable: false,
                    });
                }
            } else {
                key = Some(raw);
            }
        }
        let key = key.ok_or_else(|| invalid_response("加密 DASH 缺少密钥"))?;
        return Ok((audio_url, key));
    }
    if let Some(cenc) = obj.get("cenc").and_then(Value::as_object) {
        let key = cenc.get("key").and_then(Value::as_str).unwrap_or("").trim().to_ascii_lowercase();
        if key.len() != 32 || !key.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(MediaError::Custom {
                code: "UNSUPPORTED".into(),
                message: "受保护媒体缺少可用解密密钥".into(),
                retryable: false,
            });
        }
        return Ok((String::new(), key));
    }
    Ok((String::new(), String::new()))
}

fn parse_resolution(name: &str) -> Option<String> {
    let lower = name.to_ascii_lowercase();
    for candidate in ["4320p", "2160p", "1440p", "1080p", "720p", "576p", "480p", "4k", "8k"] {
        if lower.contains(candidate) {
            return Some(candidate.to_ascii_uppercase());
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cenc_playback_returns_audio_track_and_single_clear_key() {
        let policy = NetworkPolicy::new(Vec::new(), false, String::new()).with_public_hosts();
        let key = "00112233445566778899aabbccddeeff";
        let obj = json!({
            "cencDash": {
                "type": "cenc-dash",
                "keys": [{"kid": "kid1", "key": key}],
                "video": {"url": "https://example.com/v.mp4"},
                "audio": {"url": "https://example.com/a.mp4"}
            }
        });
        let parsed = cenc_playback(obj.as_object().unwrap(), &policy).unwrap();
        assert_eq!(parsed.0, "https://example.com/a.mp4");
        assert_eq!(parsed.1, key);

        let cenc = json!({"cenc": {"type": "cenc-mp4", "key": key}});
        let parsed = cenc_playback(cenc.as_object().unwrap(), &policy).unwrap();
        assert!(parsed.0.is_empty());
        assert_eq!(parsed.1, key);

        let multi = json!({
            "cencDash": {
                "keys": [{"key": key}, {"key": "ffeeddccbbaa99887766554433221100"}],
                "audio": {"url": "https://example.com/a.mp4"}
            }
        });
        let err = cenc_playback(multi.as_object().unwrap(), &policy).unwrap_err();
        assert!(matches!(err, MediaError::Custom { ref code, .. } if code == "UNSUPPORTED"));
    }
}
