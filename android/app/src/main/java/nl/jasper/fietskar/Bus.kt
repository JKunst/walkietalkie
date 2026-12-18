package nl.jasper.fietskar

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Gedeelde log + status tussen service en scherm (zelfde proces). */
object Bus {
    val lines = ArrayDeque<String>()
    var listener: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.GERMANY)

    fun log(msg: String) {
        val line = "${fmt.format(Date())} $msg"
        synchronized(lines) {
            lines.addFirst(line)
            if (lines.size > 500) lines.removeLast()
        }
        android.util.Log.i("Fietskar", msg)
        update()
    }

    fun update() {
        main.post { listener?.invoke() }
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }
}
