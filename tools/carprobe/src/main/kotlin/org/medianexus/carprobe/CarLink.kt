package org.medianexus.carprobe

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock

/**
 * A stand-in for Android Auto's car connection provider (`content://androidx.car.app.connection`),
 * which the car library's `CarConnection` asks whether the phone is projecting to a car. Test
 * rig only: the emulator has no real Android Auto. A walk sets the answer:
 *
 *     adb shell content call --uri content://androidx.car.app.connection --method set --arg 2   (projecting)
 *     adb shell content call --uri content://androidx.car.app.connection --method set --arg 0   (not connected)
 *     adb shell content call --uri content://androidx.car.app.connection --method hold --arg 8000
 *
 * `set` announces the change with the broadcast Android Auto sends; `hold` makes the answers
 * asked for in the next N ms wait that long first (a car library that has not answered yet);
 * `flap` N connects and N disconnects, half a second apart, ending disconnected; `silent` sets
 * the answer with no broadcast; `unreadable 1` makes every answer an empty cursor.
 */
class CarLink : ContentProvider() {
    private val kept get() = context!!.getSharedPreferences("car", Context.MODE_PRIVATE)

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val wait = kept.getLong("hold_until", 0) - SystemClock.elapsedRealtime()
        if (wait > 0) SystemClock.sleep(wait)
        if (kept.getBoolean("unreadable", false)) return MatrixCursor(arrayOf("CarConnectionState"))
        return MatrixCursor(arrayOf("CarConnectionState")).apply { addRow(arrayOf<Any>(kept.getInt("type", 0))) }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        when (method) {
            "set" -> {
                kept.edit().putInt("type", arg?.toIntOrNull() ?: 0).commit()
                context!!.sendBroadcast(Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
            }
            // Changed with no broadcast, as when Android Auto dies or its broadcast is held back.
            "silent" -> kept.edit().putInt("type", arg?.toIntOrNull() ?: 0).commit()
            // 1: every answer is an empty cursor (a read that fails); 0: answers again.
            "unreadable" -> kept.edit().putBoolean("unreadable", arg == "1").commit()
            "hold" -> kept.edit().putLong("hold_until", SystemClock.elapsedRealtime() + (arg?.toLongOrNull() ?: 0)).commit()
            // N connects and N disconnects, one every half second, ending disconnected.
            "flap" -> Thread {
                repeat(2 * (arg?.toIntOrNull() ?: 10)) { i ->
                    kept.edit().putInt("type", if (i % 2 == 0) 2 else 0).commit()
                    context!!.sendBroadcast(Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
                    if (i < 2 * (arg?.toIntOrNull() ?: 10) - 1) SystemClock.sleep(500)
                }
            }.start()
        }
        return Bundle().apply { putInt("type", kept.getInt("type", 0)) }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
