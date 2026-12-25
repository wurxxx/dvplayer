use std::sync::Mutex;
use std::thread;

use serde_json::{json, Value};

use super::{native_error, net, send_http, MediaError, RequestContext, Result};

pub(super) const MAX_PAYLOAD_BYTES: usize = 1024 * 1024;
const MAX_REQUESTS: usize = 16;
const MAX_CONCURRENCY: usize = 6;

pub(super) fn run(ctx: &RequestContext<'_>, payload: &Value) -> Result<Value> {
    let requests = payload
        .get("requests")
        .and_then(Value::as_array)
        .filter(|items| items.len() <= MAX_REQUESTS)
        .ok_or_else(|| native_error("INVALID_ARGUMENT", "请传入请求数组，每批最多 16 项"))?;
    let concurrency = match payload.get("options") {
        None => MAX_CONCURRENCY,
        Some(Value::Object(options)) => match options.get("concurrency") {
            None => MAX_CONCURRENCY,
            Some(value) => value
                .as_u64()
                .filter(|n| (1..=MAX_CONCURRENCY as u64).contains(n))
                .ok_or_else(|| native_error("INVALID_ARGUMENT", "并发数必须是 1 到 6 的整数"))? as usize,
        },
        _ => return Err(native_error("INVALID_ARGUMENT", "批量请求选项必须是对象")),
    };
    net::check_cancel(ctx)?;
    if requests.is_empty() {
        return Ok(Value::Array(Vec::new()));
    }

    // 按项均分解压后的响应预算，不让完成顺序决定哪一项超限。
    let limit = net::MAX_RESPONSE_BYTES / requests.len();
    let mut results = vec![Value::Null; requests.len()];
    let pending = Mutex::new(requests.iter().zip(&mut results));
    let work = || {
        while net::check_cancel(ctx).is_ok() {
            // 仅领取任务时加锁。每个请求独占原位置的输出槽，线程不接触 QuickJS。
            let next = pending.lock().unwrap_or_else(|p| p.into_inner()).next();
            let Some((request, slot)) = next else { break };
            *slot = match send_http(ctx, "http.batch", request, limit) {
                Ok(value) => Value::Object(serde_json::Map::from_iter([
                    ("ok".into(), Value::Bool(true)),
                    ("value".into(), value),
                ])),
                Err(MediaError::Custom { code, message, retryable }) => json!({
                    "ok": false, "error": { "code": code, "message": message, "retryable": retryable }
                }),
                Err(_) => json!({
                    "ok": false, "error": { "code": "ERROR", "message": "HTTP 请求失败", "retryable": false }
                }),
            };
        }
    };
    thread::scope(|scope| -> Result<()> {
        for _ in 1..concurrency.min(requests.len()) {
            thread::Builder::new()
                .spawn_scoped(scope, &work)
                .map_err(|_| native_error("HOST_ERROR", "无法启动批量请求线程"))?;
        }
        work();
        Ok(())
    })?;
    net::check_cancel(ctx)?;
    Ok(Value::Array(results))
}

#[cfg(test)]
mod tests {
    use std::io::{BufRead, BufReader, ErrorKind, Write};
    use std::net::TcpListener;
    use std::sync::Arc;
    use std::time::{Duration, Instant};

    use super::super::{InstanceState, JsInstance, NetworkPolicy, ScriptKind};
    use super::*;

    fn instance() -> JsInstance {
        let script = br#"
            dvplayer.registerSource({
              schema: 2, revision: 1, id: 'dvplayer.test.batch', name: 'Batch', version: '1',
              async home(env, req) {
                const requests = Array.from({ length: 6 }, (_, i) => ({ url: req.base + '/' + i }));
                const results = await env.http.batch(requests);
                return { sections: results.map((r, i) => {
                  if (!r.ok) throw r.error;
                  return { id: String(i), title: r.value.data, items: [] };
                }) };
              },
              async list(env, req) { return env.http.batch(req.requests, req.options); }
            });
        "#;
        JsInstance::new(ScriptKind::DvPlayer, script.to_vec(), Arc::new(Mutex::new(InstanceState::default())))
    }

