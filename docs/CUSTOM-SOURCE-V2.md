# DVPlayer 自定义源协议 v2

本文是作者侧契约，对应 `schema: 2`、`revision: 1` 和 DVENC 容器 v3。协议版本、源作品版本、封装容器版本是三个独立版本轴；升级其中一个不自动升级另外两个。

配套文件：`samples/custom-source/v2/dvplayer.d.ts`、`vod.js`、`live.js`、`decode.js`、`lines.js` 及各自的 `.test.json`。样例只使用保留的 `example.com` 域名和合成数据。

## 1. 分层与交付物

- 来源适配层：把网站、配置或已有脚本中的业务逻辑移植成原生源代码。任意 URL 不能自动保证转换成功，也不得绕过登录、付费或版权限制。
- 协议层：源通过 `dvplayer.registerSource` 声明能力、权限和标准方法；客户端不理解来源私有 ID，也不解析来源 URL 以外的业务字段。
- 客户端层：只消费核心映射后的媒体库、栏目、条目、分页、详情和播放计划。

作者交付原生 JS、可选 PNG 图标和离线测试夹具。不要交付宿主模拟器、另一套注册器、整段旧脚本或依赖私有密钥的工具。

## 2. 快速开始

在仓库的 `core` 目录执行：

```bash
cargo run -p dvplayer-media --example custom_source -- check ../samples/custom-source/v2/vod.js
cargo run -p dvplayer-media --example custom_source -- test ../samples/custom-source/v2/vod.js ../samples/custom-source/v2/vod.test.json
cargo run -p dvplayer-media --example custom_source -- pack ../samples/custom-source/v2/vod.js /tmp/vod.enc
cargo run -p dvplayer-media --example custom_source -- inspect /tmp/vod.enc
cargo run -p dvplayer-media --example custom_source -- verify /tmp/vod.enc
```

`pack` 使用独占创建，不会覆盖已有文件；Unix 上新文件权限为 `0600`。写入后会回读并比较源字节和图标，失败时删除本次创建的不完整输出。

## 3. 注册、功能与权限

```js
dvplayer.registerSource({
  schema: 2,
  revision: 1,
  id: "author.example.source",
  name: "示例源",
  version: "1.0.0",
  publisher: "author",
  features: ["home", "list", "detail", "play"],
  permissions: {
    domains: ["api.example.com"],
    mediaDomains: ["media.example.com"],
    imageDomains: ["img.example.com"],
    capabilities: ["http"],
    optionalCapabilities: ["storage"]
  },
  async home(env, req) { /* 返回栏目 */ },
  async list(env, req) { /* 返回分页 */ },
  async detail(env, req) { /* 返回条目 */ },
  async play(env, req) { /* 返回播放计划 */ }
});
```

- 同一脚本只能注册一个源，注册阶段不能进行网络、存储或浏览器 I/O。
- `id` 是作者命名空间内的稳定标识；`version` 是作品版本；`revision` 只用于向后兼容的协议增量。
- `features` 声明的方法必须真实实现。必需能力未知或协议版本不受支持时，核心只允许预览，不确认执行。
- v2 的能力声明在运行时生效：使用 `env.http` / `http.request` 需要 `http`，`dvplayer.crypto` 需要 `crypto`，`dvplayer.store` 需要 `storage`，`env.html.load` 需要 `html`，`programmes` 需要 `live`，`media.playlist` / `media.request` 需要 `media`。现有宿主均已支持；未声明调用返回稳定错误码 `NOT_ALLOWED`。v1 存量源保留宽松解释。
- `domains`、`mediaDomains`、`imageDomains` 按用途分别授权，只写域名，不写 URL、路径或凭据。`*.example.com` 只匹配子域。
- 明文 HTTP 默认关闭；即使用户确认，也仍受域名、重定向、私网地址和响应大小检查约束。
- 设置字段只支持 `url`、`text`、`number`、`select`、`bool`。敏感值不得打印、写入普通日志或放进条目 URL。

## 4. 方法契约

所有方法形式为 `(env, request) => Promise<result>`。至少提供一个浏览入口和一条可达播放路径；只直播不必伪造点播详情，只点播不必提供节目单。

