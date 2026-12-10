package com.cyberdeck.bridge

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Поиск ESP32-CAM и дисплея в локальной сети (точка доступа телефона). Только чтение, ничего не меняет в устройствах. */
object Discovery {
    class CamStatus(val photo: Long, val uptime: Long, val rssi: Int)

    private val RE_PHOTO = Regex("\"photo\":(\\d+)")
    private val RE_UP = Regex("\"uptime\":(\\d+)")
    private val RE_RSSI = Regex("\"rssi\":(-?\\d+)")

    /** Камера: GET /status (порт 80) — маленький JSON, на стрим и качество фото не влияет. */
    fun camStatus(ip: String, connectMs: Int = 900, readMs: Int = 1800): CamStatus? {
        val r = Net.get("http://$ip/status", connectMs, readMs, 4096) ?: return null
        return parseCam(r)
    }

    private fun parseCam(r: Net.Resp): CamStatus? {
        if (r.code != 200) return null
        val t = r.text()
        if (!t.contains("\"framesize\"") || !t.contains("\"photo\"")) return null
        val photo = RE_PHOTO.find(t)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val up = RE_UP.find(t)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val rssi = RE_RSSI.find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return CamStatus(photo, up, rssi)
    }

    /** Дисплей: GET /api/state (есть только в CyberdeckOS). Ответ «wrong PIN» тоже означает, что это он. */
    fun isDisplay(ip: String, connectMs: Int = 900, readMs: Int = 1800): Boolean {
        val pin = java.net.URLEncoder.encode(Cfg.pin, "UTF-8")
        val r = Net.get("http://$ip/api/state?pin=$pin", connectMs, readMs, 2048) ?: return false
        val t = r.text()
        return (r.code == 200 && t.contains("\"ok\":true") && t.contains("\"notes\"")) ||
            (r.code == 401 && t.contains("wrong PIN"))
    }

    private class Sub(val prefix: String, val own: Int, val name: String)

    private fun subnets(): List<Sub> {
        val out = ArrayList<Sub>()
        try {
            val en = NetworkInterface.getNetworkInterfaces() ?: return out
            for (ni in en) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("v4-") || n.startsWith("dummy") ||
                    n.startsWith("tun") || n.startsWith("p2p") || n.startsWith("lo")) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && a.isSiteLocalAddress) {
                        val b = a.address
                        val prefix = "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}"
                        if (out.none { it.prefix == prefix }) out.add(Sub(prefix, b[3].toInt() and 255, ni.name))
                    }
                }
            }
        } catch (_: Exception) {}
        // сначала интерфейсы точки доступа
        return out.sortedBy { s ->
            val n = s.name.lowercase()
            if (n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") || n == "wlan1") 0 else 1
        }
    }

    /**
     * Сканирует подсети телефона. Один запрос на адрес, 40 потоков, на каждый хост по одному коротком подключению.
     * Возвращает пару (камера, дисплей); что не нашлось — null.
     */
    fun scan(needCam: Boolean, needDisp: Boolean, aborted: () -> Boolean): Pair<String?, String?> {
        val cam = AtomicReference<String?>(null)
        val disp = AtomicReference<String?>(null)
        val subs = subnets()
        if (subs.isEmpty()) { AppLog.i("поиск: нет подходящей сети (включите точку доступа)"); return Pair(null, null) }
        for (s in subs) {
            AppLog.i("поиск в ${s.prefix}.0/24 (${s.name})")
            val pool = Executors.newFixedThreadPool(40) { r -> Thread(r, "scan").apply { isDaemon = true } }
            val latch = CountDownLatch(254)
            val doneCnt = AtomicInteger(0)
            for (h in 1..254) {
                if (h == s.own) { latch.countDown(); continue }
                val ip = "${s.prefix}.$h"
                pool.execute {
                    try {
                        val satisfied = (!needCam || cam.get() != null) && (!needDisp || disp.get() != null)
                        if (aborted() || satisfied) return@execute
                        val r = Net.get("http://$ip/status", 500, 1200, 4096) ?: return@execute
                        val cs = parseCam(r)
                        if (cs != null) { if (needCam) cam.compareAndSet(null, ip); return@execute }
                        // у дисплея /status нет: WebServer отвечает 404 «not found»
                        if (needDisp && r.code == 404 && isDisplay(ip, 700, 1500)) disp.compareAndSet(null, ip)
                    } catch (_: Throwable) {
                    } finally {
                        doneCnt.incrementAndGet(); latch.countDown()
                    }
                }
            }
            try { latch.await(14, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
            pool.shutdownNow()
            if ((!needCam || cam.get() != null) && (!needDisp || disp.get() != null)) break
            if (aborted()) break
        }
        return Pair(cam.get(), disp.get())
    }
}
