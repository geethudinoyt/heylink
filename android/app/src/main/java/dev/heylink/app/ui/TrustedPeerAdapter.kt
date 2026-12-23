package dev.heylink.app.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import dev.heylink.app.data.PeerRecord
import dev.heylink.app.databinding.ItemTrustedBinding

class TrustedPeerAdapter(
    private val onSend: (PeerRecord) -> Unit,
    private val onForget: (PeerRecord) -> Unit,
) : RecyclerView.Adapter<TrustedPeerAdapter.Holder>() {

    private val items = mutableListOf<PeerRecord>()

    fun submit(list: List<PeerRecord>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemTrustedBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            peerName.text = item.name
            peerDetails.text = "${item.platform} · ${item.fingerprint.take(12)}…"
            sendButton.setOnClickListener { onSend(item) }
            forgetButton.setOnClickListener { onForget(item) }
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemTrustedBinding) : RecyclerView.ViewHolder(binding.root)
}
