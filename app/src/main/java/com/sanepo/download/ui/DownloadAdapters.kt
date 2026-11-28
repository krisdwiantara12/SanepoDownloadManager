package com.sanepo.download.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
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
import com.sanepo.download.model.PageLinkItem
import java.util.Locale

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
            val lowerExt = task.fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)

            val segLabel = when {
                task.isHlsStream -> "HLS Stream"
                task.supportsResume -> "${task.segments.size.coerceAtLeast(1)} segmen"
                task.totalBytes <= 0L && task.status == DownloadStatus.QUEUED -> "${task.requestedConnections} segmen"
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
                DownloadStatus.PAUSED,
                DownloadStatus.PAUSED_WAITING_WIFI,
                DownloadStatus.PAUSED_WAITING_NETWORK,
                DownloadStatus.PAUSED_LOW_BATTERY -> R.color.status_warn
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
                DownloadStatus.PAUSED_WAITING_NETWORK ->
                    "Menunggu sinyal internet pulih otomatis"
                DownloadStatus.PAUSED_LOW_BATTERY ->
                    task.errorMessage ?: "Menunggu pengisi daya / baterai cukup"
                DownloadStatus.SCHEDULED ->
                    "Terjadwal mulai otomatis"
                DownloadStatus.QUEUED ->
                    if (task.retryCount > 0) "Mencoba ulang otomatis ke-${task.retryCount}..." else task.status.label
                DownloadStatus.FAILED ->
                    "Terhenti pada $pct% (data bagian tersimpan)"
                else ->
                    task.status.label
            }

            btnPrimary.text = when (task.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.PROBING, DownloadStatus.SCHEDULED -> "Jeda"
                DownloadStatus.PAUSED,
                DownloadStatus.PAUSED_WAITING_WIFI,
                DownloadStatus.PAUSED_WAITING_NETWORK,
                DownloadStatus.PAUSED_LOW_BATTERY -> "Lanjut"
                DownloadStatus.FAILED -> "Perbarui Link"
                DownloadStatus.COMPLETED -> when (lowerExt) {
                    "apk" -> "Pasang APK"
                    "zip" -> "Isi / Ekstrak"
                    else -> "Buka File"
                }
                DownloadStatus.ASSEMBLING -> "Proses..."
            }
            btnPrimary.isEnabled = task.status != DownloadStatus.ASSEMBLING
            btnPrimary.setOnClickListener { onPrimaryAction(task) }
            btnSecondary.setOnClickListener { onDetailAction(task) }
            itemView.setOnClickListener { onDetailAction(task) }

            if (!task.errorMessage.isNullOrBlank() && (task.status == DownloadStatus.FAILED || task.status == DownloadStatus.PAUSED_WAITING_NETWORK)) {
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
            val streamTag = when {
                !item.sourceTag.isNullOrBlank() && item.contentLength > 0L ->
                    "${item.sourceTag} · ${DownloadUtils.formatBytes(item.contentLength)}"
                !item.sourceTag.isNullOrBlank() ->
                    item.sourceTag
                item.isHls -> "HLS Stream M3U8"
                item.contentLength > 0L -> DownloadUtils.formatBytes(item.contentLength)
                else -> item.mimeType
            }
            val prefix = if (item.sourceTag.isNullOrBlank()) "${item.category.label} · " else ""
            tvMeta.text = "$prefix$streamTag"
            btnDownload.setOnClickListener { onDownload(item) }
        }
    }
}

class PageLinkAdapter(
    private val onSelectionChanged: () -> Unit
) : RecyclerView.Adapter<PageLinkAdapter.Holder>() {

    private val visibleItems = mutableListOf<PageLinkItem>()

    fun submitVisible(items: List<PageLinkItem>) {
        visibleItems.clear()
        visibleItems.addAll(items)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_page_link, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(visibleItems[position]) {
            notifyItemChanged(position)
            onSelectionChanged()
        }
    }

    override fun getItemCount(): Int = visibleItems.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val cbSelect: CheckBox = view.findViewById(R.id.cbPageLinkSelect)
        private val tvName: TextView = view.findViewById(R.id.tvPageLinkName)
        private val tvUrl: TextView = view.findViewById(R.id.tvPageLinkUrl)

        fun bind(item: PageLinkItem, onToggle: () -> Unit) {
            cbSelect.isChecked = item.selected
            tvName.text = item.fileName
            val extBadge = item.extension.uppercase(Locale.ROOT).ifBlank { "LINK" }
            tvUrl.text = "${item.category.label} [$extBadge] · ${item.url}"
            itemView.setOnClickListener {
                item.selected = !item.selected
                onToggle()
            }
        }
    }
}
