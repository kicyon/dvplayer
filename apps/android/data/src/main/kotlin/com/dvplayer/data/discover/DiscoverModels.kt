package com.dvplayer.data.discover

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 推荐条目的类型：决定匹配媒体源时的过滤条件，也决定 MoviePilot 的订阅类型。 */
@Serializable
enum class DiscoverKind { Movie, Tv }

/** 发现页的分栏。前两栏豆瓣 + TMDB，动漫 / 番剧按 genre 拆，最后一栏是 upcoming。 */
enum class DiscoverSection(val label: String) {
    HotMovie("热门电影"),
    HotTv("热门剧集"),
    Anime("动漫"),
    Bangumi("番剧"),
    Upcoming("即将上映"),
}

/**
 * 一条推荐。列表接口只给前几个字段，资料接口用 [copy] 补全其余字段。
 *
 * id 用 `tmdb:movie:123` / `douban:tv:456` 这种形式，和桌面端一致：
 * 既能区分来源，也能直接路由到对应的详情接口。
 */
@Serializable
data class DiscoverItem(
    val id: String,
    val title: String,
    val kind: DiscoverKind,
    val source: String,
    val originalTitle: String? = null,
    val year: String? = null,
    val rating: String? = null,
    val voteCount: Long? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val overview: String? = null,
    val genres: List<String> = emptyList(),
    val countries: List<String> = emptyList(),
    val runtime: String? = null,
    val episodes: String? = null,
    val director: List<String> = emptyList(),
    val actors: List<String> = emptyList(),
    val tmdbId: String? = null,
    val doubanId: String? = null,
    val imdbId: String? = null,
    val link: String? = null,
    /** 匹配到本地媒体源后的条目 id，点卡片直接进资源详情。 */
    val matchedItemId: String? = null,
    val matchedTitle: String? = null,
    /** 已经在 MoviePilot 里订阅过（本轮会话里点过订阅，或上次缓存里记着）。 */
    val subscribed: Boolean = false,
)

/** 一份按天的推荐。errors 原样展示在页头，不全量失败也能用。 */
@Serializable
data class DiscoverFeed(
    val date: String = "",
    val fetchedAt: Long = 0L,
    val items: Map<String, List<DiscoverItem>> = emptyMap(),
    val tmdbError: String? = null,
    val doubanError: String? = null,
    val subscribedIds: Set<String> = emptySet(),
    val matchedIds: Map<String, String> = emptyMap(),
)

// ---------------------------------------------------------------- TMDB DTO

@Serializable
data class TmdbListDto(
    val results: List<TmdbEntryDto> = emptyList(),
)

@Serializable
data class TmdbEntryDto(
    val id: Long = 0,
    val media_type: String? = null,
    val title: String? = null,
    val name: String? = null,
    val original_title: String? = null,
    val original_name: String? = null,
    val release_date: String? = null,
    val first_air_date: String? = null,
    val vote_average: Double? = null,
    val vote_count: Long? = null,
    val poster_path: String? = null,
    val backdrop_path: String? = null,
    val overview: String? = null,
    val genre_ids: List<Int> = emptyList(),
)

@Serializable
data class TmdbDetailDto(
    val id: Long = 0,
    val title: String? = null,
    val name: String? = null,
    val original_title: String? = null,
    val original_name: String? = null,
    val overview: String? = null,
    val release_date: String? = null,
    val first_air_date: String? = null,
    val vote_average: Double? = null,
    val vote_count: Long? = null,
    val poster_path: String? = null,
    val backdrop_path: String? = null,
    val homepage: String? = null,
    val runtime: Int? = null,
    val episode_run_time: List<Int> = emptyList(),
    val number_of_episodes: Int? = null,
    val genres: List<TmdbNamedDto> = emptyList(),
    val production_countries: List<TmdbNamedDto> = emptyList(),
    val credits: TmdbCreditsDto? = null,
    val external_ids: TmdbExternalDto? = null,
)

@Serializable
data class TmdbNamedDto(val name: String? = null)

@Serializable
data class TmdbCreditsDto(
    val cast: List<TmdbNamedDto> = emptyList(),
    val crew: List<TmdbCrewDto> = emptyList(),
)

@Serializable
data class TmdbCrewDto(val name: String? = null, val job: String? = null)

@Serializable
data class TmdbExternalDto(
    @SerialName("imdb_id") val imdbId: String? = null,
)

// ---------------------------------------------------------------- 豆瓣 DTO

@Serializable
data class DoubanListDto(
    val subjects: List<DoubanSubjectDto> = emptyList(),
)

@Serializable
data class DoubanSubjectDto(
    val id: String? = null,
    val title: String? = null,
    val rate: String? = null,
    val cover: String? = null,
    val url: String? = null,
    val episodes_info: String? = null,
)

@Serializable
data class DoubanDetailDto(
    val title: String? = null,
    val original_title: String? = null,
    val year: String? = null,
    val intro: String? = null,
    val rating: DoubanRatingDto? = null,
    val genres: List<String> = emptyList(),
    val countries: List<String> = emptyList(),
    val durations: List<String> = emptyList(),
    val director: List<DoubanNamedDto> = emptyList(),
    val actors: List<DoubanNamedDto> = emptyList(),
    val directors: List<DoubanNamedDto> = emptyList(),
    @SerialName("cover_url") val coverUrl: String? = null,
    val pic: DoubanPicDto? = null,
    val episodes_count: Int? = null,
    @SerialName("url") val linkUrl: String? = null,
)

@Serializable
data class DoubanRatingDto(
    val value: Double? = null,
    val count: Int? = null,
)

@Serializable
data class DoubanNamedDto(val name: String? = null)

@Serializable
data class DoubanPicDto(
    val large: String? = null,
    val normal: String? = null,
)

@Serializable
data class MoviePilotResultDto(
    val success: Boolean? = null,
    val message: String? = null,
    val detail: String? = null,
)