| 方法 | 请求重点 | 返回 |
| --- | --- | --- |
| `libraries` | 空对象 | `Library[]` |
| `home` | 首页请求 | `{ sections: Section[] }` 或 `Section[]` |
| `filters` | 范围及已选条件 | `Filter[]` 或 `{ filters: Filter[] }` |
| `list` | 库/栏目、条件、排序、页码、游标 | `Page<Item>` |
| `search` | 查询、可选范围、条件、分页 | `Page<Item>`；空查询不得发请求 |
| `detail` | 条目引用 | `Item` 及详情字段 |
| `children` | 父引用、关系、分页 | `Page<Item>`；关系可为成员、季或分集 |
| `resolveMeta` | 稳定条目引用 | `Item` 或 `null`，供冷启动回查 |
| `play` | 播放单元、可选线路/清晰度、用途 | `{ sources: PlaySource[] }`；不能为空 |
| `programmes` | 频道、时间窗、分页 | `Programme[]` 或 `{ items: Programme[] }` |
| `image` | 图片引用及变体 | `{ url, headers?, decode? }`；`url` 必须落在 `imageDomains`，公开直链可省略此方法 |
| `media.playlist` / `media.request` | 会话和资源目标 |清单或受限请求；必须成对提供 |

`Page = { items, nextCursor?, total?, hasMore?, meta? }`。总数未知时省略 `total`。游标是不透明字符串，必须绑定源实例、查询、筛选和排序；调用方原样回传，不得自行拼装。重复游标、无进展空页和重复 ID 应视为源错误。

- 媒体库和首页栏目只在知道确切总数时返回 `itemCount`。首页预览条数不代表总数。
- 搜索可返回 `meta: { indexedCount?, totalCount?, indexing?, degraded? }`，分别表示已索引数、可索引总数、是否仍在索引和结果是否降级。计数为非负 32 位整数，不代表查询命中数。需要翻页或显示覆盖范围时使用单库 `discover()`，旧跨源 `search()` 只返回首批条目。
- 同一系列的条目填写相同的 `groupKey` 和各自的 `seasonNumber`。核心按组首次出现顺序排列，同组在页内按季号升序；跨页顺序由源保证。末集的 `detail` 可用 `nextItemId: {kind: "episode", id: "s2e1"}` 指向下一季首集，不要返回当前条目自身。

条目引用可以是字符串，也可以是 `{ kind, id }`。常见 `kind` 为 `movie`、`series`、`season`、`episode`、`collection`、`channel`、`programme`、`video`。ID 是长度受限的不透明字符串，历史和收藏按实例及播放单元保存，不按排名、线路或临时 URL 保存。

核心在调用 `detail`、`children`、`play`、`resolveMeta` 和 `programmes` 时，如果条目 ID 已经带有对象类型，会把 `id` / `parentId` / `itemId` / `channelId` 作为 `{ kind, id }` 传入；旧 ID 或未知类型仍可以是纯字符串，作者解析时两种都要接受。`moreId`、`playItemId`、`parentId` 等回传引用则始终由核心统一编码并保留类型。

筛选选项使用稳定 `value`；联动依赖写作 `dependsOn: { key: "upstreamKey" }`。上游条件改变时，调用方清空下游值和游标，并拒绝循环依赖。`filters` 请求的 `scope` 是核心解码后的原始范围 ID；列表范围同时提供 `libraryId`，`filters` 携带当前已选条件。核心向客户端输出的栏目另带只读 `moreTarget`（`list` / `item`），由 `moreId` 的引用类型派生；旧核心缺少该字段时，客户端按旧规则回退。

节目时间使用 Unix 毫秒，区间为左闭右开 `[startMs, endMs)`。只有已结束、`canCatchup === true` 且具有 `playItemId` 的节目才能提供回看；未来节目不得生成可播放入口。跨日显示由客户端按用户时区负责。

图片处理仅用于已获授权的图片。`decode` 为 `{algorithm:"aes-cbc", key, iv, padding}`，`key` 和 `iv` 各为 32 个十六进制字符，`padding` 为 `none` 或 `pkcs7`。需声明 `http` 和 `crypto`。核心按图片域策略读取最多 2 MiB，解密后按源资产与图片键缓存落盘到 `<dataDir>/custom-sources/inline-images/` 并以 `file://` 交付（写盘失败才回退 `data:image/{jpeg,png,webp};base64,…`），三端均通过 `file://` 读取。请勿把处理参数写入条目、日志或存储。

