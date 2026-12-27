package com.anidisk

import com.fasterxml.jackson.annotation.JsonProperty

// ---------------------------------------------------------------------------
// api.deadbase.host/api/v1/public (the JSON backend behind anidisk.org)
// ---------------------------------------------------------------------------

// GET /anime?{q,type,language,sort,page} -> { data: [...], page, limit, count }
data class AnimeListResponse(
    val data: List<AnimeCard>? = null,
    val page: Int? = null,
    val limit: Int? = null,
    val count: Int? = null,
)

// One card of the list / search results.
data class AnimeCard(
    val slug: String? = null,
    @JsonProperty("anime_name") val animeName: String? = null,
    val type: String? = null,              // "tv" | "movie"
    val poster: ImageSet? = null,
    val rating: String? = null,            // "8.78" (out of 10)
    @JsonProperty("age_rating") val ageRating: String? = null,
    val genres: List<String>? = null,
    @JsonProperty("season_count") val seasonCount: Int? = null,
)

data class ImageSet(
    val low: String? = null,
    val mid: String? = null,
    val high: String? = null,
)

// GET /anime/{slug} -> full detail
data class AnimeDetail(
    @JsonProperty("content_id") val contentId: Long? = null,
    val slug: String? = null,
    @JsonProperty("anime_name") val animeName: String? = null,
    val type: String? = null,              // "tv" | "movie"
    val poster: ImageSet? = null,
    val backdrop: ImageSet? = null,
    val overview: String? = null,
    val duration: Int? = null,             // minutes
    val rating: String? = null,            // "8.00"
    @JsonProperty("age_rating") val ageRating: String? = null,
    val genres: List<String>? = null,
    @JsonProperty("release_date") val releaseDate: String? = null, // "2026-12-02"
    @JsonProperty("post_slug") val postSlug: String? = null,
    val seasons: List<SeasonSummary>? = null,
    @JsonProperty("watch_servers") val watchServers: List<ServerRef>? = null,
    val screenshots: List<String>? = null,
)

data class SeasonSummary(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("season_name") val seasonName: String? = null,
    val poster: ImageSet? = null,
    val rating: String? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null,
    @JsonProperty("pack_count") val packCount: Int? = null,
    val status: String? = null,            // "completed" | "ongoing" | ...
)

// GET /anime/{slug}/season/{n} -> season detail with episodes
data class SeasonDetail(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("season_name") val seasonName: String? = null,
    @JsonProperty("post_slug") val postSlug: String? = null,
    val poster: ImageSet? = null,
    val overview: String? = null,
    val rating: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("total_episodes") val totalEpisodes: Int? = null,
    val status: String? = null,
    val dubs: List<DubRef>? = null,
    val episodes: List<EpisodeEntry>? = null,
    val packs: List<PackEntry>? = null,
    @JsonProperty("next_episodes") val nextEpisodes: List<NextEpisode>? = null,
)

data class DubRef(
    val platform: String? = null,
    val language: String? = null,
)

data class EpisodeEntry(
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    @JsonProperty("episode_name") val episodeName: String? = null,
    val note: String? = null,
    val img: ImageSet? = null,
    @JsonProperty("air_date") val airDate: String? = null,      // "2023-10-22"
    @JsonProperty("episode_rating") val episodeRating: String? = null,
    @JsonProperty("link_count") val linkCount: Int? = null,
)

data class PackEntry(
    @JsonProperty("pack_name") val packName: String? = null,
    @JsonProperty("start_ep") val startEp: Int? = null,
    @JsonProperty("end_ep") val endEp: Int? = null,
    @JsonProperty("link_count") val linkCount: Int? = null,
)

data class NextEpisode(
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    val status: String? = null,
    @JsonProperty("release_at") val releaseAt: String? = null,
    @JsonProperty("version_name") val versionName: String? = null,
    @JsonProperty("status_reason") val statusReason: String? = null,
    @JsonProperty("is_overdue") val isOverdue: Boolean? = null,
)

// Server reference on the detail / watch pages.
data class ServerRef(
    val name: String? = null,
    @JsonProperty("link_server_id") val linkServerId: Long? = null,
    val color: String? = null,
)

// GET /watch/{link_server_id}/resolve -> { embed_url }
data class ResolveResponse(
    @JsonProperty("embed_url") val embedUrl: String? = null,
)

// ---------------------------------------------------------------------------
// TMDB (backdrop + title logo lookup by name, anidisk exposes no external ids)
// ---------------------------------------------------------------------------

data class TmdbSearch(val results: List<TmdbResult>? = null)

data class TmdbResult(
    val id: Int? = null,
    val title: String? = null,                        // movie title
    val name: String? = null,                         // tv name
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,       // movie
    @JsonProperty("first_air_date") val firstAirDate: String? = null,    // tv
    @JsonProperty("genre_ids") val genreIds: List<Int>? = null,
)

data class TmdbImages(
    val logos: List<TmdbImage>? = null,
    val backdrops: List<TmdbImage>? = null,
)

data class TmdbImage(
    @JsonProperty("file_path") val filePath: String? = null,
    @JsonProperty("iso_639_1") val lang: String? = null,
)

// ---------------------------------------------------------------------------
// Data passed from load() to loadLinks() for one episode (or the movie).
// ---------------------------------------------------------------------------

data class EpisodeData(
    val slug: String,          // anime slug
    val season: Int?,          // null for movies
    val episode: Int?,         // null for movies
)
