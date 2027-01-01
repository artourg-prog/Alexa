package com.tailorshop.counter

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

// Voice Finish (Art): "Sofia, this is Andrei, done 26316 [, send the message]" is recorded EXACTLY like a QR
// scan: one Daily Report Reader `addScan` (no amount; the tablet allocates as for a scan), then the final
// answer from `scanStatus`. The client SMS is a separate, existing `pickup {choice:"now"}` request, only after
// the tailor confirmed the read-back. Contract: Alexa PR #2 6489088068 / 6489092254 / 6489109587 / 6489136930.
// - One finish = one durable event: scanId, scannedAt, worker and receipt are made once, saved before anything
//   is sent, and reused unchanged on every retry (the Reader answers the same id with the same row).
// - What the screen says is only what the Reader answered: queued is not saved; only SMS state SENT is "sent".
// finish-config.json ({"url": Reader /exec, "secret": Sofia's own key, "workers": [Approved Workers names]})
// is put in app storage over USB, never in git; until it exists, finish phrases get "coming soon".
class Finishes(
    private val dir: File,
    private val replace: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    private val poster: ((String, JSONObject) -> JSONObject)? = null, // tests: a fake Reader
    private val clock: () -> Long = System::currentTimeMillis,
    private val direct: ((Item, String) -> Unit)? = null, // the shop's own database: the scan, then Google's yes / no; never waited for
    private val reads: Direct = Direct(dir), // the new database first for a receipt and the workers list; the Reader / config when it can't say
) {
    data class Item(
        val scanId: String, val worker: String, val receipt: String, val scannedAt: String, val createdMs: Long,
        var sendSms: Boolean = false,          // the tailor confirmed "send the message"
        var scan: String = "",                 // "", ACCEPTED, UNVERIFIED, HELD, ADDED, ALREADY, REJECTED, UNKNOWN
        var reason: String = "", var appliedCents: Long = -1, var receiptId: String = "",
        var smsId: String = "", var sms: String = "", // "", REQUESTED, QUEUED, SENDING, HELD, SENT, UNSURE, FAILED, …
        var durable: Boolean = false,
        var workday: String = "",
        var reportState: String = "", // WAITING / UNCONFIRMED / RECORDED in the saved payroll report
        var reportReason: String = "", var confirmedMs: Long = 0,
        // Reusable receipt numbers (Alexa #4 6571368558, DR PR #38): the Receipts txId this event is about, resolved by a
        // read-only findReceipt BEFORE the first addScan of a new online submission (bound) and sent unchanged on every
        // retry, report check and SMS request. An event saved offline or by an older version stays unbound ("") and is
        // never given a txId later: the Reader's reuse fence decides it. replyTx = the txId the Reader answered.
        val expectedTx: String = "", val bound: Boolean = false, var replyTx: String = "",
        // Phase times (owner 11-02, 26448: measure before optimizing): Reader first accepted the scan / tablet applied it.
        // savedAt = the Reader's own "Saved at" of the confirming record, shop time; "" when not reported (never our clock).
        var sentMs: Long = 0, var appliedMs: Long = 0, var savedAt: String = "",
        // The recorded spelling when it isn't the plain number (26-490). For the screen only: [receipt] is what is compared and sent.
        var shown: String = "",
        // 111: where the ready-text request went, so a lost answer never leads to a second text. "" = not asked yet;
        // "db?" = about to ask the database (saved first, so a crash mid-call counts as "db"); "db" = the database may have it,
        // asked again there only; "reader" = the database certainly didn't save it, the Reader as before.
        var smsVia: String = "",
        var smsWhy: String = "",   // the sender's reason for the SMS state (its own field: i.reason is the scan's)
        // 113 (a test with Google disconnected): the shop database's own final yes to this scan (019, live since 12-28, as Receipts 441
        // uses it). The ready text and the screen go on from it; [scan] stays Google's own answer, and Google still gets the scan.
        var dbYes: Boolean = false,
        // 135 (118): why the shop database keeps this finish instead of putting it on the day yet: "receipt", "another receipt",
        // "shared number", "worker"; "yes" = stored there, its yes still to come (8237582952). "" = not kept. It is safe there and settles by itself, also with Sofia closed.
        var kept: String = "",
    ) {
        fun number() = shown.ifEmpty { receipt }
    }

    /** findReceipt's answer: ok = the Reader was reached; txId = the one live receipt's txId ("" when none, several or none carried). */
    data class Resolution(val ok: Boolean, val txId: String = "")

    companion object {
        val SCAN_FINAL = setOf("ADDED", "ALREADY", "REJECTED", "HELD")
        val SCAN_APPLIED = setOf("ADDED", "ALREADY")
        /** 124: the reason given to a finish the database refused for good after the final word. */
        const val NOT_IN_DATABASE = "NOT_IN_DATABASE"
        /** 128: an earlier day Google already applied, closed quietly after the final word (not shown, not waiting). */
        const val CLOSED_EARLIER_DAY = "CLOSED_EARLIER_DAY"
        /** 135: the database answered but neither took nor keeps the finish (voided receipt...): it is only here, and says why. */
        const val NOT_TAKEN = "NOT_TAKEN"
        fun isKept(i: Item) = i.kept.isNotEmpty() && (i.scan == "" || i.scan == "UNKNOWN")
        fun notTaken(i: Item) = !i.dbYes && (i.scan == "" || i.scan == "UNKNOWN") && i.reason.startsWith(NOT_TAKEN)
        private fun keptWhy(i: Item) = when (i.kept) {
            "worker" -> "waiting for the worker's name"
            "receipt" -> "waiting for the receipt"
            "yes" -> "waiting to be confirmed"
            else -> "check the receipt number"
        }
        private fun notTakenWhy(i: Item) = when (val w = i.reason.removePrefix("$NOT_TAKEN: ")) {
            "voided" -> "the receipt is voided"
            "receipt" -> "receipt not found"
            "worker" -> "worker's name not found"
            else -> w
        }
        const val KEPT_LONG_MS = 60 * 60_000L
        val SMS_FINAL = setOf("SENT", "FAILED", "NO_PHONE", "BAD_PHONE", "AMBIGUOUS", "NOT_FOUND", "UNSURE", "REJECTED", "HELD")   // HELD: final at both senders (a wait reads REQUESTED/QUEUED)
        /** How often one pass asks again about an entry (owner 12-27: 26645 stayed "Pending" while a pass worked through old
         *  entries for 4.5 min): a fresh one on every pass, the rest of its first day once a minute, older ones every 10 min. */
        const val FRESH_MS = 10 * 60_000L
        const val OLD_PER_PASS = 3
        fun askEveryMs(ageMs: Long): Long = when {
            ageMs < FRESH_MS -> 0L
            ageMs < 24 * 3600_000L -> 60_000L
            else -> 10 * 60_000L
        }
        const val GOOGLE_DOWN_MS = 60_000L
        private const val TIMEOUT_MS = 25_000 // Apps Script can take over 10 s on a cold start; every call is safe to repeat

        fun recorded(i: Item) = i.scan in SCAN_APPLIED && i.reportState == "RECORDED" && ReportConfirmation.validDay(i.workday)

        /** An explicit Reader miss in the master list, not a network error or a missing saved report. */
        fun receiptNotFound(i: Item) = i.scan == "UNVERIFIED" &&
            i.reason.startsWith("UNVERIFIED: receipt ${i.receipt} is not in 2026 RECEIPTS")

        /** The Reader's receipt-identity contract (DR 6904a4a): a fresh event is bound only by a Reader that enforces it. */
        const val IDENTITY = "tx-v1"

        /** findReceipt reply → the txId to bind. Only exactly one live receipt binds; 0 or 2+ leave the decision to the Reader.
         *  A Reader without identity "tx-v1" (older deployment) → unresolved: the event stays unbound, as in 0.56. */
        fun resolution(r: JSONObject): Resolution {
            if (!r.optBoolean("ok", false) || r.optString("identity") != IDENTITY) return Resolution(false)
            val a = r.optJSONArray("receipts") ?: return Resolution(false)
            return Resolution(true, if (a.length() == 1) a.optJSONObject(0)?.optString("txId").orEmpty().trim() else "")
        }
        fun reportPending(i: Item) = i.scan in SCAN_APPLIED && !recorded(i)

        /** ADDED proves tablet application only, not a saved payroll report. */
        fun scanText(i: Item, russian: Boolean): String {
            if(recorded(i))return if(russian)"Сохранено в отчёте для ${i.worker}" else "Saved in Daily Report for ${i.worker}"
            if(i.scan in SCAN_APPLIED)return if(russian) {
                if(i.reportState=="UNCONFIRMED")"Запись на планшете; сохранение отчёта не подтверждено" else "На планшете у ${i.worker}; сохраняется в отчёт…"
            } else {
                if(i.reportState=="UNCONFIRMED")"On the tablet; Daily Report save not confirmed" else "On ${i.worker}'s tablet report; saving…"
            }
            if (isKept(i)) return if (russian) (if (i.kept == "receipt") "Сохранено в базе, ждёт квитанцию" else "Сохранено в базе, нужно проверить") else "Kept · ${keptWhy(i)}"
            if (notTaken(i)) return if (russian) "Не в отчёте: нужно проверить" else "Not in Daily Report · ${notTakenWhy(i)}"
            return if (russian) when (i.scan) {
            "ADDED" -> "Сохранено для ${i.worker}" + (if (i.appliedCents >= 0) ", ${dollars(i.appliedCents)}" else "")
            "ALREADY" -> "Уже сохранено"
            "REJECTED" -> "Не сохранено: ${i.reason}"
            "HELD" -> "Отложено для проверки владельцем"
            "UNVERIFIED" -> "Ждёт: квитанции ещё нет в таблице"
            "ACCEPTED" -> "В очереди — ждёт планшет"
            else -> if (i.dbYes) "Сохранено для ${i.worker}" else "Отправляется…"
        } else when (i.scan) {
            "ADDED" -> "Saved for ${i.worker}" + (if (i.appliedCents >= 0) ", ${dollars(i.appliedCents)}" else "")
            "ALREADY" -> "Already saved"
            "REJECTED" -> "Not saved: ${i.reason}"
            "HELD" -> "Held for owner review"
            "UNVERIFIED" -> "Waiting: receipt not in the sheet yet"
            "ACCEPTED" -> "Queued — waiting for the tablet"
            else -> if (i.dbYes) "Saved for ${i.worker}" else "Sending…"
        }
        }

        private fun why(i: Item) = if (i.smsWhy.isEmpty()) "" else " — " + i.smsWhy
        /** 141: the sender has the request: usually about a minute and a half, at times five (26679 looked stuck). Older than this, or with a
         *  reason (after hours…), it says "waiting" again: then it isn't a matter of minutes. */
        const val SMS_SOON_MS = 15 * 60_000L
        private fun sendingNow(i: Item, nowMs: Long) = i.sms in setOf("REQUESTED", "QUEUED", "SENDING") && i.smsWhy.isEmpty() && nowMs - i.createdMs in 0 until SMS_SOON_MS
        fun smsText(i: Item, russian: Boolean, nowMs: Long = System.currentTimeMillis()): String = if (i.sendSms && sendingNow(i, nowMs)) (if (russian) "SMS отправляется, это может занять несколько минут" else "SMS: sending, can take a few minutes") else if (!i.sendSms) (if (russian) "Без SMS" else "No SMS") else if (russian) when (i.sms) {
            "SENT" -> "SMS отправлено"; "" , "REQUESTED", "QUEUED", "SENDING" -> "SMS: ждёт отправки" + why(i)
            "HELD" -> "SMS: отложено, проверить" + why(i); "UNSURE" -> "SMS: не подтверждено" + why(i)
            else -> "SMS не отправлено: ${i.sms}"
        } else when (i.sms) {
            "SENT" -> "SMS sent"; "", "REQUESTED", "QUEUED", "SENDING" -> "SMS: waiting to send" + why(i)
            "HELD" -> "SMS: held, to check" + why(i); "UNSURE" -> "SMS: not confirmed" + why(i)
            else -> "SMS not sent: ${i.sms}"
        }

        /** One line for the home Daily Report list, by what really happened (owner 11-05): being sent, or even applied on
         *  the tablet, is not success; only the Reader's confirmation says "In Daily Report", with its time, never our clock. */
        fun overviewLine(i: Item): String = when {
            recorded(i) -> "In Daily Report" + if (i.savedAt.isNotBlank()) " · ${i.savedAt}" else " · save time not reported"
            i.scan == "HELD" -> "Not in Daily Report · held for owner review"
            i.scan == "REJECTED" -> "Failed · ${scanText(i, false)}"
            receiptNotFound(i) -> "Failed · receipt not in the master list"
            i.scan in SCAN_APPLIED -> if (i.reportState == "UNCONFIRMED") "Applied on tablet · Daily Report not confirmed" else "Applied on tablet · waiting for Daily Report"
            isKept(i) -> "Kept in the shop database · ${keptWhy(i)}"
            notTaken(i) -> "Not in Daily Report · ${notTakenWhy(i)}"
            i.scan.isEmpty() && i.dbYes -> "Saved in the shop database · sending to Daily Report"
            i.scan.isEmpty() -> "Saved here · sending to Daily Report"
            else -> "Sent · waiting for the Daily Report tablet"
        } + if (i.sendSms) " · ${smsText(i, false)}" else ""

        /** Needs a person: refused, held, not in the master list, or an SMS that ended without being sent. */
        fun overviewProblem(i: Item, nowMs: Long = System.currentTimeMillis()): Boolean = notTaken(i) ||
            // 135: a kept one needs a look when its number is in doubt, or when nothing came for an hour (a mistyped number?)
            isKept(i) && (i.kept !in setOf("receipt", "worker", "yes") || nowMs - i.createdMs > KEPT_LONG_MS) || i.scan == "REJECTED" || i.scan == "HELD" || receiptNotFound(i) ||
            i.sendSms && i.sms in SMS_FINAL && i.sms != "SENT"

        fun dollars(cents: Long) = "$" + (cents / 100) + "." + (cents % 100).toString().padStart(2, '0')
    }

    private val configFile = File(dir, "finish-config.json")
    private val queueFile = File(dir, "finish-queue.json")
    private val tmpFile = File(dir, "finish-queue.tmp")
    private val items = mutableListOf<Item>()
    private val asked = HashMap<String, Long>() // scanId → last time an ordinary pass asked about it (not saved: a restart asks at once)

    /** Never sent yet = always due; otherwise by age. */
    private fun due(i: Item, now: Long): Boolean {
        if (i.scan == "" || i.scan == "UNKNOWN" || i.sendSms && i.sms == "") return true
        val last = asked[i.scanId] ?: return true
        return now - last >= askEveryMs(now - i.createdMs) || now < last
    }

    private fun textWaits(i: Item) = i.sendSms && i.sms !in SMS_FINAL
    /** 141: the database says a text's state changed: every text still waiting here is asked about on the next pass, however lately it
     *  was asked. False = none waits here, nothing to ask. */
    @Synchronized fun askTextsNow(): Boolean { val waiting = items.filter(::textWaits); waiting.forEach { asked.remove(it.scanId) }; return waiting.isNotEmpty() }

    /** Everything from the last day and everything never sent, then only a few old ones, the longest-waiting first: a round stays
     *  short however many old texts are on hold (47 on 12-27), so today's entries are never behind them. */
    private fun shortPass(all: List<Item>, now: Long): List<Item> {
        val (first, old) = all.partition { now - it.createdMs < 24 * 3600_000L || it.scan == "" || it.scan == "UNKNOWN" || it.sendSms && it.sms == "" }
        return first + old.sortedBy { asked[it.scanId] ?: 0L }.take(OLD_PER_PASS)
    }

    /** An entry saved in the last minutes is still unfinished: the background job comes back soon. */
    @Synchronized fun freshUnfinished(): Boolean = items.any {
        clock() - it.createdMs < FRESH_MS && (it.scan !in SCAN_FINAL || reportPending(it) || it.sendSms && it.sms !in SMS_FINAL)
    }
    private val reviewedFile = File(dir, "finish-reviewed.json")
    private val reviewedTmp = File(dir, "finish-reviewed.tmp")
    private val warningFile=File(dir,"finish-queue.warning")
    private val recoveryAck=File(dir,"finish-queue.recovery-ack")
    private fun latestBackup():Long=dir.listFiles().orEmpty().mapNotNull {
        it.name.removePrefix("finish-queue.unreadable-").removeSuffix(".json").toLongOrNull().takeIf { _->it.name.startsWith("finish-queue.unreadable-") }
    }.maxOrNull()?:0L
    private fun unreviewedBackup():Boolean=latestBackup()>(try { recoveryAck.readText().toLong() } catch(_:Exception) { 0L })
    private var recoveryBlocked=false
    @Volatile var saveFailed = false; private set

    init { load() }

    /** 135 (Art, supabase-only: PR #38 8236999007): after the final word the shop's database is enough. The old Google file (the Reader's
     *  address and key) is needed only while Google still decides, so a new or reset device works without it. */
    fun configured() = configFile.isFile || File(dir, "connection-setup.json").isFile || reads.on() && reads.finalHeard()

    /** The Reader's address and key. After the final word nothing is sent there, so a missing or unreadable file is no obstacle (null). */
    private fun readerConfig(): JSONObject? {
        fun read() = ConnectionSetup.section(dir, "finish") ?: JSONObject(configFile.readText())
        return if (reads.on() && reads.finalHeard()) runCatching { read() }.getOrNull() else read()
    }
    /** 120: the last database call failed less than a minute ago (QueueJob asks again only then, after the final word). */
    fun databaseDown(): Boolean = reads.on() && reads.down()
    fun warning():String?=when {
        recoveryBlocked->"Work queue unreadable and could not be backed up. Recording is blocked; original file retained."
        (warningFile.isFile || unreviewedBackup())->"Work queue recovery needs checking. The unreadable file was retained; check the tablet before dismissing."
        saveFailed->"Work queue could not be saved. Unconfirmed actions are retained for retry."
        else->null
    }
    fun acknowledgeRecovery() {
        if(!recoveryBlocked) try { recoveryAck.writeText(latestBackup().toString());warningFile.delete() } catch(_:Exception) { }
    }

    /** The Approved Workers names (exact spelling the Reader expects): the database's last whole list, else the config's. */
    fun workers(): List<String> = reads.cachedWorkers().ifEmpty { configWorkers() }

    /** Asks the database for the workers list (at most every 10 minutes). Blocking: off main. */
    fun refreshDirectory() = reads.refreshDirectory()

    /**
     * 111: the ready-text request to the database first (proposal PR #38 8178488680). The Reader only when the database certainly
     * didn't save it (no function, or a refusal before any database call for this request). Once the database may have it, it
     * stays there: the same request id is asked again, never at the Reader, so a lost answer can't lead to two texts.
     */
    private fun readyText(i: Item) {
        val via = synchronized(this) { i.smsVia }
        if (via == "reader") return
        // Asked at the Reader before 111 (a state, no route written down): it stays there, or a second sender could text it again.
        if (via == "" && i.sms.isNotEmpty()) { synchronized(this) { i.smsVia = "reader"; save() }; return }
        val fin = reads.finalHeard()   // 117: after the final word a new request never goes to the Reader; it waits for the database
        if (via == "" && (!reads.on() || reads.down())) { if (!fin) synchronized(this) { i.smsVia = "reader"; save() }; return }
        if (via == "") synchronized(this) { i.smsVia = "db?"; save() }   // written down before the call
        when (val a = reads.readyText(i.smsId, i.expectedTx.ifEmpty { i.receiptId }, i.receipt, i.worker, i.scanId)) {
            is Direct.Text.Saved -> synchronized(this) { i.smsVia = "db"; if (a.state.isNotEmpty()) i.sms = a.state; i.smsWhy = a.reason }
            Direct.Text.Lost -> synchronized(this) { i.smsVia = "db" }
            Direct.Text.NotSaved -> synchronized(this) { if (via == "") { i.smsVia = if (fin) "" else "reader" } else i.smsVia = "db" }
        }
    }

    /** 114: finishes the shop database doesn't have a final word on yet: neither its yes (019) nor Google's answer. Counted on the
     *  careful side: one not yet saved here counts too. */
    @Synchronized fun waitingSaves(): Int {
        val fin = reads.finalHeard()   // 124: after the final word, one only Google has (no database yes yet) is waiting too
        // 135 (118's contract): one the database keeps isn't waiting here: a waiting save makes the lists look at Google's copy
        return items.count { !it.dbYes && (it.scan == "" || it.scan == "UNKNOWN") && !(fin && isKept(it)) || fin && reAskable(it) }
    }

    private fun pastDayHeld(i: Item) = i.scan == "HELD" && i.reason.startsWith("PAST_DAY")

    /** 124: Google said yes, the database has no yes yet and hasn't refused it for good. */
    private fun reAskable(i: Item) = !i.dbYes && DirectScan.answer(i.scan) == "yes" && !i.reason.startsWith(NOT_IN_DATABASE) &&
        i.reason != CLOSED_EARLIER_DAY
    private fun today() = java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).toString()

    /** 114: tells the database how many saves wait here (finishes + [more], the Picked up taps), into shop.device_state. Network: off main. */
    fun reportWaiting(version: String, more: Int): Boolean = reads.deviceState(version, waitingSaves() + more, pastDayHeldCount())

    /** 109: the order lists from the database, or null (then the Sheets tabs are read). Blocking: off main. */
    fun ordersFromDatabase(): Sheets.Lists? = reads.orders()
    fun findInDatabase(last4: String): Sheets.Lists? = reads.find(last4)   // 115 (086)

    private fun configWorkers(): List<String> = try {
        workerNames((ConnectionSetup.section(dir, "finish") ?: JSONObject(configFile.readText())))
    } catch (_: Exception) { emptyList() }

    private fun workerNames(config: JSONObject): List<String> =
        config.optJSONArray("workers")?.let { names ->
            (0 until names.length()).map { names.getString(it).trim() }.filter { it.isNotEmpty() }.distinct()
        }.orEmpty()

    fun hasWorkerConfig(): Boolean = try {
        val config = (ConnectionSetup.section(dir, "finish") ?: JSONObject(configFile.readText()))
        config.optString("url").isNotBlank() && config.optString("secret").isNotBlank() &&
            workerNames(config).isNotEmpty()
    } catch (_: Exception) { false }

    @Synchronized fun installTabletConfig(config: JSONObject) {
        if (hasWorkerConfig()) return
        require(config.getString("url").matches(Regex("https://script\\.google\\.com/macros/s/[A-Za-z0-9_-]+/exec")))
        require(config.getString("secret").matches(Regex("[0-9a-f]{64}")))
        require(workerNames(config).isNotEmpty())
        android.util.AtomicFile(configFile).apply {
            val out = startWrite()
            try {
                out.write(config.toString().toByteArray(Charsets.UTF_8))
                finishWrite(out)
            } catch (e: Exception) {
                failWrite(out)
                throw e
            }
        }
    }

    @Synchronized fun all():List<Item> = items.map { it.copy() }

    @Synchronized fun get(scanId: String): Item? = items.firstOrNull { it.scanId == scanId }?.copy()

    /** Repeated speech reuses today's durable event, including its SMS request id. */
    /** A new online submission reuses today's event only when it is about the same receipt (same resolved txId). */
    @Synchronized fun addOrReuse(worker:String,receipt:String,nowMs:Long=System.currentTimeMillis(),resolved:Resolution?=null):Item? {
        val zone=java.time.ZoneId.of("America/Los_Angeles")
        val day=java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val existing=items.lastOrNull { it.worker==worker && it.receipt==Lookup.digits(receipt) &&
            java.time.Instant.ofEpochMilli(it.createdMs).atZone(zone).toLocalDate()==day && it.scan!="REJECTED" &&
            (resolved==null || !resolved.ok || it.expectedTx==resolved.txId) }
        if(existing!=null) {
            Lookup.recorded(receipt).takeIf { it.isNotEmpty() && it!=existing.shown }?.let { existing.shown=it;existing.durable=false }
            if(recorded(existing)) { existing.reportState="WAITING";existing.reportReason="";existing.durable=false }
            return if(existing.durable || save()) existing.copy() else null
        }
        return add(worker,receipt,false,nowMs,resolved?.takeIf { it.ok })
    }

    /** Creates the event and saves it before anything is sent. Null = couldn't save (nothing will be sent). */
    @Synchronized fun add(worker: String, receipt: String, sendSms: Boolean, nowMs: Long = System.currentTimeMillis(), resolved: Resolution? = null): Item? {
        val i = Item(UUID.randomUUID().toString(), worker, Lookup.digits(receipt), java.time.Instant.ofEpochMilli(nowMs).toString(), nowMs,
            sendSms = sendSms, smsId = if (sendSms) UUID.randomUUID().toString() else "",
            expectedTx = resolved?.txId.orEmpty(), bound = resolved != null, shown = Lookup.recorded(receipt))
        items += i
        return if (save()) i.copy() else null
    }

    /** "Send the message" confirmed after the job was already saved: same event, the SMS is requested now. */
    @Synchronized fun requestSms(scanId: String): Boolean {
        val i = items.firstOrNull { it.scanId == scanId } ?: return false
        if (!i.sendSms) { i.sendSms = true; i.smsId = UUID.randomUUID().toString(); i.durable=false }
        return save()
    }

    /** A receipt the Reader keeps answering UNVERIFIED for (not in 2026 RECEIPTS, e.g. a deleted test receipt) never
     *  becomes final, so its notice would stay forever. After a day, with no SMS ever requested, a person may mark it
     *  reviewed: it moves to finish-reviewed.json (kept, never deleted) and stops being re-checked. Nothing is sent to
     *  the tablet, the Reader or the customer, and no credit changes. */
    @Synchronized fun dismissable(nowMs: Long = System.currentTimeMillis()): List<Item> =
        items.filter { it.durable && it.scan == "UNVERIFIED" && it.createdMs < nowMs - 24 * 3600_000L && !it.sendSms && it.smsId.isEmpty() && it.sms.isEmpty() ||
            pastDayHeld(it) }   // 132: at any age, by a person (entered on the tablet under its day, or the owner decided)
            .map { it.copy() }

    /** 132: the finishes held for their past day (130) that no person has dealt with yet: on the home list and counted for the database. */
    @Synchronized fun pastDayHeldItems(): List<Item> = items.filter(::pastDayHeld).map { it.copy() }
    fun pastDayHeldCount(): Int = pastDayHeldItems().size

    @Synchronized fun dismiss(scanId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val i = dismissable(nowMs).firstOrNull { it.scanId == scanId } ?: return false
        val history = try { JSONArray(reviewedFile.readText()) } catch (_: Exception) { if (reviewedFile.exists()) return false else JSONArray() }
        if ((0 until history.length()).none { history.getJSONObject(it).optString("scanId") == scanId }) {
            history.put(json(i).put("reviewedAt", java.time.Instant.ofEpochMilli(nowMs).toString()))
            val ok = try {
                FileOutputStream(reviewedTmp).use { it.write(history.toString().toByteArray()); it.fd.sync() }
                replace(reviewedTmp, reviewedFile)
            } catch (_: Exception) { false }
            if (!ok) return false
        }
        val at = items.indexOfFirst { it.scanId == scanId }; val original = items.removeAt(at)
        if (save()) return true
        items.add(at, original); return false
    }

    @Synchronized fun reviewed(): JSONArray = try { JSONArray(reviewedFile.readText()) } catch (_: Exception) { JSONArray() }

    /** Sends / asks about everything not final (or only [onlyId]: the entry a screen is waiting on, checked back-to-back
     *  without waiting behind older entries). Network: off the main thread. Returns the items that changed. */
    fun sync(onlyId: String? = null, shouldYield: () -> Boolean = { false }): List<Item> {
        if (!configured()) return emptyList()
        val cfg = readerConfig()
        val url = cfg?.getString("url").orEmpty(); val secret = cfg?.getString("secret").orEmpty()
        val changed = mutableListOf<Item>()
        val todo = synchronized(this) {
            if (items.any { !it.durable }) save()
            items.filter { it.durable && (onlyId == null || it.scanId == onlyId) && (it.scan !in SCAN_FINAL || reportPending(it) || (it.sendSms && it.sms !in SMS_FINAL)) &&
                (onlyId != null || due(it, clock())) }
                .sortedByDescending { it.createdMs }
                .let { all -> if (onlyId != null) all else shortPass(all, clock()) }
        }
        for (i in todo) {
            if (shouldYield()) break
            synchronized(this) { asked[i.scanId] = clock() }
            val before = i.copy()
            try {
            if (i.scan == "" || i.scan == "UNKNOWN") {
                val scan = JSONObject().put("scanId", i.scanId).put("workerId", i.worker).put("receipt", i.receipt).put("scannedAt", i.scannedAt)
                    .also { if (i.expectedTx.isNotEmpty()) it.put("txId", i.expectedTx) }
                // 113: the database's word first (019). "final" = its yes is enough, as Google's would be; anything else = Google decides.
                val word = if (i.dbYes) "already" else reads.putScan(before)
                if (word == "final") synchronized(this) { i.dbYes = true; if (i.sentMs == 0L) i.sentMs = System.currentTimeMillis(); save() }
                // 117 (gap 4): after the final word Google gets no scan. The database's yes is the answer (as Google's ACCEPTED);
                // without it the scan waits here and is asked there again, never at Google.
                if (reads.finalHeard()) {
                    // 019 gives its final yes only for today's work date, and after the final word 054 applies the scan to that day's report:
                    // so it counts as Google's ADDED with today's shop date, and the report check below asks the database (never the Reader).
                    // 135: "already" is the same yes: the first answer was lost on the way, or 118 settled a kept finish. Until 132 it was
                    // asked for ever, counted as waiting, and its ready text never went. Its day is the scan's own, not today's.
                    // A bare "already" about one this Sofia knows is stored without a yes isn't one: it stays kept until the database says so.
                    if (i.dbYes || word == "already" && i.kept != "yes") synchronized(this) {
                        if (!ReportConfirmation.validDay(i.workday)) i.workday = workdayOf(i)
                        i.dbYes = true; i.scan = "ADDED"; i.reason = ""; i.kept = ""
                        if (i.sentMs == 0L) i.sentMs = System.currentTimeMillis()
                        save()
                    }
                    // 130 (Active Orders Mac 8213990993, Receipts Mac 8214022462): made before midnight, reached the database after it.
                    // An answer, not a wait: HELD with the day it was made, as the scan page holds it (PAST_DAY). Shown as "held for owner
                    // review", not counted as waiting, never asked again, no ready text by itself.
                    else if (word == "no:not today") synchronized(this) {
                        val day = workdayOf(i)
                        i.scan = "HELD"; i.kept = ""; i.workday = day; if (i.sentMs == 0L) i.sentMs = System.currentTimeMillis()
                        i.reason = "PAST_DAY: made on $day, reached the shop database after midnight — held for the owner's review"
                        if (i.sendSms && i.sms.isEmpty()) { i.sms = "HELD"; i.smsWhy = "the finish is held: no text by itself" }
                        save()
                        com.tailoring24.diagnostics.OperationTrace.detail("sofia_finish_past_day", i.scanId, "held")
                    }
                    else {
                        // 135 (118): kept there = safe, shown so, asked again only when something happens (a push, opening, a save).
                        // Any other "no" (a voided receipt...) is only here: shown with its reason and still counted as waiting.
                        // Stored without a yes: the database has it, so it isn't counted (a counted one keeps the database from saying yes).
                        if (word == "saved") synchronized(this) { i.kept = "yes"; i.reason = ""; if (i.sentMs == 0L) i.sentMs = System.currentTimeMillis() }
                        else if (word.startsWith("kept:")) synchronized(this) { i.kept = word.removePrefix("kept:"); i.reason = ""; if (i.sentMs == 0L) i.sentMs = System.currentTimeMillis() }
                        else if (word.startsWith("no:")) synchronized(this) { i.kept = ""; i.reason = "$NOT_TAKEN: ${word.removePrefix("no:")}" }
                        continue
                    }
                } else {
                if (word.isEmpty() || word.startsWith("no:")) runCatching { direct?.invoke(before, "") }   // not saved there yet: the shadow copy, as before
                // Google still gets every scan. When it can't be reached, a scan the database said yes to goes on (ready text, screen).
                val r = try { post(url, JSONObject().put("secret", secret).put("mode", "addScan").put("scan", scan)) }
                    catch (e: Exception) { if (!i.dbYes) throw e; null }
                if (r != null) {
                    if (!r.optBoolean("ok", false)) { if (!r.optBoolean("retry", false)) synchronized(this) { i.reason = r.optString("error") }; continue }
                    synchronized(this) { if (i.sentMs == 0L) i.sentMs = System.currentTimeMillis(); applyScan(i, r) }
                    DirectScan.answer(i.scan).takeIf { it.isNotEmpty() }?.let { a -> runCatching { direct?.invoke(before, a) } }
                }
                }
            } else if (reads.finalHeard()) {
                // 117: no scanStatus at Google after the final word.
                // 124 (PR #38 8211924395 / 8211930629): Google answered before the final word, but the database's copy was lost (it was
                // away at that moment and the shadow copy has no retry). Asked there once more with the same scanId, Google's answer
                // passed on. Its yes ("final", or it already has this scan) ends it here: applied, so the report check below runs.
                // Only one Google said yes to is asked, always with that yes (8212450657: "already" then means confirmed). The
                // database takes a scan only on its own day: an older one isn't asked. Any lasting "no" stops the asking: shown
                // once to check on the tablet, not counted as waiting (step 3's "everything at 0" stays reachable).
                if (reAskable(i)) {
                    val day = workdayOf(i)
                    // 128 (Receipts Cloud 8212927463): an earlier day Google already applied (ADDED / ALREADY) went into the database
                    // with Google's own day by the copy: closed quietly, logged once, not shown, not waiting. Not a problem to check.
                    val word = if (day != today() && i.scan in SCAN_APPLIED) "quiet" else if (day != today()) "no:not today" else reads.reAsk(before)
                    if (word == "quiet") synchronized(this) {
                        i.reason = CLOSED_EARLIER_DAY; save()
                        com.tailoring24.diagnostics.OperationTrace.detail("sofia_finish_earlier_day", i.scanId, "closed_quietly")
                    }
                    else if (word == "yes") synchronized(this) {
                        i.dbYes = true
                        if (i.scan !in SCAN_APPLIED) { i.scan = "ADDED"; i.reason = "" }
                        if (!ReportConfirmation.validDay(i.workday)) i.workday = day
                        save()
                    } else if (word.startsWith("no:")) synchronized(this) {
                        i.reason = "$NOT_IN_DATABASE (${word.removePrefix("no:")}): the shop database didn't take it — check on the tablet"
                        save()
                    }
                }
            } else if (i.scan !in SCAN_FINAL || reportPending(i) && !ReportConfirmation.validDay(i.workday)) {
                val r = post(url, JSONObject().put("secret", secret).put("mode", "scanStatus").put("scanId", i.scanId))
                if (r.optBoolean("ok", true)) synchronized(this) { applyScan(i, r) }
            }
            if (shouldYield()) continue
            // The SMS is requested once the scan row exists and isn't refused or held (coordinator 6489109587).
            val smsRequest=synchronized(this) {
                if (i.durable && i.sendSms && i.sms !in SMS_FINAL && (i.scan in setOf("ACCEPTED", "UNVERIFIED", "ADDED", "ALREADY") || i.dbYes && i.scan in setOf("", "UNKNOWN"))) {
                    JSONObject().put("requestId",i.smsId).put("receipt",i.receipt).put("choice",if(i.sms=="")"now" else "status")
                        .put("by",i.worker).put("source","sofia").also { if(i.receiptId.isNotEmpty())it.put("receiptId",i.receiptId)
                            if(i.expectedTx.isNotEmpty())it.put("txId",i.expectedTx) }
                } else null
            }
            if(smsRequest!=null) readyText(i)
            if(smsRequest!=null && i.smsVia=="reader") {
                // A lost SMS response leaves the same durable request eligible for retry.
                val r = runCatching {
                    post(url, JSONObject().put("secret", secret).put("mode", "pickup").put("request", smsRequest))
                }.getOrNull()
                if (r != null) {
                    val st = r.optString("state", r.optString("status", ""))
                    if (st.isNotEmpty()) synchronized(this) { i.sms = st; i.smsWhy = r.optString("reason", "") }
                }
            }
            if (shouldYield()) continue
            if(reportPending(i)) {
                if(!ReportConfirmation.validDay(i.workday)) {
                    synchronized(this) { i.reportState="UNCONFIRMED";i.reportReason="Waiting for the Reader's work date" }
                } else {
                    val r=reads.reportState(i.receipt,i.expectedTx)   // 109: the database first, the Reader when it can't say
                        ?: (if (reads.finalHeard()) JSONObject().put("ok", false) else null)   // 117: after the final word, never the Reader
                        ?: post(url,JSONObject().put("secret",secret).put("mode","receiptReportStatus").put("number",i.receipt)
                        .also { if(i.expectedTx.isNotEmpty())it.put("receiptId",i.expectedTx) })
                    synchronized(this) {
                        val record=ReportConfirmation.match(r,i.workday,i.worker,i.expectedTx)
                        if(record!=null) {
                            i.reportState="RECORDED";i.reportReason="";i.confirmedMs=System.currentTimeMillis()
                            i.savedAt=ReportConfirmation.savedAt(record)
                        } else {
                            i.reportState=if(r.optBoolean("ok",false))"WAITING" else "UNCONFIRMED"
                            i.reportReason=if(r.optBoolean("ok",false))"Not in the saved worker/day report yet" else "Could not verify Daily Report save"
                        }
                    }
                }
            }
            } catch (_: Exception) {
                synchronized(this) {
                    if(reportPending(i)) { i.reportState="UNCONFIRMED";i.reportReason="Connection unavailable; Daily Report save not confirmed" }
                }
            } finally {
            if (i != before) {
                changed += i.copy()
                com.tailoring24.diagnostics.OperationTrace.detail("sofia_finish_progress", i.scanId, "observed",
                    "scan_done", if (i.scan in SCAN_FINAL) 1 else 0,
                    "report_pending", if (reportPending(i)) 1 else 0,
                    "sms_pending", if (i.sendSms && i.sms !in SMS_FINAL) 1 else 0,
                    "age_ms", (System.currentTimeMillis() - i.createdMs).coerceAtLeast(0))
                synchronized(this) { save() } // Persist each item's progress before yielding or touching older work.
            }
            }
        }
        synchronized(this) { save() }
        return changed
    }

    /** 124: the shop day of the scan itself (Los Angeles), for a scan the database confirms later; today if it can't be read. */
    private fun workdayOf(i: Item): String {
        val la = java.time.ZoneId.of("America/Los_Angeles")
        return runCatching { java.time.OffsetDateTime.parse(i.scannedAt).atZoneSameInstant(la).toLocalDate().toString() }
            .recoverCatching { java.time.Instant.parse(i.scannedAt).atZone(la).toLocalDate().toString() }
            .getOrElse {
                // Receipts Cloud 8212454189: logged if it ever happens (a late confirmation on the wrong day)
                com.tailoring24.diagnostics.OperationTrace.detail("sofia_finish_workday", i.scanId, "fallback_today")
                java.time.LocalDate.now(la).toString()
            }
    }

    private fun applyScan(i: Item, r: JSONObject) {
        val tx = r.optString("txId").trim()
        if (tx.isNotEmpty()) i.replyTx = tx
        if (i.expectedTx.isNotEmpty() && tx.isNotEmpty() && tx != i.expectedTx) {
            // The Reader answered about another receipt than the one this event names: never take its state as ours.
            i.scan = "REJECTED"; i.reason = "IDENTITY_MISMATCH: the Reader answered for a different receipt — check the tablet"
            return
        }
        r.optString("status").takeIf { it.isNotEmpty() }?.let { i.scan = it }
        if (i.scan in SCAN_APPLIED && i.appliedMs == 0L) i.appliedMs = System.currentTimeMillis()
        i.reason = r.optString("reason", i.reason)
        if (r.has("appliedCents")) i.appliedCents = r.optLong("appliedCents", -1)
        r.optString("receiptId").takeIf { it.isNotEmpty() }?.let { i.receiptId = it }
        r.optString("workday").takeIf(ReportConfirmation::validDay)?.let { i.workday = it }
    }

    // Apps Script answers a POST with a redirect to the result, which must be fetched with GET.
    private fun post(url: String, body: JSONObject): JSONObject {
        if (reads.googleRests()) throw GoogleRests()   // 119: not one request to the Reader while Google rests
        if (url.isEmpty()) throw java.io.IOException("No Reader on this device")   // 135: the final word was taken back meanwhile: the entry waits
        // 113: after Google could not be reached, don't make every entry wait out its own 25 s for a minute; the next pass tries again.
        if (clock() < googleDownUntil) throw java.io.IOException("Google not reachable a moment ago")
        return try { SofiaTrace.post("sofia_finish_server", body) { postObserved(url, body) } }
            catch (e: java.io.IOException) { googleDownUntil = clock() + GOOGLE_DOWN_MS; throw e }
    }
    @Volatile private var googleDownUntil = 0L

    private fun postObserved(url: String, body: JSONObject): JSONObject {
        poster?.let { return it(url, body) }
        var c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = TIMEOUT_MS; c.readTimeout = TIMEOUT_MS
        c.instanceFollowRedirects = false
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        var code = c.responseCode
        var hops = 0
        while (code in 300..399 && hops++ < 5) {
            val next = c.getHeaderField("Location") ?: break
            c = URL(next).openConnection() as HttpURLConnection
            c.connectTimeout = TIMEOUT_MS; c.readTimeout = TIMEOUT_MS
            code = c.responseCode
        }
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) throw Exception("HTTP $code")
        return JSONObject(text)
    }

    /** Read-only: the live receipts behind a number (database first, then Reader findReceipt), for binding a NEW online submission before its
     *  first addScan. Any failure → Resolution(false): the event is saved unbound, exactly as before. Network: off main. */
    fun resolve(number: String): Resolution = reads.resolve(number) ?: if (reads.googleRests()) Resolution(false) else resolveByReader(number)
    fun googleRests(): Boolean = reads.googleRests()

    private fun resolveByReader(number: String): Resolution = try {
        if (!configured()) Resolution(false) else {
            val cfg = (ConnectionSetup.section(dir, "finish") ?: JSONObject(configFile.readText()))
            resolution(post(cfg.getString("url"), JSONObject().put("secret", cfg.getString("secret"))
                .put("mode", "findReceipt").put("number", Lookup.digits(number))))
        }
    } catch (_: Exception) { Resolution(false) }

    /** Separate read-only endpoint; does not add/change a scan or request SMS. */
    fun reportStatus(number: String): JSONObject {
        reads.reportState(number)?.let { return it }   // 109: the database first, the Reader when it can't say
        val cfg = (ConnectionSetup.section(dir, "finish") ?: JSONObject(configFile.readText()))
        return post(cfg.getString("url"), JSONObject().put("secret", cfg.getString("secret"))
            .put("mode", "receiptReportStatus").put("number", number))
    }

    private fun load() {
        if (!queueFile.isFile) return
        try {
            val a = JSONArray(queueFile.readText())
            for (k in 0 until a.length()) a.getJSONObject(k).run {
                items += Item(getString("scanId"), getString("worker"), getString("receipt"), getString("scannedAt"), getLong("createdMs"),
                    optBoolean("sendSms"), optString("scan"), optString("reason"), optLong("appliedCents", -1), optString("receiptId"),
                    optString("smsId"), optString("sms"), durable = true,
                    workday=optString("workday"),reportState=optString("reportState"),reportReason=optString("reportReason"),confirmedMs=optLong("confirmedMs",0),
                    expectedTx=optString("expectedTx"),bound=optBoolean("bound"),replyTx=optString("replyTx"),
                    sentMs=optLong("sentMs"),appliedMs=optLong("appliedMs"),savedAt=optString("savedAt"),shown=optString("shown"),smsVia=optString("smsVia"),smsWhy=optString("smsWhy"),dbYes=optBoolean("dbYes"),kept=optString("kept"))
            }
        } catch (e: Exception) {
            items.clear() // a partially parsed file must not masquerade as a complete recovered queue
            recoveryBlocked=!queueFile.renameTo(File(dir, "finish-queue.unreadable-${System.currentTimeMillis()}.json"))
            try { warningFile.writeText("Unverified queue recovery; backup retained.") } catch(_:Exception) {}
        }
    }

    private fun json(it: Item) = JSONObject().put("scanId", it.scanId).put("worker", it.worker).put("receipt", it.receipt)
        .put("scannedAt", it.scannedAt).put("createdMs", it.createdMs).put("sendSms", it.sendSms).put("scan", it.scan)
        .put("reason", it.reason).put("appliedCents", it.appliedCents).put("receiptId", it.receiptId)
        .put("smsId", it.smsId).put("sms", it.sms).put("smsVia", it.smsVia).put("smsWhy", it.smsWhy).put("workday",it.workday).put("reportState",it.reportState)
        .put("reportReason",it.reportReason).put("confirmedMs",it.confirmedMs)
        .put("expectedTx",it.expectedTx).put("bound",it.bound).put("replyTx",it.replyTx)
        .put("sentMs",it.sentMs).put("appliedMs",it.appliedMs).put("savedAt",it.savedAt).put("shown",it.shown).put("dbYes",it.dbYes).put("kept",it.kept)

    private fun save(): Boolean {
        if(recoveryBlocked) { saveFailed=true;return false }
        val a = JSONArray()
        val dayAgo = System.currentTimeMillis() - 24 * 3600_000L
        // 132 (Receipts Cloud 8214143623, Receipts Mac 8214158633): a finish held for its past day is a worker's share the database
        // doesn't have: never removed by a clock. It stays until a person marks it dealt with (dismiss), and is kept after that too.
        items.removeAll { !pastDayHeld(it) && (if(recorded(it))it.confirmedMs else it.createdMs) < dayAgo && it.scan in SCAN_FINAL &&
            !reportPending(it) && (!it.sendSms || it.sms in SMS_FINAL) }
        items.forEach { a.put(json(it)) }
        val ok = try {
            FileOutputStream(tmpFile).use { it.write(a.toString().toByteArray()); it.fd.sync() }
            replace(tmpFile, queueFile)
        } catch (e: Exception) { false }
        saveFailed = !ok
        if (!ok) com.tailoring24.diagnostics.OperationTrace.mark("sofia_finish_local_save", "", "failed", 0)
        if (ok) items.forEach { it.durable = true }
        return ok
    }
}
