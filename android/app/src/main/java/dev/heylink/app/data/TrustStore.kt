package dev.heylink.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray

/**
 * Persistent trust store of paired peers. Backed by app-private
 * SharedPreferences; the public keys here are what identity checks compare.
 */
class TrustStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("heylink_peers", Context.MODE_PRIVATE)
    private val lock = Any()
    private val _peers = MutableStateFlow<List<PeerRecord>>(emptyList())
    val peers: StateFlow<List<PeerRecord>> = _peers

    init {
        _peers.value = load()
    }

    fun get(id: String): PeerRecord? = _peers.value.firstOrNull { it.id == id }

    fun put(record: PeerRecord) {
        synchronized(lock) {
            val list = load().filterNot { it.id == record.id } + record
            save(list)
        }
    }

    fun remove(id: String) {
        synchronized(lock) {
            save(load().filterNot { it.id == id })
        }
    }

    fun updateLastAddress(id: String, host: String, port: Int) {
        if (host.isBlank() || port <= 0) return
        synchronized(lock) {
            val list = load().map {
                if (it.id == id) it.copy(lastHost = host, lastPort = port) else it
            }
            save(list)
        }
    }

    private fun load(): List<PeerRecord> {
        val raw = prefs.getString(KEY_PEERS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i)
                    if (item != null) {
                        PeerRecord.fromJson(item)?.let { add(it) }
                    }
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun save(list: List<PeerRecord>) {
        val array = JSONArray()
        list.sortedBy { it.name.lowercase() }.forEach { array.put(it.toJson()) }
        prefs.edit().putString(KEY_PEERS, array.toString()).apply()
        _peers.value = list.sortedBy { it.name.lowercase() }
    }

    companion object {
        private const val KEY_PEERS = "peers"
    }
}
