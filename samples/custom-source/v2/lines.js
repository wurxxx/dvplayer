// 纯合成多线路样例：所有域名与地址均为示例数据，配合 lines.test.json 离线运行。
const API = "https://api.example.com";

function refId(req) {
  const value = req.id || req.itemId || req.ref || req.playItemId;
  if (value && typeof value === "object") return String(value.id || "");
  return String(value || "");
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

dvplayer.registerSource({
  schema: 2,
  revision: 1,
  id: "dvplayer.samples.lines",
  name: "合成多线路源",
  version: "1.0.0",
  publisher: "DVPlayer Samples",
  description: "用于验证 schema 2 详情线路列表与播放线路选择的纯合成样例",
  features: ["list", "detail", "play"],
  permissions: {
    domains: ["api.example.com"],
    mediaDomains: ["media.example.com"],
    imageDomains: [],
    capabilities: ["http"]
  },

  async list() {
    return {
      items: [{
        ref: { kind: "movie", id: "item-1" },
        title: "合成多线路电影",
        kind: "movie"
      }],
      nextCursor: null
    };
  },

  async detail(env, req) {
    const id = refId(req);
    if (!id) env.fail("INVALID_REQUEST", "缺少条目 ID");
    return getJson(env, API + "/lines/detail/" + encodeURIComponent(id));
  },

  async play(env, req) {
    const id = refId(req);
    if (!id) env.fail("INVALID_REQUEST", "缺少播放单元 ID");
    const plan = await getJson(env, API + "/lines/play/" + encodeURIComponent(id));
    if (!req.lineId) return plan;
    const lineId = String(req.lineId);
    const chosen = (plan.sources || []).filter((item) => item.id === lineId);
    if (!chosen.length) env.fail("NOT_FOUND", "指定线路不存在");
    return {
      sources: chosen,
      defaultSourceId: chosen[0].id
    };
  }
});
