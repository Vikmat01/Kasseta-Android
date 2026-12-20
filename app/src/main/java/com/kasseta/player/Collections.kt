package com.kasseta.player

import org.json.JSONArray

/** IDs include the cue sub-index. Missing cards do not erase saved entries. */
object Playlists {
    const val favorites = "Избранное"
    private val data by lazy { App.ctx.getSharedPreferences("playlists", 0) }
    private var last: String? = null
    fun heard(id: String) {
        if (last == id) return
        last = id
        data.edit().putInt("plays:$id", count(id) + 1)
            .putLong("time:$id", System.currentTimeMillis()).apply()
    }
    fun count(id: String) = data.getInt("plays:$id", 0)
    fun time(id: String) = data.getLong("time:$id", 0)
    fun read(name: String): List<String> {
        val arr = JSONArray(data.getString(name, "[]") ?: "[]")
        return List(arr.length()) { arr.getString(it) }
    }
    fun names() = listOf(favorites) + read("names")
    private var favoriteSet: Set<String>? = null
    fun isFavorite(id: String): Boolean {
        val set = favoriteSet ?: read("list:$favorites").toHashSet().also { favoriteSet = it }
        return id in set
    }
    fun save(key: String, ids: List<String>) {
        if (key == "list:$favorites") favoriteSet = null
        data.edit().putString(key, JSONArray(ids).toString()).apply()
    }
    fun toggle(name: String, id: String) {
        val key = "list:$name"
        val old = read(key)
        save(key, if (id in old) old - id else old + id)
    }
}
