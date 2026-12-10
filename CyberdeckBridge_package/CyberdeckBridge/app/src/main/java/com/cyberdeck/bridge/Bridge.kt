package com.cyberdeck.bridge

import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Главный цикл моста:
 *  найти камеру и дисплей -> следить за счётчиком фото камеры (GET /status раз в ~2 с) ->
 *  новое фото: скачать (GET /photo) -> отправить в Gemini -> ответ на дисплей (POST /api/ai).
 * Устройства только читаются; камере и дисплею не отправляется ничего лишнего.
 */
object Bridge {
    enum class Phase(val ru: String) {
        OFF("Выключен"),
        SEARCHING("Ищу камеру и дисплей"),
        IDLE("Жду новое фото с камеры"),
        DOWNLOAD("Скачиваю фото"),
        GEMINI("Работаю с Gemini"),
        DELIVER("Отправляю ответ на дисплей"),
        DONE("Готово"),
        ERROR("Ошибка")
    }

    @Volatile var phase = Phase.OFF; private set
    @Volatile var detail = ""; private set
    @Volatile var phaseSince = System.currentTimeMillis(); private set
    @Volatile var camIp: String? = null; private set
    @Volatile var dispIp: String? = null; private set
    @Volatile var camPhoto = -1L; private set
    @Volatile var camRssi = 0; private set
    @Volatile var lastAnswer = ""; private set
    @Volatile var lastThumb: Bitmap? = null; private set
    @Volatile var lastPhotoId = 0L; private set
    @Volatile var lastError = ""; private set

    private const val POLL_MS = 2000L

