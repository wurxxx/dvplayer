import Foundation
import SwiftUI
import DvCore

// MARK: - 预告片数据（核心 catalog op 的 DTO）

/// 豆瓣 subject 页上的一条预告片（核心 `doubanTrailers` op 返回）。
struct DoubanTrailerItem: Decodable, Equatable, Identifiable {
    var id: String { trailerId }
    let trailerId: String
    /// 封面直链（img*.doubanio.com，直连加载）。
    let cover: String
    /// 时长文本（如 `0:01:50`），可能为空。
    let duration: String
}

/// 核心 `doubanTrailers` op 的返回：按标题 + 年份在豆瓣搜到的匹配结果。
struct DoubanTrailersResult: Decodable {
    let matched: Bool
    let subjectId: String?
    let subjectTitle: String?
    let score: Double?
    let trailers: [DoubanTrailerItem]
}

/// TMDB `/videos` 里的一条 YouTube 视频（核心 `tmdbVideos` op 返回，外链回退用）。
struct TmdbVideoItem: Decodable, Identifiable {
    var id: String { key }
    let key: String
    let name: String
    let type: String
    let official: Bool
}

struct TmdbVideosResult: Decodable {
    let videos: [TmdbVideoItem]
}

/// 核心 `doubanTrailerUrl` op 的返回：实时解析出的 mp4 直链（签名临时链接）。
struct DoubanTrailerUrlResult: Decodable {
    let url: String
    let poster: String
}

// MARK: - 抓取

/// 详情页「预告片」区的数据加载：
/// 1. 豆瓣链路（核心 `doubanTrailers`）：中文标题 + 年份 → 预告片列表；
/// 2. 豆瓣无匹配时回退 TMDB `/videos`（核心 `tmdbVideos`）出 YouTube 外链。
///
/// 豆瓣是国内站，核心里直连、不走 TMDB 代理；这里只管把结果接进 UI。
enum TrailerLoader {
    /// 加载预告片列表。返回 nil 表示两条路都没有可展示内容（调用方隐藏该区块）。
    static func load(state: AppState, item: DailyItem, info: DailyDetailInfo)
        async -> (trailers: [DoubanTrailerItem], youtube: [TmdbVideoItem])? {
        let title = info.title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else { return nil }

        var query: [String: Any] = ["op": "doubanTrailers", "title": title]
        if let year = info.year { query["year"] = year }
        let douban = try? await MacCatalogClient.call(state: state, query: query,
                                                      as: DoubanTrailersResult.self)
        if douban == nil {
            NSLog("[Trailers] 豆瓣链路失败 title=%@", title)
        }
        if let result = douban, result.matched, !result.trailers.isEmpty {
            return (result.trailers, [])
        }

        // 回退：TMDB videos（YouTube key 外链）。只有拿得到 TMDB 编号的条目才有。
        guard let tmdbId = item.tmdbId else {
            NSLog("[Trailers] 回退跳过：没有 TMDB 编号 title=%@", title)
            return nil
        }
        let kind = item.isSeries ? "tv" : "movie"
        let ytQuery: [String: Any] = ["op": "tmdbVideos", "tmdbId": String(tmdbId), "kind": kind]
        guard let videos = try? await MacCatalogClient.call(state: state, query: ytQuery,
                                                            as: TmdbVideosResult.self),
              !videos.videos.isEmpty else {
            NSLog("[Trailers] TMDB videos 也空 title=%@", title)
            return nil
        }
        return ([], videos.videos)
    }

    /// 实时解析豆瓣 trailer 页拿 mp4 直链并起播（直连，代理传空）。
    static func resolveAndPlay(state: AppState, trailerId: String, title: String) async -> String? {
        let query: [String: Any] = ["op": "doubanTrailerUrl", "trailerId": trailerId]
        do {
            let result = try await MacCatalogClient.call(state: state, query: query,
                                                         as: DoubanTrailerUrlResult.self)
            guard !result.url.isEmpty else { return "没有解析出播放地址" }
            // 豆瓣 CDN 按请求头分档：不带 Referer 会 418 或只给 4MiB 截断流
            // （预告片放几秒就 EOF），带浏览器 UA + Referer 才给完整文件。
            let ua = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
            await PlayerLauncher.shared.playLive(title: title, url: result.url,
                                                 headers: [HttpHeader(name: "User-Agent", value: ua),
                                                           HttpHeader(name: "Referer", value: "https://m.douban.com/")],
                                                 proxy: "")
            return nil
        } catch {
            return "预告片播放地址获取失败：\(error.localizedDescription)"
        }
    }
}

