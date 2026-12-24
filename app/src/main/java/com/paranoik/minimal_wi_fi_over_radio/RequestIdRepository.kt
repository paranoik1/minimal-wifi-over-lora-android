package com.paranoik.minimal_wi_fi_over_radio

import android.content.Context
import android.content.SharedPreferences

/**
 * Хранилище последнего выданного req_id для каждого пользователя.
 *
 * Сервер требует, чтобы req_id нового запроса был больше предыдущего,
 * поэтому значение нельзя сбрасывать при перезапуске приложения.
 * Хранится в обычном приватном SharedPreferences: req_id не является секретом.
 */
class RequestIdRepository(context: Context) {

    companion object {
        private const val PREFS_NAME = "lora_request_ids"
        private const val FIRST_REQ_ID = 1
        private const val MAX_REQ_ID = 0xFFFF
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Выдаёт следующий req_id для пользователя и сразу сохраняет его.
     * Возвращает null, если 16-битный диапазон исчерпан или запись не удалась.
     */
    @Synchronized
    fun next(userId: Int): UInt? {
        val key = keyFor(userId)
        val last = prefs.getInt(key, -1)
        val next = when {
            last < 0 -> FIRST_REQ_ID
            last >= MAX_REQ_ID -> return null
            else -> last + 1
        }
        val committed = prefs.edit().putInt(key, next).commit()
        return if (committed) next.toUInt() else null
    }

    @Synchronized
    fun get(userId: Int): UInt? {
        val key = keyFor(userId)
        val last = prefs.getInt(key, -1)
        return when {
            last < 0 -> null
            else -> last.toUInt()
        }
    }

    private fun keyFor(userId: Int): String = "last_req_id_$userId"
}
