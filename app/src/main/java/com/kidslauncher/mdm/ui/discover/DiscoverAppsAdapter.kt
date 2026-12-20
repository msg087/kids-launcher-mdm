package com.kidslauncher.mdm.ui.discover

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kidslauncher.mdm.databinding.ItemDiscoverAppBinding
import com.kidslauncher.mdm.server.dto.DiscoverApp
import kotlinx.coroutines.Job

/**
 * Recyclable store cards. Artwork work belongs to a holder, so a card leaving the screen cannot
 * paint a later app into the same recycled view.
 */
internal class DiscoverAppsAdapter(
    private val bind: (ItemDiscoverAppBinding, DiscoverApp, Boolean, Holder) -> Unit,
) : RecyclerView.Adapter<DiscoverAppsAdapter.Holder>() {
    private var apps: List<DiscoverApp> = emptyList()
    private var offline = false
    private val activeHolders = linkedSetOf<Holder>()

    class Holder(val binding: ItemDiscoverAppBinding) : RecyclerView.ViewHolder(binding.root) {
        var artworkJob: Job? = null
        var boundPackage = ""
        fun cancelArtwork() { artworkJob?.cancel(); artworkJob = null }
    }

    fun submit(next: List<DiscoverApp>, offline: Boolean) {
        cancelArtwork()
        apps = next
        this.offline = offline
        notifyDataSetChanged()
    }

    fun cancelArtwork() = activeHolders.forEach { it.cancelArtwork() }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(
        ItemDiscoverAppBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.cancelArtwork()
        holder.boundPackage = apps[position].packageName
        activeHolders += holder
        bind(holder.binding, apps[position], offline, holder)
    }

    override fun onViewRecycled(holder: Holder) {
        holder.cancelArtwork()
        activeHolders -= holder
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        cancelArtwork()
        activeHolders.clear()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun getItemCount() = apps.size
}
