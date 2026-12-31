package com.dvplayer.design

/**
 * 类型名映射中文（飞牛 / TMDB 返回英文风格名）：与桌面端 Windows
 * `GenreLabel` / macOS `DetailPage` 同一张表，手机与 TV 共用。
 * 没收录的名字原样显示（Emby / 本地源可能直接给中文或自定义风格）。
 */
fun genreLabel(title: String): String = when (title) {
    "Action" -> "动作"
    "Adventure" -> "冒险"
    "Animation" -> "动画"
    "Comedy" -> "喜剧"
    "Crime" -> "犯罪"
    "Documentary" -> "纪录"
    "Drama" -> "剧情"
    "Family" -> "家庭"
    "Fantasy" -> "奇幻"
    "History" -> "历史"
    "Horror" -> "恐怖"
    "Music" -> "音乐"
    "Mystery" -> "悬疑"
    "Romance" -> "爱情"
    "Science Fiction" -> "科幻"
    "TV Movie" -> "电视电影"
    "Thriller" -> "惊悚"
    "War" -> "战争"
    "War & Politics" -> "战争与政治"
    "Western" -> "西部"
    "Action & Adventure" -> "动作冒险"
    "Sci-Fi & Fantasy" -> "科幻奇幻"
    "Kids" -> "儿童"
    "News" -> "新闻"
    "Reality" -> "真人秀"
    "Soap" -> "肥皂剧"
    "Talk" -> "脱口秀"
    "Sports" -> "体育"
    "Finance" -> "财经"
    "Education" -> "教育"
    "Lifestyle" -> "生活"
    "Local" -> "本地"
    "Others" -> "其他"
    else -> title
}
