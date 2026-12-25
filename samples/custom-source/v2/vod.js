// 纯合成点播源：所有域名均为示例域名，配合 vod.test.json 离线运行。
const API = "https://api.example.com";

function refId(req) {
  const value = req.id || req.itemId || req.ref || req.playItemId;
  if (value && typeof value === "object") return String(value.id || "");
  return String(value || "");
}

function cursorOf(req) {
  return req.cursor ? String(req.cursor) : "1";
}

function genreOf(req) {
  return req.filters && req.filters.genre ? String(req.filters.genre) : "all";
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

async function vodDetail(env, req) {
  const id = refId(req);
  if (!id) env.fail("INVALID_REQUEST", "缺少条目 ID");
  return getJson(env, API + "/vod/detail/" + encodeURIComponent(id));
}

dvplayer.registerSource({
  schema: 2,
  revision: 1,
  id: "dvplayer.samples.vod",
  name: "合成点播源",
  version: "1.0.0",
  publisher: "DVPlayer Samples",
  description: "用于作者工具和客户端协议测试的纯合成点播源",
  features: ["home", "filters", "list", "search", "detail", "children", "play", "resolveMeta"],
  permissions: {
    domains: ["api.example.com"],
    mediaDomains: ["media.example.com"],
    imageDomains: ["img.example.com"],
    capabilities: ["http"],
    optionalCapabilities: ["storage"]
  },
  settings: {
    fields: [{
      key: "region",
      label: "地区",
      type: "select",
      options: [
        { value: "us", label: "US" },
        { value: "eu", label: "EU" }
      ],
      default: "us"
    }]
  },

  async home(env, req) {
    const data = await getJson(env, API + "/vod/home");
    data.region = String(env.settings.region || "us");
    return data;
  },

  async filters(env, req) {
    return getJson(env, API + "/vod/filters/" + encodeURIComponent(genreOf(req)));
  },

  async list(env, req) {
    const url = API + "/vod/list/" + encodeURIComponent(genreOf(req)) + "/" + encodeURIComponent(cursorOf(req));
    return getJson(env, url);
  },

  async search(env, req) {
    const query = String(req.query || "").trim();
    if (!query) return { items: [], nextCursor: null };
    const url = API + "/vod/search/" + encodeURIComponent(query) + "/" + encodeURIComponent(cursorOf(req));
    return getJson(env, url);
  },

  detail: vodDetail,
  resolveMeta: vodDetail,

  async children(env, req) {
    const id = refId(req);
    if (!id) env.fail("INVALID_REQUEST", "缺少父条目 ID");
    const url = API + "/vod/children/" + encodeURIComponent(id) + "/" + encodeURIComponent(cursorOf(req));
    return getJson(env, url);
  },

  async play(env, req) {
    const id = refId(req);
    if (!id) env.fail("INVALID_REQUEST", "缺少播放单元 ID");
    if (id === "missing") env.fail("NOT_FOUND", "条目不存在");
    return getJson(env, API + "/vod/play/" + encodeURIComponent(id));
  }
});
