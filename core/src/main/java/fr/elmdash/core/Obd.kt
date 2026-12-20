package fr.elmdash.core

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

@SuppressLint("MissingPermission")
fun bondedDevices(ctx: Context): List<BluetoothDevice> =
    runCatching { ctx.getSystemService(BluetoothManager::class.java).adapter?.bondedDevices?.toList() }.getOrNull() ?: emptyList()

fun deviceLabel(d: BluetoothDevice): String = (runCatching { d.name }.getOrNull() ?: "?") + " (" + d.address + ")"

@SuppressLint("MissingPermission")
fun findBonded(ctx: Context, mac: String): BluetoothDevice? = bondedDevices(ctx).firstOrNull { it.address == mac }

/**
 * Appareils à essayer, dans l'ordre. Boîtier choisi dans les réglages : lui seul.
 * Détection automatique : le dernier qui a marché, puis les noms connus (OBD, ELM, V-LINK…), puis les appareils « non catégorisés »
 * (cas des ELM327 de base), puis tous les autres sauf casques, téléphones et ordinateurs.
 */
@SuppressLint("MissingPermission")
fun candidateDevices(ctx: Context, mac: String, lastGood: String): List<BluetoothDevice> {
    val l = bondedDevices(ctx)
    if (mac.isNotEmpty()) return l.filter { it.address == mac }
    val hints = listOf("OBD", "ELM", "V-LINK", "VLINK", "VGATE", "VEEPEAK", "KONNWEI", "ICAR", "CAN", "SCAN", "DIAG")
    fun name(d: BluetoothDevice) = (runCatching { d.name }.getOrNull() ?: "").uppercase()
    fun major(d: BluetoothDevice) = runCatching { d.bluetoothClass?.majorDeviceClass }.getOrNull()
    val skip = setOf(android.bluetooth.BluetoothClass.Device.Major.AUDIO_VIDEO, android.bluetooth.BluetoothClass.Device.Major.PHONE,
        android.bluetooth.BluetoothClass.Device.Major.COMPUTER, android.bluetooth.BluetoothClass.Device.Major.PERIPHERAL, android.bluetooth.BluetoothClass.Device.Major.WEARABLE)
    val first = l.filter { it.address == lastGood }
    val named = l.filter { d -> hints.any { name(d).contains(it) } && d !in first }
    val unc = l.filter { major(it) == android.bluetooth.BluetoothClass.Device.Major.UNCATEGORIZED && it !in first && it !in named }
    val rest = l.filter { it !in first && it !in named && it !in unc && (major(it) ?: -1) !in skip }
    return (first + named + unc + rest).take(6)
}

/**
 * Liaison ELM327 (Bluetooth classique SPP).
 *  CLASSIC  : ISO 9141-2 d'abord (Ford Probe 1997), puis détection auto, J1850, KWP, puis CAN.
 *  STANDARD : détection automatique OBD-II puis CAN ISO 15765-4.
 *  FORSCAN  : CAN 11 bits, adressage physique des ECU (ATSH7E0), requêtes Mode 22.
 */
class ObdLink {
    private var sock: BluetoothSocket? = null
    private var inp: InputStream? = null
    private var out: OutputStream? = null
    private var header: String? = null
    var emu: ElmEmulator? = null      // non nul = mode simulation
    var info = ""
    var proto = ""
    private var isCan = false
    private var can11 = false
    private var forscan = false
    private val spp = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    var lastError = ""

    /** Trois méthodes, car selon les boîtiers une seule marche : SPP sécurisé, SPP non sécurisé, puis canal RFCOMM 1 (astuce classique des ELM327 clones). */
    @SuppressLint("MissingPermission")
    fun open(d: BluetoothDevice): Boolean {
        close(); lastError = ""
        runCatching { BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() }
        val tries: List<Pair<String, () -> BluetoothSocket>> = listOf(
            "SPP" to { d.createRfcommSocketToServiceRecord(spp) },
            "SPP non sécurisé" to { d.createInsecureRfcommSocketToServiceRecord(spp) },
            "canal 1" to { d.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(d, 1) as BluetoothSocket }
        )
        for ((name, make) in tries) {
            try {
                val s = make()
                s.connect(); sock = s; inp = s.inputStream; out = s.outputStream
                Telemetry.log("${deviceLabel(d)} : connecté ($name)")
                return true
            } catch (e: SecurityException) {
                lastError = "permission Bluetooth refusée"; Telemetry.log("${deviceLabel(d)} : permission refusée"); close(); return false
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                Telemetry.log("${deviceLabel(d)} : échec $name — $lastError"); runCatching { sock?.close() }; sock = null
                try { Thread.sleep(400) } catch (ie: InterruptedException) {}
            }
        }
        return false
    }