// MARK: - UI

/// 预告片封面卡：16:9 封面 + 一行小字时长。点击实时解析 mp4 起播。
struct TrailerCard: View {
    @EnvironmentObject private var state: AppState
    let trailer: DoubanTrailerItem
    let videoTitle: String
    let resolving: Bool
    let onPlay: () -> Void

    @State private var cover: NSImage?

    var body: some View {
        Button(action: onPlay) {
            VStack(alignment: .leading, spacing: 6) {
                ZStack {
                    Palette.gradient(for: trailer.id)
                    if let cover {
                        Image(nsImage: cover)
                            .resizable()
                            .scaledToFill()
                    }
                    if resolving {
                        Color.black.opacity(0.35)
                        ProgressView().controlSize(.small)
                    } else {
                        // 播放徽标：居中半透黑圆 + 白色三角。
                        Circle()
                            .fill(Color.black.opacity(0.45))
                            .frame(width: 38, height: 38)
                        Image(systemName: "play.fill")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(.white)
                            .offset(x: 1)
                    }
                }
                .frame(width: 196, height: 110)
                .clipShape(RoundedRectangle(cornerRadius: Theme.radiusPoster))
                .overlay {
                    RoundedRectangle(cornerRadius: Theme.radiusPoster)
                        .stroke(Color.white.opacity(0.12), lineWidth: 1)
                }

                // 只放一行时长；区块标题已经是「预告片」，不再重复。
                if !trailer.duration.isEmpty {
                    Text(trailer.duration)
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }
            }
        }
        .buttonStyle(.plain)
        .task {
            guard !trailer.cover.isEmpty else { return }
            // 豆瓣封面直连（DailyImageCache 只对 tmdb 域名走代理）。
            cover = await DailyImageCache.shared.image(trailer.cover, proxy: nil)
        }
    }
}

/// 详情页「预告片」区块：豆瓣预告片横滑列表，或 YouTube 外链回退。
struct TrailersBlock: View {
    @EnvironmentObject private var state: AppState

    let item: DailyItem
    let info: DailyDetailInfo
    let trailers: [DoubanTrailerItem]
    let youtube: [TmdbVideoItem]
    /// 正在解析 mp4 的 trailerId（nil = 没有）。
    let resolving: String?
    let onPlay: (DoubanTrailerItem) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionTitle(text: "预告片")

            if !trailers.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 14) {
                        ForEach(trailers) { trailer in
                            TrailerCard(trailer: trailer,
                                        videoTitle: "\(info.title) 预告片",
                                        resolving: resolving == trailer.trailerId,
                                        onPlay: { onPlay(trailer) })
                        }
                    }
                    .padding(.vertical, 2)
                }
            } else {
                // 豆瓣没有：TMDB 的 YouTube 视频外链（最多 3 条）。
                HStack(spacing: 10) {
                    ForEach(youtube.prefix(3)) { video in
                        Button {
                            if let url = URL(string: "https://www.youtube.com/watch?v=\(video.key)") {
                                NSWorkspace.shared.open(url)
                            }
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: "play.rectangle")
                                    .font(.system(size: 12))
                                    .foregroundStyle(Theme.muted)
                                Text(video.name.isEmpty ? "在 YouTube 观看" : video.name)
                                    .font(.system(size: 13))
                                    .foregroundStyle(Theme.text)
                                    .lineLimit(1)
                            }
                            .padding(.horizontal, 14)
                            .padding(.vertical, 8)
                            .background(Theme.surface.opacity(0.55), in: Capsule())
                            .overlay(Capsule().stroke(Color.white.opacity(0.10), lineWidth: 1))
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
    }
}
