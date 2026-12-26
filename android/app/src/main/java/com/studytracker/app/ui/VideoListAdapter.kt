package com.studytracker.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.studytracker.app.R
import com.studytracker.app.data.ListRow
import com.studytracker.app.data.VideoItem
import com.studytracker.app.data.WatchStatus
import com.studytracker.app.data.formatSeconds
import com.studytracker.app.databinding.ItemSubjectHeaderBinding
import com.studytracker.app.databinding.ItemVideoBinding

class VideoListAdapter(
    private val onToggleSubject: (String) -> Unit,
    private val onVideoClick: (VideoItem) -> Unit,
    private val onVideoMoreClick: (VideoItem, View) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<ListRow> = emptyList()

    fun submitRows(newRows: List<ListRow>) {
        rows = newRows
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int {
        return when (rows[position]) {
            is ListRow.SubjectHeader -> TYPE_HEADER
            is ListRow.VideoRow -> TYPE_VIDEO
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderVH(ItemSubjectHeaderBinding.inflate(inflater, parent, false))
        } else {
            VideoVH(ItemVideoBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is ListRow.SubjectHeader -> (holder as HeaderVH).bind(row)
            is ListRow.VideoRow -> (holder as VideoVH).bind(row.video)
        }
    }

    override fun getItemCount(): Int = rows.size

    inner class HeaderVH(private val b: ItemSubjectHeaderBinding) :
        RecyclerView.ViewHolder(b.root) {
        fun bind(row: ListRow.SubjectHeader) {
            b.tvArrow.text = if (row.isExpanded) "▼" else "▶"
            b.tvSubjectTitle.text = "📁 ${row.subjectName}"
            b.tvSubjectCount.text = "${row.completedCount}/${row.totalCount}"
            if (row.showCourseBadge) {
                b.tvCourseBadge.visibility = View.VISIBLE
                b.tvCourseBadge.text = row.courseName
            } else {
                b.tvCourseBadge.visibility = View.GONE
            }
            b.root.setOnClickListener { onToggleSubject(row.key) }
        }
    }

    inner class VideoVH(private val b: ItemVideoBinding) :
        RecyclerView.ViewHolder(b.root) {
        fun bind(video: VideoItem) {
            val ctx = b.root.context
            b.tvVideoName.text = video.name

            val (icon, colorRes) = when (video.status) {
                WatchStatus.COMPLETED -> "✅" to R.color.status_completed
                WatchStatus.WATCHING -> "🔄" to R.color.status_watching
                WatchStatus.NOT_STARTED -> "⭕" to R.color.text_primary
                WatchStatus.UNKNOWN -> "❓" to R.color.text_secondary
            }
            b.tvStatusIcon.text = icon
            b.tvVideoName.setTextColor(ContextCompat.getColor(ctx, colorRes))

            if (video.duration > 0) {
                b.pbVideo.visibility = View.VISIBLE
                b.pbVideo.progress = (video.progressRatio * 1000).toInt()
                b.tvVideoProgress.text =
                    "${formatSeconds(video.progress)} / ${formatSeconds(video.duration)}"
            } else {
                b.pbVideo.visibility = View.GONE
                b.tvVideoProgress.text = "未知时长"
            }

            b.root.setOnClickListener { onVideoClick(video) }
            b.root.setOnLongClickListener {
                onVideoMoreClick(video, b.btnMore)
                true
            }
            b.btnMore.setOnClickListener { onVideoMoreClick(video, b.btnMore) }
        }
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_VIDEO = 1
    }
}
