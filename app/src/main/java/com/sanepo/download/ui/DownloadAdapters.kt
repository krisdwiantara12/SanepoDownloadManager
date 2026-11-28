package com.sanepo.download.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sanepo.download.R
import com.sanepo.download.engine.DownloadUtils
import com.sanepo.download.model.DownloadStatus
import com.sanepo.download.model.DownloadTask
import com.sanepo.download.model.GrabbedMediaItem

class DownloadTaskAdapter(
    private val onPrimaryAction: (DownloadTask) -> Unit,
    private val onDetailAction: (DownloadTask) -> Unit
) : ListAdapter<DownloadTask, DownloadTaskAdapter.Holder>(DIFF) {

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<DownloadTask>() {
            override fun areItemsTheSame(oldItem: DownloadTask, newItem: DownloadTask): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: DownloadTask, newItem: DownloadTask): Boolean =
                oldItem == newItem

            override fun getChangePayload(oldItem: DownloadTask, newItem: DownloadTask): Any = Unit
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_download_task, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position), onPrimaryAction, onDetailAction)
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        holder.bind(getItem(position), onPrimaryAction, onDetailAction)
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val tvFileName: TextView = view.findViewById(R.id.tvTaskFileName)
        private val tvMeta: TextView = view.findViewById(R.id.tvTaskMeta)
        private val tvChip: TextView = view.findViewById(R.id.tvTaskStatusChip)
        private val segmentView: SegmentProgressView = view.findViewById(R.id.segmentProgressView)
        private val tvSpeedEta: TextView = view.findViewById(R.id.tvTaskSpeedEta)
        private val btnPrimary: Button = view.findViewById(R.id.btnTaskPrimaryAction)
        private val btnSecondary: Button = view.findViewById(R.id.btnTaskSecondaryAction)
        private val tvErrorNote: TextView = view.findViewById(R.id.tvTaskErrorNote)

        fun bind(
            task: DownloadTask,
            onPrimaryAction: (DownloadTask) -> Unit,
            onDetailAction: (DownloadTask) -> Unit
        ) {
            val ctx = itemView.context
            tvFileName.text = task.fileName

            val segLabel = when {
                task.isHlsStream -> "HLS Stream"
                task.supportsResume -> "${task.segments.size.coerceAtLeast(1)} segmen"
                else -> "1 koneksi"
            }
            val sizeLabel = if (task.totalBytes > 0L) {
                "${DownloadUtils.formatBytes(task.downloadedBytes)} / ${DownloadUtils.formatBytes(task.totalBytes)}"
            } else {
                DownloadUtils.formatBytes(task.downloadedBytes)
            }
            tvMeta.text = "${task.category.label} · $segLabel · $sizeLabel"

            val pct = task.overallPercent()
            tvChip.text = when (task.status) {
                DownloadStatus.COMPLETED -> "SELESAI"
                DownloadStatus.FAILED -> "GAGAL"
                else -> if (task.totalBytes > 0L) "$pct%" else task.status.label.take(8)
            }
            val chipColor = when (task.status) {
                DownloadStatus.COMPLETED -> R.color.status_live
                DownloadStatus.FAILED -> R.color.status_err
                DownloadStatus.PAUSED, DownloadStatus.PAUSED_WAITING_WIFI -> R.color.status_warn
                else -> R.color.accent_ink
            }
            tvChip.setTextColor(ContextCompat.getColor(ctx, chipColor))

            segmentView.setProgressData(task.segments, task.status, pct)

            tvSpeedEta.text = when (task.status) {
                DownloadStatus.DOWNLOADING ->
                    "${task.activeConnections} aktif · ${DownloadUtils.formatSpeed(task.speedBytesPerSec)} · Sisa ${DownloadUtils.formatEta(task.etaSeconds)}"
                DownloadStatus.COMPLETED ->
                    "Tersimpan di Download/SanepoDM/${task.category.subFolder}"
                DownloadStatus.PAUSED_WAITING_WIFI ->
                    "Menunggu koneksi Wi-Fi tersambung"
                DownloadStatus.SCHEDULED ->
                    "Terjadwal mulai otomatis"
                DownloadStatus.FAILED ->
                    "Terhenti pada $pct% (data bagian tersimpan)"
                else ->
                    task.status.label
            }

            btnPrimary.text = when (task.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.PROBING, DownloadStatus.SCHEDULED -> "Jeda"
                DownloadStatus.PAUSED, DownloadStatus.PAUSED_WAITING_WIFI -> "Lanjut"
                DownloadStatus.FAILED -> "Perbarui Link"
                DownloadStatus.COMPLETED -> "Buka File"
                DownloadStatus.ASSEMBLING -> "Proses..."
            }
            btnPrimary.isEnabled = task.status != DownloadStatus.ASSEMBLING
            btnPrimary.setOnClickListener { onPrimaryAction(task) }
            btnSecondary.setOnClickListener { onDetailAction(task) }
            itemView.setOnClickListener { onDetailAction(task) }

            if (!task.errorMessage.isNullOrBlank() && task.status == DownloadStatus.FAILED) {
                tvErrorNote.visibility = View.VISIBLE
                tvErrorNote.text = task.errorMessage
            } else {
                tvErrorNote.visibility = View.GONE
            }
        }
    }
}

class GrabbedMediaAdapter(
    private val onDownloadClicked: (GrabbedMediaItem) -> Unit
) : RecyclerView.Adapter<GrabbedMediaAdapter.Holder>() {

    private val items = mutableListOf<GrabbedMediaItem>()

    fun submitList(newItems: List<GrabbedMediaItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_grabbed_media, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], onDownloadClicked)
    }

    override fun getItemCount(): Int = items.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val tvName: TextView = view.findViewById(R.id.tvMediaFileName)
        private val tvMeta: TextView = view.findViewById(R.id.tvMediaMeta)
        private val btnDownload: Button = view.findViewById(R.id.btnMediaDownload)

        fun bind(item: GrabbedMediaItem, onDownload: (GrabbedMediaItem) -> Unit) {
            tvName.text = item.fileName
            val streamTag = if (item.isHls) "HLS Stream M3U8" else if (item.contentLength > 0L) DownloadUtils.formatBytes(item.contentLength) else item.mimeType
            tvMeta.text = "${item.category.label} · $streamTag"
            btnDownload.setOnClickListener { onDownload(item) }
        }
    }
}