    fun close() { runCatching { sock?.close() }; sock = null; inp = null; out = null; header = null }

    @Synchronized
    @Throws(IOException::class)
    fun send(cmd: String, timeoutMs: Long = 2000): String {
        emu?.let {
            if (Sim.state.value.adapterAbsent) throw IOException("simulation : boîtier absent")
            Thread.sleep(12)
            return it.respond(cmd)
        }
        val i = inp ?: throw IOException("fermé"); val o = out ?: throw IOException("fermé")
        while (i.available() > 0) i.read()
        o.write((cmd + "\r").toByteArray()); o.flush()
        val sb = StringBuilder(); val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (i.available() > 0) { val c = i.read(); if (c == '>'.code) break; sb.append(c.toChar()) } else Thread.sleep(2)
        }
        return sb.toString()
    }

    /** Aplatit une réponse : retire espaces, "SEARCHING...", ligne de longueur et préfixes "0:" "1:" des trames ISO-TP multiples. */
    fun clean(raw: String): String {
        val lines = raw.uppercase().lines().map { it.trim().replace(" ", "") }.filter { it.isNotEmpty() && !it.startsWith("SEARCHING") }
        return lines.filterIndexed { i, l -> !(lines.size > 1 && i == 0 && Regex("[0-9A-F]{3}").matches(l)) }
            .joinToString("") { it.replace(Regex("^[0-9A-F]:"), "") }
    }

    /** Envoie une commande et la journalise (commande → réponse brute) dans Réglages › Boîtier › Journal. */
    private fun tx(cmd: String, timeoutMs: Long = 2000): String {
        val r = send(cmd, timeoutMs)
        if (emu == null) Telemetry.log("› $cmd → " + r.replace("\r", " ").replace("\n", " ").trim().replace(Regex("\\s+"), " ").take(90).ifEmpty { "(rien)" })
        return r
    }

    fun init(mode: ProtoMode): Boolean {
        forscan = mode == ProtoMode.FORSCAN
        if (emu == null) Telemetry.log("— initialisation du boîtier (mode ${mode.name}) —")
        var v = tx("ATZ", 3500)
        if (!v.uppercase().contains("ELM")) { Thread.sleep(800); v = tx("ATZ", 3500) }
        if (emu == null && !v.uppercase().contains("ELM")) Telemetry.log("⚠ pas de réponse « ELM327 » à ATZ : ce n'est peut-être pas le bon appareil Bluetooth")
        val ver = Regex("ELM327[^\\r\\n]*", RegexOption.IGNORE_CASE).find(v)?.value ?: ""
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATCAF1")) tx(c)
        header = null
        val order = when (mode) {
            ProtoMode.CLASSIC -> listOf("3", "4", "5", "0", "1", "2", "6", "7", "8", "9")
            ProtoMode.ISO -> listOf("3", "5", "4")
            ProtoMode.STANDARD -> listOf("0", "6", "7", "8", "9", "5", "4", "3", "1", "2")
            ProtoMode.FORSCAN -> listOf("6", "8", "7", "9", "0")
        }
        var ok = false
        for (p in order) {
            val kline = p in listOf("3", "4", "5")
            tx("ATSP$p")
            if (kline) tx("ATSTFF")          // délai de réponse maximal pendant l'initialisation : certains vieux calculateurs sont lents
            val wait = when (p) { "6", "7", "8", "9" -> 5000L; "0" -> 30000L; "3", "4", "5" -> 20000L; else -> 7000L }
            var r = tx("0100", wait)
            var tries = 1
            // « BUS INIT: OK » = le calculateur a répondu à l'initialisation : le protocole est bon, on redemande la liste des PID
            while (!clean(r).contains("4100") && clean(r).contains("BUSINIT:OK") && tries < 3) { Thread.sleep(700); r = tx("0100", 6000); tries++ }
            if (clean(r).contains("4100")) { proto = p; ok = true; if (kline) tx("ATST64"); break }
            // un calculateur K-line qui vient d'échouer à l'initialisation a besoin de quelques secondes avant d'en accepter une nouvelle
            if (kline) Thread.sleep(5000)
        }
        if (ok) {
            val dp = send("ATDP").trim().replace("\r", " ").replace("\n", " ")
            isCan = proto in listOf("6", "7", "8", "9") || Regex("CAN|15765", RegexOption.IGNORE_CASE).containsMatchIn(dp)
            can11 = proto in listOf("6", "8") || Regex("11", RegexOption.IGNORE_CASE).containsMatchIn(dp) && isCan
            info = listOf(ver, dp).filter { it.isNotEmpty() }.joinToString(" · ")
        }
        return ok
    }

    private fun applyHeader(p: PidDef) {
        if (!can11) return
        val want = if (p.header.isNotEmpty() && (forscan || !p.cmd.startsWith("01"))) p.header else "7DF"
        if (want != header) { send("ATSH$want"); header = want }
    }

    fun read(p: PidDef): Double? {
        if (p.cmd == "ATRV") return Regex("([0-9]+\\.?[0-9]*)V").find(send("ATRV").uppercase())?.groupValues?.get(1)?.toDoubleOrNull()
        applyHeader(p)
        val r = clean(send(p.cmd))
        if (listOf("NODATA", "ERROR", "UNABLE", "?", "STOPPED").any { r.contains(it) }) return null
        val prefix = "%02X".format(p.cmd.substring(0, 2).toInt(16) + 0x40) + p.cmd.substring(2)
        val idx = r.indexOf(prefix); if (idx < 0) return null
        val hex = r.substring(idx + prefix.length)
        if (hex.length < p.bytes * 2) return null
        var raw = hex.substring(0, p.bytes * 2).toLongOrNull(16) ?: return null
        if (p.signed && raw >= (1L shl (p.bytes * 8 - 1))) raw -= 1L shl (p.bytes * 8)
        return raw * p.scale + p.offset
    }

    /** PID Mode 01 déclarés par le calculateur (masques 0100, 0120, 0140…). */
    fun supportedPids(): Set<Int> {
        if (can11) { send("ATSH" + (if (forscan) "7E0" else "7DF")); header = if (forscan) "7E0" else "7DF" }
        val out = HashSet<Int>(); var base = 0
        while (base <= 0xC0) {
            val pre = "41%02X".format(base)
            val r = clean(send("01%02X".format(base), 4000))
            val i = r.indexOf(pre)
            if (i < 0 || r.length < i + pre.length + 8) break
            val mask = r.substring(i + pre.length, i + pre.length + 8).toLongOrNull(16) ?: break
            for (b in 0 until 32) if (mask and (1L shl (31 - b)) != 0L) out.add(base + b + 1)
            if (mask and 1L == 0L) break
            base += 0x20
        }
        return out
    }

    /** Témoin moteur (MIL) et nombre de codes : PID 0101. */
    fun milStatus(): Pair<Boolean, Int>? {
        if (can11 && header != "7DF" && !forscan) { send("ATSH7DF"); header = "7DF" }
        val r = clean(send("0101", 4000))
        val i = r.indexOf("4101"); if (i < 0 || r.length < i + 6) return null
        val a = r.substring(i + 4, i + 6).toIntOrNull(16) ?: return null
        return Pair((a and 0x80) != 0, a and 0x7F)
    }

    fun readDtcs(): List<String> {
        val raw = send("03", 6000).uppercase()
        if (raw.replace(" ", "").contains("NODATA")) return emptyList()
        val hex = StringBuilder()
        if (isCan) {
            val j = clean(raw); val i = j.indexOf("43")
            if (i >= 0 && j.length >= i + 4) hex.append(j.substring(i + 4))     // saute "43" + nombre de codes
        } else {
            raw.lines().map { it.replace(" ", "").trim() }.filter { it.startsWith("43") }.forEach { hex.append(it.substring(2)) }
        }
        return Dtc.decode(hex.toString())
    }

    fun clearDtcs(): Boolean = clean(send("04", 6000)).contains("44")
}
