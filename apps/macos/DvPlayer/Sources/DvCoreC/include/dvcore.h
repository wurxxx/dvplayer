// 共享核心（core/media，Rust）的 C ABI。
//
// 所有业务逻辑都在 Rust 里，界面只认 JSON：每个函数返回一段
// `{"ok":true,"data":...}` / `{"ok":false,"error":"..."}`，
// 用完必须 dv_string_free。
#ifndef DVCORE_H
#define DVCORE_H

#include <stdint.h>

typedef void *DVHub;

DVHub dv_hub_new(void);
void dv_hub_free(DVHub handle);

char *dv_hub_add(DVHub handle, const char *config);
/// 并行添加并登录多个源，configs 是 SourceConfig 的 JSON 数组。
char *dv_hub_add_many(DVHub handle, const char *configs);

/// 每个源连完立刻回调一次：json 是 SourceConnect，user_data 原样传回。
typedef void (*dv_connect_callback)(const char *json, void *user_data);

/// 同 dv_hub_add_many，但每连完一个就回调一次，最后仍返回完整数组。
char *dv_hub_add_many_stream(DVHub handle, const char *configs,
                             dv_connect_callback callback, void *user_data);
char *dv_hub_sources(const DVHub handle);
char *dv_hub_libraries(const DVHub handle);
/* 自定义源 v2：只取指定源的首页 / 动态筛选定义。 */
char *dv_hub_custom_home(const DVHub handle, const char *source_id);
char *dv_hub_custom_filters(const DVHub handle, const char *source_id);
char *dv_hub_custom_filters_scoped(const DVHub handle, const char *source_id,
                                   const char *scope_id, const char *query);

char *dv_hub_items(const DVHub handle, const char *library_id,
                   int32_t page, int32_t page_size, const char *query);
char *dv_hub_shuffle_pick(const DVHub handle, const char *library_id);
char *dv_hub_children(const DVHub handle, const char *parent_id,
                      int32_t page, int32_t page_size, const char *query);
char *dv_hub_genres(const DVHub handle, const char *scope_id);
char *dv_hub_search(const DVHub handle, const char *query);

/* 网盘自建索引与目录：payload 是 Catalog Request JSON，返回统一 JSON 外壳。 */
char *dv_catalog_call(const char *payload);
/* 聚合发现：payload {query,sources,libraries,offset,limit}；返回 Discovery JSON。 */
char *dv_hub_discover(DVHub handle, const char *payload);
/* 当前源的版本行（不跨源搜索）；返回 ItemSource 数组。 */
char *dv_hub_current_versions(const DVHub handle, const char *item_id);

char *dv_hub_detail(const DVHub handle, const char *item_id);
char *dv_hub_item_sources(const DVHub handle, const char *item_id);
char *dv_hub_people(const DVHub handle, const char *item_id);
char *dv_hub_person_works(const DVHub handle, const char *person_id);
char *dv_hub_media_info(const DVHub handle, const char *item_id);
char *dv_hub_media_bundle(const DVHub handle, const char *item_id);
char *dv_hub_play_source(const DVHub handle, const char *item_id);
char *dv_hub_live_programmes(const DVHub handle, const char *channel_id,
                             int32_t refresh);

char *dv_hub_records(const DVHub handle);
char *dv_hub_report_progress(const DVHub handle, const char *item_id,
                             int64_t position, int64_t duration);
char *dv_hub_report_stopped(const DVHub handle, const char *item_id,
                            int64_t position, int64_t duration);

/* Dolby Vision P7 的 FEL / MEL 判定：只读码流前缀，找不到 RPU 返回 ok=false。 */
char *dv_probe_dovi(const char *url, const char *headers_json, const char *proxy);
char *dv_hub_set_favorite(const DVHub handle, const char *item_id, int32_t favorite);
char *dv_hub_set_watched(const DVHub handle, const char *item_id, int32_t watched);
char *dv_hub_remove_record(const DVHub handle, const char *item_id);
char *dv_hub_favorites(const DVHub handle, int32_t page, int32_t page_size);

char *dv_hub_image_source(const DVHub handle, const char *path);
char *dv_hub_image_source_w(const DVHub handle, const char *path, int32_t width);
char *dv_version(void);

