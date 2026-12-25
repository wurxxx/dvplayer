// 纯合成直播源：频道、节目单和回看地址均来自 live.test.json，不出网。
const API = "https://api.example.com";

function refId(req) {
  const value = req.id || req.itemId || req.channelId || req.ref || req.playItemId;
  if (value && typeof value === "object") return String(value.id || "");
  return String(value || "");
}

function cursorOf(req) {
  return req.cursor ? String(req.cursor) : "1";
}

async function getJson(env, url) {
  const response = await env.http.get(url, { responseType: "text" });
  if (response.status < 200 || response.status >= 300) {
    env.fail("UPSTREAM_ERROR", "上游请求失败");
  }
  try {
    return JSON.parse(response.data);
  } catch (_) {
    env.fail("INVALID_RESPONSE", "上游响应不是 JSON");
  }
}

async function liveDetail(env, req) {
  const id = refId(req);
  if (!id) env.fail("INVALID_REQUEST", "缺少频道 ID");
  return getJson(env, API + "/live/detail/" + encodeURIComponent(id));
}

dvplayer.registerSource({
  schema: 2,
  revision: 1,
  id: "dvplayer.samples.live",
  name: "合成直播源",
  version: "1.0.0",
  publisher: "DVPlayer Samples",
  description: "用于频道、跨日节目单和合法回看协议测试的纯合成直播源",
  features: ["home", "list", "detail", "play", "programmes", "resolveMeta"],
  permissions: {
    domains: ["api.example.com"],
    mediaDomains: ["media.example.com"],
    imageDomains: ["img.example.com"],
    capabilities: ["http", "live"]
  },

  async home(env, req) {
    return getJson(env, API + "/live/home");
  },

  async list(env, req) {
    return getJson(env, API + "/live/channels/" + encodeURIComponent(cursorOf(req)));
  },

  detail: liveDetail,
  resolveMeta: liveDetail,

  async play(env, req) {
    const id = refId(req);
    if (!id) env.fail("INVALID_REQUEST", "缺少播放单元 ID");
    if (id === "news-future") env.fail("NOT_ALLOWED", "未来节目不可回看");
    return getJson(env, API + "/live/play/" + encodeURIComponent(id));
  },

  async programmes(env, req) {
    const id = refId(req);
    if (!id) env.fail("INVALID_REQUEST", "缺少频道 ID");
    return getJson(env, API + "/live/programmes/" + encodeURIComponent(id));
  }
});
