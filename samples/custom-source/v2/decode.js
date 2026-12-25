// 纯合成图片解密样例：所有域名与密钥均为测试占位，配合 decode.test.json 离线运行。
const IMAGE_ORIGIN = "https://img.example.com";
const TEST_KEY = "00000000000000000000000000000000";
const TEST_IV = "00000000000000000000000000000000";

dvplayer.registerSource({
  schema: 2,
  revision: 1,
  id: "dvplayer.samples.decode",
  name: "合成图片解密源",
  version: "1.0.0",
  publisher: "DVPlayer Samples",
  description: "用于验证 schema 2 图片 decode 协议描述的纯合成样例",
  features: ["list", "play", "image"],
  permissions: {
    domains: [],
    mediaDomains: ["media.example.com"],
    imageDomains: ["img.example.com"],
    capabilities: ["http", "crypto"]
  },

  async list() {
    return {
      items: [{
        ref: { kind: "movie", id: "item-1" },
        title: "合成加密海报影片",
        kind: "movie",
        posterPath: IMAGE_ORIGIN + "/posters/p1.enc"
      }],
      nextCursor: null
    };
  },

  async play(env, req) {
    const id = req && req.id ? (typeof req.id === "object" ? String(req.id.id || "") : String(req.id)) : "";
    if (!id) env.fail("INVALID_REQUEST", "缺少播放单元 ID");
    return {
      sources: [{
        id: "main",
        name: "主线路",
        url: "https://media.example.com/decode/" + encodeURIComponent(id) + ".m3u8"
      }],
      defaultSourceId: "main"
    };
  },

  async image(env, req) {
    const raw = String(req.url || "").trim();
    if (!raw) env.fail("INVALID_REQUEST", "缺少图片 URL");
    if (!raw.startsWith(IMAGE_ORIGIN + "/")) {
      env.fail("NOT_ALLOWED", "图片域名未授权");
    }
    return {
      url: raw,
      headers: { Referer: IMAGE_ORIGIN + "/" },
      decode: {
        algorithm: "aes-cbc",
        key: TEST_KEY,
        iv: TEST_IV,
        padding: "pkcs7"
      }
    };
  }
});
