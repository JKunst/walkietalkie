package nl.jasper.fietskar

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.ToneGenerator
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.view.KeyEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.random.Random

@SuppressLint("MissingPermission") // permissies worden in MainActivity gevraagd
class FietskarService : Service() {

    companion object {
        const val ACTION_START = "nl.jasper.fietskar.START"
        const val ACTION_STOP = "nl.jasper.fietskar.STOP"
        const val ACTION_KID = "nl.jasper.fietskar.KID"

        // Moeten gelijk zijn aan de ESP32-sketch
        val SVC: UUID = UUID.fromString("7a3f0001-4c6b-4e2a-9b1d-2f0c1a5e9d01")
        val HB: UUID = UUID.fromString("7a3f0002-4c6b-4e2a-9b1d-2f0c1a5e9d01")
        val EVT: UUID = UUID.fromString("7a3f0003-4c6b-4e2a-9b1d-2f0c1a5e9d01")
        val CMD: UUID = UUID.fromString("7a3f0004-4c6b-4e2a-9b1d-2f0c1a5e9d01")
        val AUD: UUID = UUID.fromString("7a3f0005-4c6b-4e2a-9b1d-2f0c1a5e9d01")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val CHANNEL = "fietskar"
        private const val NOTIF_ID = 1

        @Volatile var running = false
        @Volatile var mode = 0            // 0 = uit, 1 = luisteren
        @Volatile var kidEnabled = true
        @Volatile var bleState = "-"
        @Volatile var lastHbTime = 0L
        @Volatile var maxGap = 0L
        @Volatile var missed = 0L
        @Volatile var reconnects = 0
        @Volatile var audioPackets = 0L
        @Volatile var audioLost = 0L
        @Volatile var mtu = 23
        @Volatile var audioPeak = 0      // hoogste niveau van het laatste stukje geluid (0..32767)

        private const val RATE = 16000
        private val IDX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)
        private val STEP = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230,
            253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963,
            1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327,
            3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442,
            11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
        )

        fun modeName() = if (mode == 0) "uit" else "luisteren"
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audio: AudioManager
    private var focus: AudioFocusRequest? = null
    private var session: MediaSession? = null
    private var track: AudioTrack? = null
    private var player: AudioTrack? = null
    private val pcm = ShortArray(1024)
    private val preroll = ShortArray(RATE * 60 / 1000)   // 60 ms stilte als buffer tegen haperen
    private var lastSeq = -1
    private var lastAudioTime = 0L
    private var tone: ToneGenerator? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var device: BluetoothDevice? = null
    private var gatt: BluetoothGatt? = null
    private var cmdChar: BluetoothGattCharacteristic? = null
    private val pendingNotify = ArrayDeque<BluetoothGattCharacteristic>()
    private var lastHb = -1L
    private var scanning = false
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopAll(); return START_NOT_STICKY }
            ACTION_KID -> {
                kidEnabled = !kidEnabled
                Bus.log("kinderknop ${if (kidEnabled) "aan" else "uit"} (scherm)")
                beep(if (kidEnabled) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK)
                sendCmd(); updateNotif()
            }
            else -> if (!running) startAll()
        }
        return START_STICKY
    }

    // ---------- start / stop ----------

    private fun startAll() {
        running = true; stopping = false
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        createChannel()
        setupSession()
        startForeground(
            NOTIF_ID, buildNotif(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fietskar:ble").apply { acquire() }
        tone = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
        requestFocus()
        startSilentTrack()
        startPlayer()
        Bus.log("service gestart")
        beep(ToneGenerator.TONE_PROP_BEEP2)
        startScan()
    }

    private fun stopAll() {
        stopping = true
        stopScan()
        gatt?.disconnect(); gatt?.close(); gatt = null; cmdChar = null
        session?.release(); session = null
        track?.stop(); track?.release(); track = null
        player?.stop(); player?.release(); player = null
        tone?.release(); tone = null
        focus?.let { audio.abandonAudioFocusRequest(it) }
        wakeLock?.let { if (it.isHeld) it.release() }
        running = false; bleState = "-"
        Bus.log("service gestopt")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) stopAll()
        super.onDestroy()
    }

    // ---------- audio + mediaknoppen ----------

    private val mediaAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private fun requestFocus() {
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(mediaAttrs)
            .setOnAudioFocusChangeListener { Bus.log("audiofocus: $it") }
            .build()
        audio.requestAudioFocus(focus!!)
    }

    /** Bijna-stille loop zodat onze MediaSession de mediaknoppen krijgt. */
    private fun startSilentTrack() {
        val rate = 16000
        val n = rate
        val data = ShortArray(n) { (Random.nextInt(5) - 2).toShort() }
        track = AudioTrack.Builder()
            .setAudioAttributes(mediaAttrs)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(n * 2)
            .build().apply {
                write(data, 0, n)
                setLoopPoints(0, n, -1)
                play()
            }
    }

    /** Speler voor het geluid uit de kar. */
    private fun startPlayer() {
        val fmt = AudioFormat.Builder()
            .setSampleRate(RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        player = AudioTrack.Builder()
            .setAudioAttributes(mediaAttrs)
            .setAudioFormat(fmt)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min * 4, RATE))   // ~0,5 s
            .build().apply { play() }
    }

    /** IMA ADPCM-pakket: seq(2) predictor(2) index(1) + data, 2 samples per byte (laag nibble eerst). */
    private fun onAudio(v: ByteArray) {
        if (v.size < 6) return
        val seq = (v[0].toInt() and 0xff) or ((v[1].toInt() and 0xff) shl 8)
        var pred = ((v[2].toInt() and 0xff) or ((v[3].toInt() and 0xff) shl 8)).toShort().toInt()
        var index = (v[4].toInt() and 0xff).coerceIn(0, 88)
        if (lastSeq >= 0) {
            val d = (seq - lastSeq) and 0xffff
            if (d in 2..500) audioLost += (d - 1).toLong()
        }
        lastSeq = seq
        audioPackets++

        var k = 0
        val nBytes = minOf(v.size - 5, pcm.size / 2)
        for (i in 0 until nBytes) {
            val b = v[5 + i].toInt() and 0xff
            for (shift in 0..4 step 4) {
                val code = (b shr shift) and 0x0f
                val step = STEP[index]
                var diff = step shr 3
                if ((code and 4) != 0) diff += step
                if ((code and 2) != 0) diff += step shr 1
                if ((code and 1) != 0) diff += step shr 2
                pred = if ((code and 8) != 0) pred - diff else pred + diff
                pred = pred.coerceIn(-32768, 32767)
                index = (index + IDX[code]).coerceIn(0, 88)
                pcm[k++] = pred.toShort()
            }
        }

        var peak = 0
        for (i in 0 until k) { val a = kotlin.math.abs(pcm[i].toInt()); if (a > peak) peak = a }
        audioPeak = peak

        val p = player
        if (p == null) { Bus.log("geen speler!"); return }
        if (p.playState != AudioTrack.PLAYSTATE_PLAYING) { Bus.log("speler stond stil, opnieuw starten"); p.play() }
        val now = System.currentTimeMillis()
        if (now - lastAudioTime > 200) p.write(preroll, 0, preroll.size, AudioTrack.WRITE_NON_BLOCKING)
        lastAudioTime = now
        p.write(pcm, 0, k, AudioTrack.WRITE_NON_BLOCKING)
    }

    private fun setupSession() {
        session = MediaSession(this, "Fietskar").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    val ev = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        ?: return false
                    if (ev.action != KeyEvent.ACTION_DOWN) return true
                    val name = KeyEvent.keyCodeToString(ev.keyCode)
                    when (ev.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
                        KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> toggle(name)
                        else -> Bus.log("mediaknop $name (niet gebruikt)")
                    }
                    return true
                }
            })
            setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    )
                    .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                    .build()
            )
            setMetadata(meta())
            isActive = true
        }
    }

    private fun meta(): MediaMetadata = MediaMetadata.Builder()
        .putString(MediaMetadata.METADATA_KEY_TITLE, "Fietskar")
        .putString(MediaMetadata.METADATA_KEY_ARTIST, "mic: ${modeName()}${if (kidEnabled) "" else " (knop uit)"}")
        .build()

    private fun toggle(src: String) {
        mode = if (mode == 0) 1 else 0
        Bus.log("knop $src -> ${modeName()}")
        beep(if (mode == 1) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_PROMPT)
        sendCmd(); updateNotif()
    }

    private fun beep(type: Int, ms: Int = 200) {
        try { tone?.startTone(type, ms) } catch (_: Exception) {}
    }

    // ---------- notificatie ----------

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Fietskar", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotif(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, FietskarService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Fietskar actief")
            .setContentText("mic: ${modeName()} · BLE: $bleState · kinderknop ${if (kidEnabled) "aan" else "uit"}")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session?.sessionToken))
            .setOngoing(true)
            .build()
    }

    private fun updateNotif() {
        if (!running) return
        session?.setMetadata(meta())
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif())
        Bus.update()
    }

    // ---------- BLE ----------

    private val scanner get() =
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner

    private fun startScan() {
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            Bus.log("Bluetooth staat uit, opnieuw over 5 s")
            handler.postDelayed({ if (running && !stopping) startScan() }, 5000)
            return
        }
        bleState = "zoeken..."; updateNotif()
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SVC)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanning = true
        adapter.bluetoothLeScanner.startScan(listOf(filter), settings, scanCb)
        Bus.log("zoeken naar kar...")
    }

    private fun stopScan() {
        if (scanning) { scanning = false; try { scanner?.stopScan(scanCb) } catch (_: Exception) {} }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            stopScan()
            device = result.device
            Bus.log("kar gevonden (${result.device.address}, ${result.rssi} dBm)")
            gatt = result.device.connectGatt(this@FietskarService, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            Bus.log("scan mislukt ($errorCode), opnieuw over 5 s")
            handler.postDelayed({ if (running && !stopping) startScan() }, 5000)
        }
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                bleState = "verbonden"
                Bus.log("BLE verbonden")
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                g.requestMtu(247)   // daarna discoverServices in onMtuChanged
                updateNotif()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                cmdChar = null
                g.close()
                if (gatt == g) gatt = null
                if (stopping || !running) return
                reconnects++
                bleState = "los"
                Bus.log("BLE verbroken (status $status), opnieuw verbinden")
                beep(ToneGenerator.TONE_PROP_NACK, 400)
                updateNotif()
                val d = device ?: return
                // autoConnect = true: Android verbindt zodra de kar weer in bereik is
                handler.postDelayed({
                    if (running && !stopping) {
                        gatt = d.connectGatt(this@FietskarService, true, this, BluetoothDevice.TRANSPORT_LE)
                    }
                }, 1000)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            mtu = newMtu
            Bus.log("MTU $newMtu")
            if (newMtu < 168) Bus.log("MTU te klein voor geluid!")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val s = g.getService(SVC)
            if (s == null) { Bus.log("service niet gevonden"); return }
            cmdChar = s.getCharacteristic(CMD)
            pendingNotify.clear()
            s.getCharacteristic(HB)?.let { pendingNotify.addLast(it) }
            s.getCharacteristic(EVT)?.let { pendingNotify.addLast(it) }
            s.getCharacteristic(AUD)?.let { pendingNotify.addLast(it) } ?: Bus.log("geen audio-kanaal (oude sketch?)")
            enableNext(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            enableNext(g)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            when (c.uuid) {
                AUD -> onAudio(value)
                HB -> onHeartbeat(value)
                EVT -> when (value.firstOrNull()?.toInt()) {
                    1 -> {
                        Bus.log("KINDERKNOP ingedrukt")
                        beep(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 500)
                    }
                    2 -> Bus.log("kinderknop: mic weer dicht")
                }
            }
        }
    }

    /** Notificaties één voor één aanzetten (GATT kan maar één operatie tegelijk). */
    private fun enableNext(g: BluetoothGatt) {
        val c = pendingNotify.removeFirstOrNull()
        if (c == null) {
            lastHb = -1
            lastSeq = -1
            Bus.log("notificaties aan")
            sendCmd()
            return
        }
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCCD)
        if (d == null) { enableNext(g); return }
        g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
    }

    private fun onHeartbeat(v: ByteArray) {
        if (v.size < 4) return
        val n = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        val now = System.currentTimeMillis()
        if (lastHb >= 0) {
            if (n > lastHb + 1) missed += n - lastHb - 1
            val gap = now - lastHbTime
            if (gap > maxGap) maxGap = gap
            if (gap > 3000) Bus.log("gat van ${"%.1f".format(gap / 1000.0)} s")
        }
        lastHb = n
        lastHbTime = now
        Bus.update()
    }

    private fun sendCmd() {
        val g = gatt
        val c = cmdChar
        if (g == null || c == null) { Bus.log("cmd niet verstuurd (geen BLE)"); return }
        val res = g.writeCharacteristic(
            c, byteArrayOf(mode.toByte(), if (kidEnabled) 1 else 0),
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        )
        if (res == BluetoothGatt.GATT_SUCCESS || res == 0) {
            Bus.log("cmd -> modus ${modeName()}, kinderknop ${if (kidEnabled) "aan" else "uit"}")
        } else {
            Bus.log("cmd fout ($res)")
        }
    }
}