### 同一集的多条线路

`detail` 可返回 `lines: [{ id, name }]`，第一条是默认线路。线路不是季或分集，不能用线路名做播放单元 ID。用户指定线路后，`play` 收到同一个播放单元和 `lineId`，返回的 `sources` 必须包含对应的 `id`。目标线路缺集时返回 `NOT_FOUND`，不得用另一集替代。若只能在解析后得到线路，`play` 可直接返回多条 `sources`。列表最多 16 条，ID 不得重复。

### 分页重试

`list` 和 `children` 的续页绑定当前源实例、版本、范围、页大小、排序和筛选条件。客户端沿用上一页返回的游标，不自行拼接。改变条件或收到分页过期错误时，从第一页重新加载。服务仅按页码返回数据时，作者可用 `hasMore` 标明是否还有下一页。

## 5. 离线作者测试

`test` 始终启用固定响应运输层，即使夹具中的 `http` 为空数组也不会联网。匹配维度是 HTTP 方法和规范化 URL；未命中返回 `FIXTURE_MISS`，不会回退 DNS 或真实 HTTP。固定响应是终端响应，不跟随重定向。

```json
{
  "settings": { "region": "us" },
  "http": [
    {
      "method": "GET",
      "url": "https://api.example.com/vod/home",
      "status": 200,
      "headers": { "content-type": "application/json" },
      "body": { "sections": [] }
    }
  ],
  "cases": [
    {
      "method": "home",
      "request": {},
      "expect": { "sections": [] }
    },
    {
      "method": "list",
      "request": { "cursor": "missing" },
      "expectError": "FIXTURE_MISS"
    }
  ]
}
```

`body` 可以是字符串或任意 JSON；二进制使用 `bodyBase64`，两者不能同时出现。最多 128 个固定响应、64 个用例，夹具文件不超过 1 MiB。输出只包含通过数、用例数和固定响应数，不回显 URL、设置值、响应正文或密钥。

## 6. 错误与资源边界

源错误使用 `env.fail(code, message, details)`，稳定错误码只含 ASCII 字母、数字、`_`、`-`、`.`。调用方应区分 `NOT_FOUND`、`NOT_ALLOWED`、`UNAUTHORIZED`、`RATE_LIMITED`、`UPSTREAM_ERROR`、`INVALID_RESPONSE`、`TIMEOUT` 和 `CANCELLED`。取消不弹错误；只有幂等瞬时失败才允许在预算内重试一次。

| 资源 | 上限 |
| --- | --- |
| 源脚本 | 5 MiB |
| 内嵌图标 | 128 KiB，PNG |
| JS 堆 | 64 MiB |
| 首页栏目 / 媒体库 / 筛选 | 各 64 |
| 筛选选项 | 每条件 500 |
| 播放候选线路 | 16 |
| 节目单条目 | 1000 |
| 游标 / 条目 ID | 2048 / 1024 字节 |
| 协议页大小 | 1–500；作者建议每页不超过 100 |

错误输出不得包含响应原文、查询串、请求头、密钥或敏感设置。

## 7. 封装与信任边界

- DVENC v1/v2 保留读取路径；新包使用 v3，头部、声明、脚本和图标整体认证。先限长，认证通过后才解析或注册。
- `inspect` 不需要密钥，只读取并校验包头，报告容器版本、套件、标志、长度和包指纹；加密包的源声明仍处于锁定状态。
- `verify` 需要可用密钥，解包、检查确认规则并重新注册源。`DVPLAYER_SOURCE_KEY` 只用于私有打包和验证，不得提交或写进日志。
- 随客户端分发的内置密钥不能提供源码保密性，也不能证明作者身份。公共包应明确按可导入、可检查的封装分发；私密包使用独立随机包密钥和独立渠道。
- 当前客户端界面只自动解锁随包内置密钥封装的公共包。使用独立随机包密钥的私密包可通过 `dv_custom_call` / `dvplayer` 的 `key` 参数或 `DVPLAYER_SOURCE_KEY` 验证和解包；同步恢复遇到无法解锁的私密包会整批拒绝并返回 `KEY_REQUIRED` 或 `INVALID_PACKAGE`，不会用清单冒充已验证内容，也不会静默跳过密钥。跨设备恢复私密包的内置密钥输入/托管交互尚未提供。
- 签名、密钥变化、权限扩大或协议降级都应重新确认，不得静默认领新身份。

