package cn.sharinghub.headscale.tailscale_root.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import cn.sharinghub.headscale.tailscale_root.R
import java.util.Locale

data class Peer(
    val name: String,
    val ip: String,
    val os: String,
    val online: Boolean,
    val isExitNode: Boolean,
)

class PeerAdapter : RecyclerView.Adapter<PeerAdapter.PeerViewHolder>() {

    var onPeerClick: ((Peer) -> Unit)? = null

    private val items = mutableListOf<Peer>()

    fun submit(list: List<Peer>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PeerViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_peer, parent, false)
        return PeerViewHolder(view)
    }

    override fun onBindViewHolder(holder: PeerViewHolder, position: Int) {
        val peer = items[position]
        holder.bind(peer)
        holder.itemView.setOnClickListener { onPeerClick?.invoke(peer) }
    }

    override fun getItemCount(): Int = items.size

    class PeerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {

        private val avatar: TextView = itemView.findViewById(R.id.peer_avatar)
        private val name: TextView = itemView.findViewById(R.id.peer_name)
        private val subtitle: TextView = itemView.findViewById(R.id.peer_subtitle)
        private val badge: TextView = itemView.findViewById(R.id.peer_badge)
        private val statusDot: View = itemView.findViewById(R.id.peer_status_dot)

        fun bind(peer: Peer) {
            avatar.text = peer.name.take(1).uppercase(Locale.getDefault())
            name.text = peer.name
            subtitle.text = listOf(peer.ip, peer.os)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            badge.visibility = if (peer.isExitNode) View.VISIBLE else View.GONE
            statusDot.setBackgroundResource(
                if (peer.online) R.drawable.bg_dot_online else R.drawable.bg_dot_offline
            )
        }
    }
}
