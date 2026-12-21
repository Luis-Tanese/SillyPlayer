package dev.sillyplayer.ui

import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import dev.sillyplayer.R

// refresh both maps with the sync-icons script whenever icons or menu labels change
private val icons =
    mapOf(
        "archive" to R.drawable.ic_archive,
        "archive-restore" to R.drawable.ic_archive_restore,
        "arrow-down" to R.drawable.ic_arrow_down,
        "arrow-down-up" to R.drawable.ic_arrow_down_up,
        "arrow-left" to R.drawable.ic_arrow_left,
        "arrow-right" to R.drawable.ic_arrow_right,
        "arrow-up" to R.drawable.ic_arrow_up,
        "check" to R.drawable.ic_check,
        "chevron-down" to R.drawable.ic_chevron_down,
        "chevron-right" to R.drawable.ic_chevron_right,
        "chevron-up" to R.drawable.ic_chevron_up,
        "circle-help" to R.drawable.ic_circle_help,
        "clock" to R.drawable.ic_clock,
        "copy" to R.drawable.ic_copy,
        "download" to R.drawable.ic_download,
        "ellipsis" to R.drawable.ic_ellipsis,
        "external-link" to R.drawable.ic_external_link,
        "fast-forward" to R.drawable.ic_fast_forward,
        "file-input" to R.drawable.ic_file_input,
        "file-output" to R.drawable.ic_file_output,
        "file-text" to R.drawable.ic_file_text,
        "files" to R.drawable.ic_files,
        "folder" to R.drawable.ic_folder,
        "folder-search" to R.drawable.ic_folder_search,
        "gauge" to R.drawable.ic_gauge,
        "grip-vertical" to R.drawable.ic_grip_vertical,
        "headphones" to R.drawable.ic_headphones,
        "heart" to R.drawable.ic_heart,
        "heart-filled" to R.drawable.ic_heart_filled,
        "history" to R.drawable.ic_history,
        "image" to R.drawable.ic_image,
        "info" to R.drawable.ic_info,
        "keyboard" to R.drawable.ic_keyboard,
        "link-2-off" to R.drawable.ic_link_2_off,
        "list-checks" to R.drawable.ic_list_checks,
        "list-end" to R.drawable.ic_list_end,
        "list-minus" to R.drawable.ic_list_minus,
        "list-music" to R.drawable.ic_list_music,
        "list-plus" to R.drawable.ic_list_plus,
        "list-start" to R.drawable.ic_list_start,
        "list-x" to R.drawable.ic_list_x,
        "maximize" to R.drawable.ic_maximize,
        "mic-vocal" to R.drawable.ic_mic_vocal,
        "minimize" to R.drawable.ic_minimize,
        "moon" to R.drawable.ic_moon,
        "music-2" to R.drawable.ic_music_2,
        "palette" to R.drawable.ic_palette,
        "pause" to R.drawable.ic_pause,
        "pencil" to R.drawable.ic_pencil,
        "pin" to R.drawable.ic_pin,
        "pin-off" to R.drawable.ic_pin_off,
        "play" to R.drawable.ic_play,
        "plus" to R.drawable.ic_plus,
        "qr-code" to R.drawable.ic_qr_code,
        "refresh-cw" to R.drawable.ic_refresh_cw,
        "repeat" to R.drawable.ic_repeat,
        "repeat-1" to R.drawable.ic_repeat_1,
        "rewind" to R.drawable.ic_rewind,
        "rotate-ccw" to R.drawable.ic_rotate_ccw,
        "save" to R.drawable.ic_save,
        "search" to R.drawable.ic_search,
        "settings" to R.drawable.ic_settings,
        "share-2" to R.drawable.ic_share_2,
        "shield-check" to R.drawable.ic_shield_check,
        "shuffle" to R.drawable.ic_shuffle,
        "skip-back" to R.drawable.ic_skip_back,
        "skip-forward" to R.drawable.ic_skip_forward,
        "sliders-vertical" to R.drawable.ic_sliders_vertical,
        "sparkles" to R.drawable.ic_sparkles,
        "sun" to R.drawable.ic_sun,
        "trash-2" to R.drawable.ic_trash_2,
        "user-round" to R.drawable.ic_user_round,
        "volume-2" to R.drawable.ic_volume_2,
        "volume-x" to R.drawable.ic_volume_x,
        "wifi" to R.drawable.ic_wifi,
        "wrench" to R.drawable.ic_wrench,
        "x" to R.drawable.ic_x,
    )

internal val menuIcons =
    mapOf(
        "music.bulk.playNext" to "list-start",
        "music.bulk.addToQueue" to "list-end",
        "music.bulk.addToPlaylist" to "list-plus",
        "music.bulk.editTags" to "pencil",
        "music.bulk.cleanTitles" to "sparkles",
        "music.bulk.removeFromLibrary" to "list-minus",
        "music.bulk.moveToTrash" to "trash-2",
        "music.removeFromPlaylist" to "list-minus",
        "music.removeFromAlbum" to "list-minus",
        "music.newPlaylist" to "plus",
        "music.importPlaylist" to "file-input",
        "music.exportPlaylist" to "file-output",
        "music.exportAlbum" to "file-output",
        "music.editPlaylist" to "pencil",
        "music.editAlbum" to "pencil",
        "music.deletePlaylist" to "trash-2",
        "music.deleteAlbum" to "trash-2",
        "music.pinPlaylist" to "pin",
        "music.unpinPlaylist" to "pin-off",
        "music.pinArtist" to "pin",
        "music.unpinArtist" to "pin-off",
        "music.removeDuplicates" to "files",
        "music.changeCover" to "image",
        "player.speed" to "gauge",
        "player.songVolume" to "volume-2",
        "player.eq" to "sliders-vertical",
        "player.sleepTimer" to "clock",
        "player.likeAdd" to "heart",
        "player.likeRemove" to "heart-filled",
        "player.shuffle.excludeSong" to "music-2",
        "player.shuffle.includeSong" to "music-2",
        "player.shuffle.excludeArtist" to "user-round",
        "player.shuffle.includeArtist" to "user-round",
        "player.metadata.title" to "pencil",
        "player.songInfo" to "info",
        "player.sourceLink" to "external-link",
        "player.lyrics.title" to "mic-vocal",
        "player.lyrics.search" to "search",
        "player.lyrics.edit" to "file-text",
        "player.lyrics.clear" to "trash-2",
        "player.lyrics.embed" to "save",
        "player.lyrics.suppressAuto" to "link-2-off",
        "player.lyrics.refresh" to "refresh-cw",
        "online.spotify.title" to "list-music",
        "online.spotify.import" to "download",
        "settings.category.appearance" to "palette",
        "settings.category.playback" to "play",
        "settings.category.library" to "folder",
        "settings.category.sync" to "refresh-cw",
        "settings.category.backup" to "archive",
        "settings.category.permissions" to "shield-check",
        "settings.category.shortcuts" to "keyboard",
        "settings.category.about" to "info",
    )

@Composable
fun Glyph(
    name: String,
    description: String? = null,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    val drawable = icons[name] ?: run {
        android.util.Log.w("SillyPlayer", "Unknown icon $name")
        return
    }
    Icon(painterResource(drawable), description, modifier, tint = tint)
}

internal fun menuIcon(key: String): String =
    menuIcons[key] ?: run {
        android.util.Log.w("SillyPlayer", "Missing menu icon for $key")
        ""
    }
