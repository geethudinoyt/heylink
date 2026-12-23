package dev.heylink.app.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import dev.heylink.app.databinding.ItemSessionBinding
import dev.heylink.app.net.SessionInfo
import dev.heylink.app.net.SessionState

class SessionAdapter(
    private val onSend: (String) -> Unit,
    private val onDisconnect: (String) -> Unit,
) : RecyclerView.Adapter<SessionAdapter.Holder>() {

    private val items = mutableListOf<SessionInfo>()

    fun submit(list: List<SessionInfo>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemSessionBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            peerName.text = item.peerName
            peerDetails.text = "${item.platform} · ${item.address} · ${item.state.name}"
            sendButton.isEnabled = item.state == SessionState.CONNECTED
            sendButton.setOnClickListener { onSend(item.sessionId) }
            disconnectButton.setOnClickListener { onDisconnect(item.sessionId) }
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(val binding: ItemSessionBinding) : RecyclerView.ViewHolder(binding.root)
}