/* 三端共享的界面规格（尺寸 + 五级字号），JSON：
 * {"ok":true,"data":{"metrics":{...},"type_scale":{...}}}
 * 各端启动时读一次；别把卡宽 / 字号抄进各自源码。调用方负责 dv_string_free。 */
char *dv_ui_layout(void);

/* Plex 网页登录：核心持有 PIN 流程，UI 打开 auth_url 后按 poll_after_ms 轮询。
   start 的 config 是 {"deviceName":"…"}，返回 {"session":"…","authUrl":"…"}；
   poll 返回 {"phase":"awaiting_user|authorized|expired","servers":[…]}。 */
char *dv_plex_login_start(const char *config);
char *dv_plex_login_poll(const char *session);
char *dv_plex_login_cancel(const char *session);

/* 网盘扫码登录：options 是 {kind, app, cookie, proxy} 的 JSON；
   poll 返回 state=authorized 时带一次性凭据。 */
char *dv_cloud_login_start(const char *options);
char *dv_cloud_login_poll(const char *session);
char *dv_cloud_login_cancel(const char *session);

/* IPTV（直播）统一入口：op 是操作名（list / save / refresh / channels / epg /
   probe / play / favorite / activate / remove / setGlobalEpg / setDir），
   payload 是 JSON。返回统一 JSON 外壳，调用方负责 dv_string_free。 */
char *dv_iptv_call(const char *op, const char *payload);

/* 一个源的全部线路（类型 / 协议 / 主机 / 端口 / 当前线路），config 是
   SourceConfig 的 JSON。不联网。 */
char *dv_lines_inspect(const char *config);

/* 逐条测速（TCP 建连），返回 reachable / latencyMs / best。阻塞调用。
   timeout_ms <= 0 用默认 4000ms。 */
char *dv_lines_probe(const char *config, int32_t timeout_ms);

/* 库统计（服务器卡片上的「电影:N 剧集:N」）。config 是 SourceConfig 的 JSON，
   cache_dir 是应用缓存目录（可空 = 不用缓存）。返回 {"movies":N,"series":N}，
   拿不到的字段省略。`_cached` 只读上次缓存，不联网；`dv_source_counts` 联网
   刷新并写缓存，max_age_ms > 0 且缓存新鲜时直接回缓存。阻塞调用，界面放后台
   线程。调用方负责 dv_string_free。 */
char *dv_source_counts_cached(const char *config, const char *cache_dir);
char *dv_source_counts(const char *config, const char *cache_dir, int64_t max_age_ms);

/* 同上，但优先复用 hub 里该源已登录的实例：部分服务端对同 DeviceId 重新
   登录会轮换 token 并立即作废旧 token，另起实例刷新统计会把浏览在用的
   token 顶掉。hub 里没有这个源时退回新建登录。阻塞调用。 */
char *dv_hub_source_counts(const DVHub handle, const char *config,
                           const char *cache_dir, int64_t max_age_ms);

/// 注入客户端标识（设备名 / 应用版本），各端启动时调一次；空串用编译期兜底。
void dv_set_client_info(const char *device, const char *version);

/* 自定义源统一入口：op 是操作名（preview / selectWarehouse / probe / confirm /
   unlock / lock / updateSettings / refresh / updateAsset / removeInstance /
   allowHost / importLives / cancel / listAssets / diagnostics / generateKey），
   payload 是 JSON。key 是导入密钥（可为空），单独传参，不进入普通 JSON、日志
   或响应。返回统一 JSON 外壳；失败时可能带具名 errorCode（KEY_REQUIRED /
   DECRYPT_FAILED / CONFIRM_REQUIRED / HTTP_CONFIRM_REQUIRED / INTERACTION_REQUIRED /
   UNSUPPORTED / NO_SUPPORTED_SITE 等）。调用方负责 dv_string_free。 */
char *dv_custom_call(const char *op, const char *payload, const char *key);

void dv_string_free(char *text);

#endif

/* —— 手动刮削 / WebDAV 选择性同步 —— */
char *dv_scrape_run(const char *payload);
char *dv_scrape_sync(const char *payload);
char *dv_progress_sync(const char *payload);
char *dv_sync_call(const char *op, const char *payload);

/* 直接刮一个本地 / STRM 源（登录扫描后读同目录 sidecar）。 */
char *dv_scrape_source(const char *payload);
