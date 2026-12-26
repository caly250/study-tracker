package com.studytracker.app.data

import android.content.Context
import android.content.SharedPreferences

class AppPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("study_tracker_prefs", Context.MODE_PRIVATE)

    var manualRootPath: String?
        get() = prefs.getString(KEY_MANUAL_ROOT, null)
        set(value) = prefs.edit().putString(KEY_MANUAL_ROOT, value).apply()

    var selectedCourseId: String
        get() = prefs.getString(KEY_SELECTED_COURSE, COURSE_ALL) ?: COURSE_ALL
        set(value) = prefs.edit().putString(KEY_SELECTED_COURSE, value).apply()

    var playbackSpeed: Float
        get() = prefs.getFloat(KEY_PLAYBACK_SPEED, 1.0f).coerceIn(0.25f, 4.0f)
        set(value) = prefs.edit().putFloat(KEY_PLAYBACK_SPEED, value.coerceIn(0.25f, 4.0f)).apply()

    var sortType: SortType
        get() = try {
            SortType.valueOf(prefs.getString(KEY_SORT_TYPE, SortType.NAME.name) ?: SortType.NAME.name)
        } catch (_: Exception) {
            SortType.NAME
        }
        set(value) = prefs.edit().putString(KEY_SORT_TYPE, value.name).apply()

    var sortReverse: Boolean
        get() = prefs.getBoolean(KEY_SORT_REVERSE, false)
        set(value) = prefs.edit().putBoolean(KEY_SORT_REVERSE, value).apply()

    var expandedSubjects: Set<String>
        get() = prefs.getStringSet(KEY_EXPANDED_SUBJECTS, emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_EXPANDED_SUBJECTS, value).apply()

    companion object {
        const val COURSE_ALL = "__ALL__"
        private const val KEY_MANUAL_ROOT = "manual_root_path"
        private const val KEY_SELECTED_COURSE = "selected_course_id"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_SORT_TYPE = "sort_type"
        private const val KEY_SORT_REVERSE = "sort_reverse"
        private const val KEY_EXPANDED_SUBJECTS = "expanded_subjects"
    }
}