    @Volatile private var running = false
    @Volatile private var forceScan = false
    @Volatile private var retryReq = 0            // 1 = повторить последнее фото, 2 = заново отправить ответ на дисплей
    private var thread: Thread? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var lastJpeg: ByteArray? = null
    private var lastPreset = 0

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners.addIfAbsent(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun changed() { for (l in listeners) { try { l() } catch (_: Throwable) {} } }

    private fun now() = System.currentTimeMillis()

    private fun setPhase(p: Phase, d: String = "") {
        phase = p; detail = d; phaseSince = now()
        if (p == Phase.ERROR) lastError = d
        changed()
    }

    val isRunning: Boolean get() = running

    @Synchronized
    fun start(ctx: Context) {
        if (running && thread?.isAlive == true) return
        running = true
        try {
            val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cyberdeck:bridge").apply { setReferenceCounted(false); acquire() }
        } catch (_: Throwable) {}
        thread = Thread({ loop() }, "bridge").apply { isDaemon = true; start() }
        AppLog.i("мост запущен")
    }

    @Synchronized
    fun stop() {
        running = false
        GeminiDriver.cancel()
        thread?.interrupt()
        thread = null
        try { cpuLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        cpuLock = null
        camIp = null; dispIp = null
        setPhase(Phase.OFF)
        AppLog.i("мост остановлен")
    }

    fun rescan() { forceScan = true }
    fun retryPhoto() { retryReq = 1 }
    fun resendAnswer() { retryReq = 2 }

    private fun sleepMs(ms: Long): Boolean =
        try { Thread.sleep(ms); true } catch (_: InterruptedException) { false }

    // ---------- основной цикл ----------
    private fun loop() {
        var baseline = -1L
        var lastUptime = -1L
        var camFails = 0
        var nextScanAt = 0L
        var scanDelay = 3000L
        setPhase(Phase.SEARCHING)
        while (running) {
            try {
                if (forceScan) { camIp = null; dispIp = null; forceScan = false; nextScanAt = 0L }

                if (camIp == null || dispIp == null) {
                    if (now() >= nextScanAt) {
                        findDevices()
                        scanDelay = if (camIp != null && dispIp != null) 3000L else minOf(scanDelay * 2, 30_000L)
                        nextScanAt = now() + scanDelay
                    }
                }
                val cam = camIp
                if (cam == null) {
                    if (phase != Phase.SEARCHING) setPhase(Phase.SEARCHING, "камера не найдена")
                    else if (detail != "камера не найдена") { detail = "камера не найдена"; changed() }
                    if (!sleepMs(1500)) break
                    continue
                }

                val st = Discovery.camStatus(cam)
                if (st == null) {
                    if (++camFails >= 3) { camFails = 0; camIp = null; AppLog.i("камера перестала отвечать"); setPhase(Phase.SEARCHING, "камера пропала") }
                    if (!sleepMs(1500)) break
                    continue
                }
                camFails = 0
                camPhoto = st.photo; camRssi = st.rssi
                if (lastUptime >= 0 && st.uptime + 3 < lastUptime) { baseline = 0; AppLog.i("камера перезагрузилась") }
                lastUptime = st.uptime
                if (baseline < 0) { baseline = st.photo; AppLog.i("камера найдена, сейчас фото №${st.photo}") }

                if (phase == Phase.SEARCHING || ((phase == Phase.DONE || phase == Phase.ERROR) && now() - phaseSince > 10_000)) {
                    setPhase(Phase.IDLE)
                }

                val req = retryReq
                if (req != 0) {
                    retryReq = 0
                    if (req == 1) {
                        val j = lastJpeg
                        if (j != null) runPipeline(lastPhotoId, j)
                        else if (camPhoto > 0) processPhoto(cam, camPhoto)      // ещё не обрабатывали — берём последнее фото камеры
                        else setPhase(Phase.ERROR, "в камере ещё нет фото — сначала снимите")
                    } else if (lastAnswer.isNotEmpty()) {
                        deliver(lastAnswer, lastPreset)
                    }
                } else if (st.photo != baseline) {
                    val id = st.photo
                    baseline = id
                    if (id > 0 && Cfg.autoSend) {
                        AppLog.i("новое фото №$id")
                        processPhoto(cam, id)
                    } else if (id > 0) {
                        AppLog.i("новое фото №$id (автоотправка выключена)")
                    }
                }
            } catch (e: InterruptedException) {
                break
            } catch (t: Throwable) {
                AppLog.i("сбой цикла: $t")
                if (!sleepMs(2000)) break
            }
            if (!sleepMs(POLL_MS)) break
        }
    }

    private fun findDevices() {
        var cam: String? = null
        var disp: String? = null
        val mc = Cfg.camManual
        val md = Cfg.dispManual
        if (mc.isNotEmpty()) { if (Discovery.camStatus(mc) != null) cam = mc else AppLog.i("камера $mc (вручную) не отвечает") }
        if (md.isNotEmpty()) { if (Discovery.isDisplay(md)) disp = md else AppLog.i("дисплей $md (вручную) не отвечает") }
        if (cam == null && mc.isEmpty()) {
            val l = Cfg.camLast
            if (l.isNotEmpty() && Discovery.camStatus(l) != null) cam = l
        }
        if (disp == null && md.isEmpty()) {
            val l = Cfg.dispLast
            if (l.isNotEmpty() && Discovery.isDisplay(l)) disp = l
        }
        val needCam = cam == null && mc.isEmpty()
        val needDisp = disp == null && md.isEmpty()
        if (needCam || needDisp) {
            val (c, d) = Discovery.scan(needCam, needDisp) { !running }
            if (c != null) cam = c
            if (d != null) disp = d
        }
        if (cam != null && cam != camIp) AppLog.i("камера: $cam")
        if (disp != null && disp != dispIp) AppLog.i("дисплей: $disp")
        camIp = cam; dispIp = disp
        if (cam != null) Cfg.camLast = cam
        if (disp != null) Cfg.dispLast = disp
        changed()
    }

    // ---------- обработка одного фото ----------
    private fun downloadPhoto(cam: String, id: Long): ByteArray? {
        for (attempt in 1..3) {
            val r = Net.get("http://$cam/photo?id=$id", 2500, 10_000, 12 * 1024 * 1024)
            if (r != null) {
                if (r.code == 404) { AppLog.i("фото №$id уже заменено новым"); return null }
                if (r.code == 200 && PhotoPrep.isJpeg(r.body)) return r.body
            }
            AppLog.i("скачивание фото: попытка $attempt не удалась")
            if (!sleepMs(800)) return null
        }
        return null
    }

    private fun processPhoto(cam: String, id: Long) {
        setPhase(Phase.DOWNLOAD, "фото №$id")
        val jpeg = downloadPhoto(cam, id)
        if (jpeg == null) {
            fail("не удалось скачать фото №$id", "NO PHOTO")
            return
        }
        AppLog.i("фото №$id скачано: ${jpeg.size / 1024} КБ")
        lastJpeg = jpeg
        lastPhotoId = id
        runPipeline(id, jpeg)
    }

    private fun fail(ru: String, code: String) {
        AppLog.i("ошибка: $ru")
        setPhase(Phase.ERROR, ru)
        ensureDisp()?.let { DisplayApi.error(it, code) }
    }

    private fun ensureDisp(): String? {
        dispIp?.let { return it }
        findDevices()
        return dispIp
    }

    private fun runPipeline(id: Long, jpeg: ByteArray) {
        val ctx = BridgeApp.ctx
        val prep = try { PhotoPrep.prepare(ctx, jpeg, id) } catch (e: Throwable) {
            fail("фото не подготовлено: ${e.message}", "BAD PHOTO"); return
        }
        lastThumb = prep.thumb
        AppLog.i("фото для Gemini: ${prep.width}x${prep.height}, ${prep.bytes / 1024} КБ")

        val disp = ensureDisp()
        var preset = Cfg.preset
        if (disp != null) {
            val info = DisplayApi.info(disp)
            if (info != null && info.app == 41) preset = info.preset     // 41 = приложение AI на дисплее
            DisplayApi.stage(disp, 5)
        }
        lastPreset = preset
        val prompt = Prompts.build(preset, Cfg.custom)
        setPhase(Phase.GEMINI, "режим ${Prompts.NAMES[preset]}")
        disp?.let { DisplayApi.stage(it, 6) }

        val res = GeminiDriver.ask(ctx, prep.file, prompt) {
            setPhase(Phase.GEMINI, "Gemini думает…")
            dispIp?.let { DisplayApi.stage(it, 7) }
        }
        if (!running) return
        val text = res.text
        if (text == null) { fail(res.ru, res.code); return }

        val answer = AnswerCleaner.clean(text)
        if (answer.isEmpty()) { fail("пустой ответ Gemini", "EMPTY ANSWER"); return }
        lastAnswer = answer
        AppLog.i("ответ Gemini: ${answer.length} символов")
        deliver(answer, preset)
    }

    private fun deliver(answer: String, preset: Int) {
        setPhase(Phase.DELIVER)
        val disp = ensureDisp()
        if (disp == null) { setPhase(Phase.ERROR, "дисплей не найден — ответ сохранён в приложении"); return }
        val err = DisplayApi.answer(disp, answer, preset)
        if (err == null) {
            AppLog.i("ответ показан на дисплее")
            setPhase(Phase.DONE, "ответ на дисплее")
        } else {
            AppLog.i("дисплей не принял ответ: $err")
            setPhase(Phase.ERROR, "дисплей: $err")
        }
    }
}