## 8. 当前实现边界

频道、节目和合集的 ID 包含类型。三端手机/桌面直播页面用 `playItemId` 发起回看，不把频道或节目 ID 当作回看地址；Android TV 端尚未接入直播回看入口。范围发现 `discover()` 在三端均透传 `cursor`，旧的跨源 `search()` 不带游标。独立包密钥的跨设备恢复仍受第 7 节限制。

## 9. 批量请求与本机缓存

`await env.http.batch(requests, {concurrency: 6})` 需要 `http`。每批最多 16 个 `DvHttpRequest`，并发数 1–6，默认 6。`POST` 等带请求体的调用只读取 `bodyBase64`，不读取 `body`。请求 JSON 最多 1 MiB，解压后的 8 MiB 预算按请求数均分。结果按输入顺序返回 `{ok:true, value}` 或 `{ok:false, error:{code,message,retryable}}`。收到 HTTP 响应仍需检查 `value.status`。取消或超时会终止整批。普通 `get`、`request` 不会因 `Promise.all` 自动并行。

`env.cache` 与 `env.store` 均需 `storage`，只在运行时使用。兼容旧宿主时先检查 `env.cache` 和 `env.http.batch` 是否存在。

- `await env.cache.set(key, value, ttlMs?)` 写入字符串，过期时间为正整数毫秒，省略时只按容量淘汰。键最多 1024 字节，值最多 1 MiB。每实例最多 8192 项、键值合计 32 MiB，优先淘汰最近最少访问的项。超限值报 `CACHE_LIMIT`，磁盘读写失败报 `CACHE_IO`。
- `get(key)` 未命中或过期返回 `undefined`；`remove(key)` 删除单项。`stats(prefix?)` 返回 `{count, bytes}`，`clear(prefix?)` 返回删除数，省略前缀表示全部。缓存只保存在本机，不进入同步；预览使用临时内存。
- `env.store` 与 `dvplayer.store` 指向同一份持久状态。`get(key)` 返回 `Promise<string | undefined>`；`set(key, value)` 的 `value` 必须是字符串；`remove(key)` 删除。
- 键不超过 1024 字节；键与值的总量不超过 5 MiB，超出返回 `STORE_LIMIT`。
- 存储属于实例状态：跨重启保留，删除实例时清除；开启自定义源同步时会随实例状态一并同步，因此不要把大体积列表或敏感数据当缓存长期囤积。
- 缓存只削减重复请求，不改变服务端拒绝。`RATE_LIMITED`、`403`、站点返回的空响应等仍按错误处理，不能用过期缓存冒充新结果；只缓存成功响应，并让键包含方法与参数（如 `search:<query>:<page>`）。
- 同一查询的并发调用应在脚本内合并为一次请求（模块级 Promise 去重），避免多个页面同时击穿上游。

## 10. 客户端导入与升级

- **可选图标**：`pack` 可传 `--icon <icon.png>`，建议 256×256 透明 RGBA PNG（≤ 128 KiB）。未嵌图标时三端会退回默认自定义源图标。
- **首次导入**：在服务器/媒体库页选择「添加 → 自定义源」，选中打包后的 `.enc` 并确认。公共包（打包时未设 `DVPLAYER_SOURCE_KEY`）可直接解开。
- **后续升级**：在对应源的管理弹窗选择「替换内容 / 替换文件」并选中新版 `.enc`。升级保留原实例、观看记录与收藏。
- **搜索索引续爬**：搜索结果返回 `meta.indexing: true` 时，三端搜索页会在后台定时续查并原地更新进度与结果；若 `indexedCount` 停止增长或达到上限，会自动停止并提示「索引未完成」。
