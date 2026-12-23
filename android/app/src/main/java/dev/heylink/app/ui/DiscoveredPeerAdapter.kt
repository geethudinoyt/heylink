package dev.heylink.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import dev.heylink.app.data.DiscoveredPeer
import dev.heylink.app.databinding.ItemPeerBinding

class DiscoveredPeerAdapter(
    private val onPair: (DiscoveredPeer) -> Unit,
) : RecyclerView.Adapter<DiscoveredPeerAdapter.Holder>() {

    private val items = mutableListOf<DiscoveredPeer>()

    fun submit(list: List<DiscoveredPeer>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemPeerBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            peerName.text = item.name
            peerDetails.text = "${item.platform} · ${item.host}:${item.port}"
            pairingBadge.visibility = if (item.pairingOpen) View.VISIBLE else View.GONE
            pairButton.setOnClickListener { onPair(item) }
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemPeerBinding) : RecyclerView.ViewHolder(binding.root)
}