    #[test]
    fn batch_home_six_requests_in_parallel() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let policy = NetworkPolicy::new(["127.0.0.1".into()], true, String::new()).with_loopback();
        let instance = instance();
        thread::scope(|scope| {
            scope.spawn(|| {
                let deadline = Instant::now() + Duration::from_secs(3);
                for _ in 0..6 {
                    let mut stream = loop {
                        match listener.accept() {
                            Ok((stream, _)) => break stream,
                            Err(e) if e.kind() == ErrorKind::WouldBlock && Instant::now() < deadline => {
                                thread::sleep(Duration::from_millis(1));
                            }
                            Err(e) => panic!("accept: {e}"),
                        }
                    };
                    scope.spawn(move || {
                        stream.set_nonblocking(false).unwrap();
                        stream.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
                        let mut lines = BufReader::new(&stream).lines();
                        let request = lines.next().unwrap().unwrap();
                        let id = request.split_whitespace().nth(1).unwrap().strip_prefix('/').unwrap();
                        while !lines.next().unwrap().unwrap().is_empty() {}
                        thread::sleep(Duration::from_millis(300));
                        write!(stream, "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nConnection: close\r\n\r\n{id}").unwrap();
                    });
                }
            });
            let start = Instant::now();
            let home = instance.call(
                "home", json!({ "base": base }), json!({}), json!({ "http": true }), true,
                policy, net::CancelToken::new(), Duration::from_secs(3),
            ).unwrap();
            let elapsed = start.elapsed();
            eprintln!("batch home (6 x 300 ms): {elapsed:?}");
            let titles: Vec<_> = home["sections"].as_array().unwrap().iter().map(|s| s["title"].as_str().unwrap()).collect();
            assert_eq!(titles, ["0", "1", "2", "3", "4", "5"]);
            assert!(elapsed <= Duration::from_millis(550), "{elapsed:?}");
        });
    }

    #[test]
    fn batch_requires_http_and_checks_each_domain() {
        let instance = instance();
        let call = |caps| instance.call(
            "list", json!({ "requests": [{ "url": "https://blocked.invalid/" }, { "url": "/relative" }] }),
            json!({}), caps, true, NetworkPolicy::new([], false, String::new()),
            net::CancelToken::new(), Duration::from_secs(2),
        );
        assert!(matches!(call(json!({})), Err(MediaError::Custom { code, .. }) if code == "NOT_ALLOWED"));
        let results = call(json!({ "http": true })).unwrap();
        assert_eq!(results[0]["error"]["code"], "DOMAIN_NOT_ALLOWED");
        assert_eq!(results[1]["error"]["code"], "INVALID_URL");
    }

    #[test]
    fn batch_preserves_order_and_limits_response_bytes() {
        let url = "https://example.invalid/item?q=1";
        let fixture = net::HttpFixture::new("POST", url, 404, Default::default(), vec![0xff]).unwrap();
        let large = net::HttpFixture::new(
            "GET", url, 200, Default::default(), vec![b'a'; net::MAX_RESPONSE_BYTES / 4 + 1],
        ).unwrap();
        let small = net::HttpFixture::new("PUT", url, 200, Default::default(), vec![b'b'; 13]).unwrap();
        let policy = NetworkPolicy::new([], false, String::new()).with_fixtures(vec![fixture, large, small]);
        let ctx = RequestContext { policy: &policy, cancel: &net::CancelToken::new(), deadline: Instant::now() + Duration::from_secs(2) };
        let results = run(&ctx, &json!({ "requests": [
            { "method": "PUT", "url": url, "maxResponseBytes": 12 },
            { "method": "POST", "url": "https://example.invalid/item", "query": { "q": 1 }, "responseType": "base64" },
            { "method": "POST", "url": url },
            { "url": url }
        ], "options": { "concurrency": 2 } })).unwrap();
        assert_eq!(results[0]["error"]["code"], "RESPONSE_TOO_LARGE");
        assert_eq!(results[1]["ok"], true);
        assert_eq!(results[1]["value"]["data"], "/w==");
        assert_eq!(results[1]["value"]["status"], 404);
        assert_eq!(results[2]["error"]["code"], "INVALID_RESPONSE");
        assert_eq!(results[3]["error"]["code"], "RESPONSE_TOO_LARGE");
    }

    #[test]
    fn batch_bounds_payload_and_expanded_query() {
        let oversized = json!({ "requests": [{ "url": "https://example.invalid/", "bodyBase64": "A".repeat(MAX_PAYLOAD_BYTES) }] });
        let result = instance().call(
            "list", oversized, json!({}), json!({ "http": true }), true,
            NetworkPolicy::new([], false, String::new()), net::CancelToken::new(), Duration::from_secs(2),
        );
        assert!(matches!(result, Err(MediaError::Custom { code, .. }) if code == "INVALID_ARGUMENT"));

        let policy = NetworkPolicy::new([], false, String::new());
        let ctx = RequestContext {
            policy: &policy,
            cancel: &net::CancelToken::new(),
            deadline: Instant::now() + Duration::from_secs(2),
        };
        let result = run(&ctx, &json!({ "requests": [{
            "url": "https://example.invalid/", "query": { ("a".repeat(1024)): vec![""; 1025] }
        }] })).unwrap();
        assert_eq!(result[0]["error"]["code"], "INVALID_ARGUMENT");
    }

    #[test]
    fn batch_rejects_invalid_limits_and_stopped_calls() {
        let policy = NetworkPolicy::new([], false, String::new());
        let cancel = net::CancelToken::new();
        let mut ctx = RequestContext { policy: &policy, cancel: &cancel, deadline: Instant::now() + Duration::from_secs(2) };
        assert_eq!(run(&ctx, &json!({ "requests": [] })).unwrap(), json!([]));
        for invalid in [
            json!({ "requests": {} }),
            json!({ "requests": vec![Value::Null; MAX_REQUESTS + 1] }),
            json!({ "requests": [], "options": { "concurrency": 0 } }),
            json!({ "requests": [], "options": { "concurrency": 7 } }),
            json!({ "requests": [], "options": { "concurrency": 1.5 } }),
        ] {
            assert!(matches!(run(&ctx, &invalid), Err(MediaError::Custom { code, .. }) if code == "INVALID_ARGUMENT"));
        }
        let request = json!({ "requests": [{ "url": "https://blocked.invalid" }] });
        ctx.deadline = Instant::now();
        assert!(matches!(run(&ctx, &request), Err(MediaError::Custom { code, .. }) if code == "TIMEOUT"));
        ctx.deadline += Duration::from_secs(2);
        cancel.cancel();
        assert!(matches!(run(&ctx, &request), Err(MediaError::Custom { code, .. }) if code == "CANCELLED"));
    }
}
