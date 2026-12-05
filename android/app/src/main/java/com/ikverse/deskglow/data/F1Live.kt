package com.ikverse.deskglow.data

import com.ikverse.deskglow.store.AppPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max

/** The flag out on track, from the feed's track status. */
enum class TrackFlag { Clear, Yellow, SafetyCar, Red, VirtualSafetyCar, VscEnding }

/** Where a session stands, in one word: from what the feed says and, before the start, the clock. */
enum class LivePhase { PreStart, Delayed, Break, Running, SafetyCar, VirtualSafetyCar, Red, Finished, Final }

/**
 * One car in a classification. [gap] is to the leader and [interval] to the car ahead, as the feed
 * writes them ("+0.512", "1L"); the leader has its best lap there instead, or "Leader" in a race.
 */
data class LiveRow(
    val position: Int,
    val number: String,
    val code: String,
    /** The team's colour as the feed gives it, 0xFFRRGGBB; null when it gave none. */
    val teamColour: Long?,
    val gap: String,
    val interval: String,
    val inPit: Boolean = false,
    /** Retired, or stopped on track. */
    val out: Boolean = false,
    /** Out of qualifying in an earlier part. */
    val knockedOut: Boolean = false,
    /** Out for good; such a car is listed last. */
    val retired: Boolean = false,
    /** The team's name as the feed writes it ("Red Bull Racing"). */
    val team: String = "",
    val grid: Int? = null,
    /** The tyre's compound as its letter: S, M, H, I or W. */
    val tyre: Char? = null,
    /** Laps on that set. */
    val tyreLaps: Int? = null,
    val stops: Int = 0,
    /** Laps run, in practice. */
    val laps: Int? = null,
    val lastLap: String = "",
    /** The car's best lap: in qualifying, in the part now on. */
    val bestLap: String = "",
    /** Time penalties not yet served, in seconds. */
    val penaltySeconds: Int = 0,
    /** In a race: closing on the car ahead. */
    val catching: Boolean = false,
    /** In a race: holds the fastest lap. */
    val fastest: Boolean = false,
    /** The last mini-sector the car was timed through, while it is running; null before it has been through one. */
    val spot: TrackSpot? = null,
) {
    val lastLapMs: Long? get() = lapMillis(lastLap)
    val bestMs: Long? get() = lapMillis(bestLap)

    /** Places gained since the grid: positive is up. Null when the grid is not known. */
    val gained: Int? get() = grid?.takeIf { it > 0 }?.let { it - position }

    /**
     * How far round the lap the car is at [now], 0 to 1 from the line: its last mini-sector, and on from
     * there as far as a lap of [lapMs] would have taken it since, but never into the next mini-sector,
     * which the feed has not yet timed it through. Null before it has been through one.
     */
    fun lapFraction(now: Instant, lapMs: Long): Float? {
        val s = spot ?: return null
        if (s.of <= 0) return null
        val each = lapMs.toFloat() / s.of
        val since = Duration.between(s.at, now).toMillis().coerceAtLeast(0)
        val on = if (each > 0f) (since / each).coerceAtMost(SPOT_REACH) else 0f
        return ((s.passed + on) / s.of) % 1f
    }
}

/** How far into the next mini-sector a car is drawn at most before the feed says it got there. */
private const val SPOT_REACH = 0.9f

/** A car through the [passed]th of a lap's [of] mini-sectors (1 is the first after the line), as seen at [at]. */
data class TrackSpot(val passed: Int, val of: Int, val at: Instant)

/** A session as the live-timing feed last described it: running, or over with its classification. */
data class LiveSession(
    val key: Int,
    /** "Singapore GP". */
    val meeting: String,
    /** "Practice 1", "Sprint Qualifying", "Race". */
    val name: String,
    /** "Practice", "Qualifying" or "Race" (a sprint is a "Race"). */
    val type: String,
    /** When the session was scheduled to start; a delay does not move it. */
    val start: Instant?,
    /** The feed's own word: "Inactive", "Started", "Aborted" (red flag), "Finished", "Finalised", "Ends". */
    val status: String,
    /** Over for good: the last part of qualifying included. */
    val finished: Boolean,
    val rows: List<LiveRow>,
    val flag: TrackFlag = TrackFlag.Clear,
    val lap: Int? = null,
    val totalLaps: Int? = null,
    /** Which part of qualifying (1 to 3) is on; null outside qualifying. */
    val part: Int? = null,
    /** The session clock: [remaining] as of [clockAt], counting down while [clockRunning]. */
    val remaining: Duration? = null,
    val clockAt: Instant? = null,
    val clockRunning: Boolean = false,
    /** Race control has said the start is delayed. */
    val delayed: Boolean = false,
    /** A new start or restart time race control announced, and what it is the time of ("Formation lap"). */
    val restart: Instant? = null,
    val restartLabel: String = "",
    val rainRisk: Int? = null,
    val raining: Boolean = false,
    val trackTemp: Double? = null,
    /** Race control's news in plain words, oldest first. */
    val events: List<LiveEvent> = emptyList(),
    /** In qualifying: how many cars go through from the part now on; null in the last part and outside qualifying. */
    val cutoff: Int? = null,
    /** When the feed last said anything, as this was shown; null in a saved result. */
    val signalAt: Instant? = null,
    /** The connection is down and this is the last that was seen. */
    val signalLost: Boolean = false,
    /** The feed's number for the circuit, which MultiViewer files its outline under. */
    val circuit: Int? = null,
    /** The circuit's outline, once fetched: while the session is followed live, and kept with its result. */
    val track: F1Track? = null,
    /** Each car's recent timing-point crossings, by car number, oldest first: what the track map plays back. Not kept with a result. */
    val crossings: Map<String, List<Crossing>> = emptyMap(),
    /** The marshal sectors under a yellow flag now, by number: "YELLOW" or "DOUBLE YELLOW". */
    val sectorFlags: Map<Int, String> = emptyMap(),
) {
    val isRace: Boolean get() = type == "Race"

    /** A lap as the cars are running them: the middle of their last laps, or a guess before there are any. */
    val typicalLapMs: Long
        get() = rows.mapNotNull { it.lastLapMs ?: it.bestMs }.sorted().let { if (it.isEmpty()) TYPICAL_LAP_MS else it[it.size / 2] }

    /** Under way, or stopped by a red flag. */
    val running: Boolean get() = status == "Started" || status == "Aborted"

    fun timeLeft(now: Instant): Duration? {
        val left = remaining ?: return null
        if (!clockRunning || clockAt == null) return left
        return left.minus(Duration.between(clockAt, now)).let { if (it.isNegative) Duration.ZERO else it }
    }

    /** Where the session stands at [now]. Only before the start does the clock matter: a start time gone by with nothing started is a delay. */
    fun phase(now: Instant): LivePhase = when {
        finished -> if (status in FINAL) LivePhase.Final else LivePhase.Finished
        status == "Aborted" -> LivePhase.Red
        status == "Started" -> when (flag) {
            TrackFlag.SafetyCar -> LivePhase.SafetyCar
            TrackFlag.VirtualSafetyCar, TrackFlag.VscEnding -> LivePhase.VirtualSafetyCar
            TrackFlag.Red -> LivePhase.Red
            else -> LivePhase.Running
        }
        betweenParts -> LivePhase.Break
        delayed || (start != null && now.isAfter(start.plusSeconds(DELAY_GRACE_S))) -> LivePhase.Delayed
        else -> LivePhase.PreStart
    }

    /** Qualifying waiting for its next part: one has been run, so the start time long gone is not a delay. */
    private val betweenParts: Boolean
        get() = type == "Qualifying" && part != null && (part >= 2 || status == "Finished" || rows.any { it.bestLap.isNotEmpty() })

    /** Laps left after the one the leader is on; null where there is no lap count. */
    val lapsToGo: Int? get() = if (lap != null && totalLaps != null) (totalLaps - lap).coerceAtLeast(0) else null

    /** The cars that go out at the end of this part of qualifying: those below the cut-off. */
    fun dropZone(): List<LiveRow> = cutoff?.let { c -> rows.filter { it.position > c && !it.knockedOut } }.orEmpty()

    /**
     * In qualifying, how far [row] is inside the cut-off (positive: it is that much quicker than the
     * first car out) or outside it (negative: that much slower than the last car in), in seconds.
     * Null without a time of its own, or without the car it is measured against.
     */
    fun cutoffMargin(row: LiveRow): Double? {
        val c = cutoff ?: return null
        val own = row.bestMs ?: return null
        return if (row.position <= c) {
            val firstOut = rows.firstOrNull { it.position == c + 1 }?.bestMs ?: return null
            (firstOut - own) / 1000.0
        } else {
            val lastIn = rows.firstOrNull { it.position == c }?.bestMs ?: return null
            -(own - lastIn) / 1000.0
        }
    }

    fun toJson(): String = JSONObject()
        .put("key", key).put("meeting", meeting).put("name", name).put("type", type)
        .putOpt("start", start?.toEpochMilli()).put("status", status).put("finished", finished)
        .put("rows", JSONArray().apply {
            rows.forEach { r ->
                put(
                    JSONObject().put("position", r.position).put("number", r.number).put("code", r.code).putOpt("colour", r.teamColour)
                        .put("gap", r.gap).put("interval", r.interval).put("pit", r.inPit).put("out", r.out).put("knockedOut", r.knockedOut)
                        .put("retired", r.retired).put("team", r.team).putOpt("grid", r.grid).putOpt("tyre", r.tyre?.toString())
                        .putOpt("tyreLaps", r.tyreLaps).put("stops", r.stops).putOpt("laps", r.laps).put("lastLap", r.lastLap)
                        .put("bestLap", r.bestLap).put("penalty", r.penaltySeconds).put("fastest", r.fastest),
                )
            }
        })
        .putOpt("circuit", circuit).putOpt("track", track?.toJson())
        .toString()

    companion object {
        /** A saved classification, with its circuit and outline; the clock, flag and news are not kept, as only finished sessions are saved. */
        fun fromJson(text: String): LiveSession {
            val j = JSONObject(text)
            val rows = j.getJSONArray("rows").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.map { r ->
                LiveRow(
                    r.getInt("position"), r.getString("number"), r.getString("code"), if (r.has("colour")) r.getLong("colour") else null,
                    r.getString("gap"), r.getString("interval"), r.optBoolean("pit"), r.optBoolean("out"), r.optBoolean("knockedOut"),
                    retired = r.optBoolean("retired"), team = r.optString("team"),
                    grid = if (r.has("grid")) r.getInt("grid") else null,
                    tyre = r.optString("tyre").firstOrNull(),
                    tyreLaps = if (r.has("tyreLaps")) r.getInt("tyreLaps") else null,
                    stops = r.optInt("stops"), laps = if (r.has("laps")) r.getInt("laps") else null,
                    lastLap = r.optString("lastLap"), bestLap = r.optString("bestLap"),
                    penaltySeconds = r.optInt("penalty"), fastest = r.optBoolean("fastest"),
                )
            }
            return LiveSession(
                j.getInt("key"), j.getString("meeting"), j.getString("name"), j.getString("type"),
                if (j.has("start")) Instant.ofEpochMilli(j.getLong("start")) else null, j.getString("status"), j.getBoolean("finished"), rows,
                circuit = j.optInt("circuit").takeIf { it > 0 },
                track = j.optString("track").takeIf { it.isNotEmpty() }?.let { runCatching { F1Track.fromJson(it) }.getOrNull() },
            )
        }
    }
}

/** The feed's last word on a session: over for good. */
private val FINAL = setOf("Finalised", "Ends")

/** How long past its scheduled start a session may sit unstarted before it counts as delayed. */
private const val DELAY_GRACE_S = 120L

/** A lap's length in time before any car has set one. */
private const val TYPICAL_LAP_MS = 95_000L

/** The mini-sector status the feed gives a car in the pit lane, which is not on the circuit's outline. */
private const val PIT_LANE_SEGMENT = 2064

/** How many mini-sectors on from where a car was it may be timed through next and always be believed. */
private const val MAX_STEP_ON = 3

sealed interface F1LiveState {
    /** No session seen yet, and nothing saved from before. */
    data object Waiting : F1LiveState
    data class Live(val session: LiveSession) : F1LiveState
    /** The last session to finish, shown until the next one starts. */
    data class Result(val session: LiveSession) : F1LiveState
}

/** Why live timing is not coming through, while it is being tried again. */
enum class LiveTrouble {
    /** The feed's address could not be looked up: the phone has no working DNS (a VPN's, say). */
    NoDns,
    /** Any other network failure: refused, timed out, dropped. */
    Unreachable,
}

/**
 * The feed's topics as they stand: the snapshot replaces a topic whole, and each change is merged
 * into it. Changes to a list arrive as an object keyed by index ({"1": {...}}). What no widget reads
 * (sector times, speed traps, headshots) is dropped as it arrives, so it is never merged, kept or parsed again.
 * Of the mini-sectors only whether each has been timed is kept: a car timed through one is there now,
 * which is where the track map draws it.
 */
class LiveTiming {
    private val topics = HashMap<String, JSONObject>()
    private var control: RaceControl? = null

    /** Each car's last mini-sector, by car number. */
    private val spots = HashMap<String, TrackSpot>()

    /** Each car's recent mini-sector crossings, by car number; each list is replaced, never changed, so a session built from it can keep it. */
    private val crossings = HashMap<String, List<Crossing>>()

    /**
     * The part of qualifying that was on when the status last changed: the next part starts a moment
     * before the status leaves "Finished", so the part now on is not always the one that finished.
     */
    private var statusPart: Int? = null

    /** Takes in [message], which arrived [at]; false when nothing in it is shown anywhere, so there is nothing to redraw. */
    @Synchronized
    fun apply(message: LiveMessage, at: Instant = Instant.now()): Boolean {
        if (message.topic == "Heartbeat") return false
        val spec = PRUNE[message.topic]
        val used = spec == null || prune(message.data, spec)
        if (!used && !message.full) return false
        val now = topics[message.topic]
        topics[message.topic] = if (message.full || now == null) message.data else mergeInto(now, message.data)
        if (message.topic == "TimingData") noteSpots(message.data, message.full, at)
        if (message.topic == "RaceControlMessages" || message.topic == "SessionInfo") control = null
        // A snapshot is all of a moment, so its part goes with its status; a later change of part does not.
        if (message.topic == "SessionStatus" || message.full && message.topic == "TimingData") {
            statusPart = topics["TimingData"]?.optInt("SessionPart")?.takeIf { it > 0 }
        }
        return true
    }

    @Synchronized
    fun session(): LiveSession? {
        val info = topics["SessionInfo"] ?: return null
        val news = control ?: readRaceControl(topics["RaceControlMessages"], offsetOf(info.optString("GmtOffset")), startOf(info)?.minus(MESSAGES_FROM)?.takeIf { topics["SessionStatus"]?.optString("Status") == "Inactive" }).also { control = it }
        return parseLiveSession(topics, news, statusPart, HashMap(spots), HashMap(crossings))
    }

    /** Whether the session is over for good: checked without building the classification. */
    @Synchronized
    fun finished(): Boolean = headerOf(topics, statusPart)?.finished == true

    /**
     * Moves each car in [change] to the furthest mini-sector it was just timed through. A snapshot says
     * only which have been timed this lap, not when: a car is put at the last of an unbroken run from
     * the line, and where all are timed (a lap just finished, or the session over) it waits for the next.
     */
    private fun noteSpots(change: JSONObject, full: Boolean, at: Instant) {
        if (full) {
            spots.clear()
            // A snapshot says nothing of when: the crossings before it may not run on into those after it.
            crossings.clear()
        }
        val lines = change.optJSONObject("Lines") ?: return
        val whole = topics["TimingData"]?.optJSONObject("Lines") ?: return
        for (number in lines.keys()) {
            val counts = sectorsOf(whole.optJSONObject(number)?.opt("Sectors")).map { sizeOf(it.opt("Segments")) }
            val total = counts.sum()
            if (total <= 0) continue
            val sectors = indexed(lines.optJSONObject(number)?.opt("Sectors"))
            if (full) {
                val timed = (0 until total).map { flat -> statusAt(sectors, counts, flat) }
                val run = timed.indexOfFirst { it == 0 }
                if (run > 0 && timed[run - 1] != PIT_LANE_SEGMENT) spots[number] = TrackSpot(run, total, at)
                continue
            }
            val furthest = furthestTimed(sectors, counts)
            if (furthest >= 0 && isLate(number, furthest + 1, total, whole, counts)) continue
            if (furthest >= 0) {
                spots[number] = TrackSpot(furthest + 1, total, at)
                val was = crossings[number].orEmpty()
                if (was.lastOrNull()?.let { it.passed == furthest + 1 && it.of == total } != true) {
                    crossings[number] = (was + Crossing(furthest + 1, total, at)).takeLast(crossingsKept(total))
                }
            }
        }
    }

    /** The furthest mini-sector (0-based, along the whole lap) timed on the track in [sectors]: not the pit lane. -1 for none. */
    private fun furthestTimed(sectors: List<Pair<Int, JSONObject>>, counts: List<Int>): Int {
        var furthest = -1
        for ((s, sector) in sectors) {
            for ((g, segment) in indexed(sector.opt("Segments"))) {
                val status = segment.optInt("Status")
                if (status == 0 || status == PIT_LANE_SEGMENT || s >= counts.size || g >= counts[s]) continue
                furthest = max(furthest, counts.take(s).sum() + g)
            }
        }
        return furthest
    }

    /**
     * Whether the car [number] being timed through [passed] is the feed catching up on a mini-sector the car has
     * already gone past: the feed sometimes sends one late, and taken as the car's place it would send the car
     * most of a lap round in a second or two. It is late when this lap already has a mini-sector further on timed.
     * A step of a few mini-sectors on from where the car was is always taken, so a car can never be held up for
     * good should a lap's mini-sectors ever not be cleared at the line.
     */
    private fun isLate(number: String, passed: Int, total: Int, whole: JSONObject, counts: List<Int>): Boolean {
        val lap = furthestTimed(indexed(whole.optJSONObject(number)?.opt("Sectors")), counts) + 1
        if (lap <= passed) return false
        val was = spots[number]?.takeIf { it.of == total } ?: return true
        return Math.floorMod(passed - was.passed, total) !in 1..MAX_STEP_ON
    }

    private fun statusAt(sectors: List<Pair<Int, JSONObject>>, counts: List<Int>, flat: Int): Int {
        var left = flat
        for ((s, count) in counts.withIndex()) {
            if (left < count) {
                val sector = sectors.firstOrNull { it.first == s }?.second ?: return 0
                return indexed(sector.opt("Segments")).firstOrNull { it.first == left }?.second?.optInt("Status") ?: 0
            }
            left -= count
        }
        return 0
    }
}

/** A list in a snapshot, or the object keyed by index a change to it comes as: its objects with their indexes. */
private fun indexed(value: Any?): List<Pair<Int, JSONObject>> = when (value) {
    is JSONArray -> (0 until value.length()).mapNotNull { i -> value.optJSONObject(i)?.let { i to it } }
    is JSONObject -> value.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { i -> value.optJSONObject(k)?.let { i to it } } }.sortedBy { it.first }.toList()
    else -> emptyList()
}

private fun sectorsOf(value: Any?): List<JSONObject> = indexed(value).map { it.second }

private fun sizeOf(value: Any?): Int = when (value) {
    is JSONArray -> value.length()
    is JSONObject -> value.keys().asSequence().mapNotNull { it.toIntOrNull() }.maxOrNull()?.plus(1) ?: 0
    else -> 0
}

/** What each busy topic keeps: a key to nothing keeps all of it, a key to a map goes on inside it, and "*" is any key. */
private val LINE_KEEP: Map<String, Any?> = mapOf(
    "Position" to null, "Line" to null, "GapToLeader" to null, "IntervalToPositionAhead" to null,
    "TimeDiffToFastest" to null, "TimeDiffToPositionAhead" to null, "InPit" to null, "Retired" to null, "Stopped" to null,
    "KnockedOut" to null, "Stats" to null, "BestLapTimes" to null, "NumberOfLaps" to null, "NumberOfPitStops" to null,
    "BestLapTime" to mapOf("Value" to null), "LastLapTime" to mapOf("Value" to null),
    "Sectors" to mapOf("*" to mapOf("Segments" to mapOf("*" to mapOf("Status" to null)))),
)
private val PRUNE: Map<String, Map<String, Any?>> = mapOf(
    "TimingData" to mapOf("Lines" to mapOf("*" to LINE_KEEP), "SessionPart" to null, "NoEntries" to null),
    "DriverList" to mapOf("*" to mapOf("Tla" to null, "TeamColour" to null, "TeamName" to null)),
    "TimingAppData" to mapOf("Lines" to mapOf("*" to mapOf("GridPos" to null, "Stints" to mapOf("*" to mapOf("Compound" to null, "TotalLaps" to null))))),
)

/** Drops from [node] what [spec] does not keep; true while anything is left. */
@Suppress("UNCHECKED_CAST")
private fun prune(node: Any?, spec: Any?): Boolean {
    val keep = spec as? Map<String, Any?> ?: return true
    when (node) {
        is JSONObject -> {
            for (key in node.keys().asSequence().toList()) {
                val known = keep.containsKey(key)
                if (!known && !keep.containsKey("*")) {
                    node.remove(key)
                    continue
                }
                val child = node.opt(key)
                if ((child is JSONObject || child is JSONArray) && !prune(child, if (known) keep[key] else keep["*"])) node.remove(key)
            }
            return node.length() > 0
        }
        is JSONArray -> {
            for (i in 0 until node.length()) (node.opt(i) as? JSONObject)?.let { prune(it, keep["*"]) }
            return node.length() > 0
        }
        else -> return true
    }
}

internal fun mergeInto(target: JSONObject, change: JSONObject): JSONObject {
    for (key in change.keys()) {
        val new = change.get(key)
        val old = target.opt(key)
        when {
            new is JSONObject && old is JSONObject -> mergeInto(old, new)
            new is JSONObject && old is JSONArray -> mergeInto(old, new)
            else -> target.put(key, new)
        }
    }
    return target
}

private fun mergeInto(target: JSONArray, change: JSONObject) {
    for (key in change.keys()) {
        val index = key.toIntOrNull() ?: continue
        val new = change.get(key)
        val old = target.opt(index)
        when {
            new is JSONObject && old is JSONObject -> mergeInto(old, new)
            new is JSONObject && old is JSONArray -> mergeInto(old, new)
            else -> target.put(index, new)
        }
    }
}

/** Everything the widgets read while a session runs. */
val LIVE_TOPICS = listOf(
    "SessionInfo", "SessionStatus", "TrackStatus", "LapCount", "ExtrapolatedClock", "TimingData", "DriverList",
    "RaceControlMessages", "WeatherData", "TimingAppData", "Heartbeat",
)

/** All the race weekend and schedule widgets need: whether the session is on, delayed or stopped. About a kilobyte a minute. */
val LITE_TOPICS = listOf("SessionInfo", "SessionStatus", "TrackStatus", "LapCount", "RaceControlMessages", "Heartbeat")

private class Header(val info: JSONObject, val type: String, val status: String, val part: Int?, val finished: Boolean)

/** [statusPart] is the part of qualifying that was on when the status last changed, where known. */
private fun headerOf(topics: Map<String, JSONObject>, statusPart: Int? = null): Header? {
    val info = topics["SessionInfo"] ?: return null
    val type = info.optString("Type")
    val status = topics["SessionStatus"]?.optString("Status").orEmpty()
    val timing = topics["TimingData"]
    val part = timing?.optInt("SessionPart")?.takeIf { it > 0 && type == "Qualifying" }
    val parts = timing?.optJSONArray("NoEntries")?.length()
    // "Finished" ends every part of qualifying, so it counts only when the last part is known to be the one that ended;
    // without that, only the feed's last word does.
    val ended = statusPart ?: part
    val finished = status in FINAL || info.optString("SessionStatus") in FINAL ||
        (status == "Finished" && if (type == "Qualifying") ended != null && parts != null && ended >= parts else true)
    return Header(info, type, status, part, finished)
}

internal fun parseLiveSession(
    topics: Map<String, JSONObject>, news: RaceControl? = null, statusPart: Int? = null, spots: Map<String, TrackSpot> = emptyMap(),
    crossings: Map<String, List<Crossing>> = emptyMap(),
): LiveSession? {
    val header = headerOf(topics, statusPart) ?: return null
    val info = header.info
    val type = header.type
    val part = header.part
    val timing = topics["TimingData"] ?: JSONObject()
    val scheduled = startOf(info)
    val control = news ?: readRaceControl(topics["RaceControlMessages"], offsetOf(info.optString("GmtOffset")), scheduled?.minus(MESSAGES_FROM)?.takeIf { header.status == "Inactive" })
    val laps = topics["LapCount"]
    val clock = topics["ExtrapolatedClock"]
    val drivers = topics["DriverList"]
    val weather = topics["WeatherData"]
    val appLines = topics["TimingAppData"]?.optJSONObject("Lines")
    val lines = timing.optJSONObject("Lines") ?: JSONObject()
    val noEntries = timing.optJSONArray("NoEntries")
    // The feed holds the session before until this one starts: its times are not this session's.
    val leftOver = header.status == "Inactive" && part == null && (type == "Qualifying" || type == "Practice")

    val rows = lines.keys().asSequence().mapNotNull { number ->
        val line = lines.optJSONObject(number) ?: return@mapNotNull null
        val driver = drivers?.optJSONObject(number)
        val app = appLines?.optJSONObject(number)
        val (gap, interval) = when {
            type == "Race" -> line.optString("GapToLeader") to line.optJSONObject("IntervalToPositionAhead")?.optString("Value").orEmpty()
            part != null -> qualifyingGaps(line, part, line.optBoolean("KnockedOut"))
            else -> line.optString("TimeDiffToFastest") to line.optString("TimeDiffToPositionAhead")
        }
        val stints = stintsOf(app?.opt("Stints"))
        val current = stints.lastOrNull()
        LiveRow(
            position = line.optString("Position").toIntOrNull() ?: line.optInt("Line", 99),
            number = number,
            code = driver?.optString("Tla")?.takeIf { it.isNotBlank() } ?: number,
            teamColour = driver?.optString("TeamColour")?.let(::hexColour),
            gap = gap, interval = interval,
            inPit = line.optBoolean("InPit"),
            out = line.optBoolean("Retired") || line.optBoolean("Stopped"),
            knockedOut = line.optBoolean("KnockedOut"),
            retired = line.optBoolean("Retired"),
            team = driver?.optString("TeamName").orEmpty(),
            grid = app?.optString("GridPos")?.toIntOrNull()?.takeIf { it > 0 },
            tyre = current?.optString("Compound")?.let(::compoundLetter),
            tyreLaps = current?.optInt("TotalLaps", -1)?.takeIf { it >= 0 },
            stops = maxOf((stints.size - 1).coerceAtLeast(0), line.optInt("NumberOfPitStops")),
            laps = line.optInt("NumberOfLaps", -1).takeIf { it >= 0 },
            lastLap = line.optJSONObject("LastLapTime")?.optString("Value").orEmpty(),
            bestLap = if (part != null) elementAt(line.opt("BestLapTimes"), part - 1)?.optString("Value").orEmpty() else line.optJSONObject("BestLapTime")?.optString("Value").orEmpty(),
            penaltySeconds = control.penalties[number] ?: 0,
            catching = type == "Race" && line.optJSONObject("IntervalToPositionAhead")?.optBoolean("Catching") == true,
            spot = spots[number],
        ) to line
    }.sortedWith(compareBy({ it.first.retired }, { it.first.position })).toList()

    // The leader has no gap to anyone: show its best lap, or in a race simply that it leads.
    val fastestMs = if (type == "Race") rows.mapNotNull { it.first.bestMs }.minOrNull() else null
    val withLeader = rows.mapIndexed { i, (row, line) ->
        val marked = if (fastestMs != null && row.bestMs == fastestMs) row.copy(fastest = true) else row
        if (i > 0) marked
        else {
            val best = if (type == "Race") "Leader" else bestLap(line, part)
            marked.copy(gap = best, interval = best)
        }
    }
    return LiveSession(
        key = info.optInt("Key"),
        meeting = shortName(info.optJSONObject("Meeting")?.optString("Name").orEmpty()),
        name = info.optString("Name"),
        type = type,
        start = scheduled,
        status = header.status,
        finished = header.finished,
        rows = if (leftOver) emptyList() else withLeader,
        flag = when (topics["TrackStatus"]?.optString("Status")) {
            "2" -> TrackFlag.Yellow
            "4" -> TrackFlag.SafetyCar
            "5" -> TrackFlag.Red
            "6" -> TrackFlag.VirtualSafetyCar
            "7" -> TrackFlag.VscEnding
            else -> TrackFlag.Clear
        },
        lap = laps?.optInt("CurrentLap")?.takeIf { it > 0 },
        totalLaps = laps?.optInt("TotalLaps")?.takeIf { it > 0 },
        part = part,
        remaining = clock?.optString("Remaining")?.let(::parseClock),
        clockAt = clock?.optString("Utc")?.let { runCatching { Instant.parse(it) }.getOrNull() },
        clockRunning = clock?.optBoolean("Extrapolating") ?: false,
        delayed = control.delayed,
        restart = control.restart,
        restartLabel = control.restartLabel,
        rainRisk = control.rainRisk,
        raining = weather?.optString("Rainfall").let { it == "1" || (it?.toDoubleOrNull() ?: 0.0) > 0.0 },
        trackTemp = weather?.optString("TrackTemp")?.toDoubleOrNull(),
        events = control.events,
        cutoff = if (part != null && noEntries != null && part < noEntries.length()) noEntries.optInt(part).takeIf { it > 0 } else null,
        circuit = info.optJSONObject("Meeting")?.optJSONObject("Circuit")?.optInt("Key")?.takeIf { it > 0 },
        crossings = if (leftOver) emptyMap() else crossings,
        sectorFlags = control.sectorFlags,
    )
}

/** When the session in [info] is scheduled to start. */
private fun startOf(info: JSONObject): Instant? =
    runCatching { LocalDateTime.parse(info.getString("StartDate")).toInstant(offsetOf(info.optString("GmtOffset"))) }.getOrNull()

/** A list in a snapshot, or an object keyed by index when the first news of it came as a change: its [index]th element. */
private fun elementAt(value: Any?, index: Int): JSONObject? = when (value) {
    is JSONArray -> value.optJSONObject(index)
    is JSONObject -> value.optJSONObject(index.toString())
    else -> null
}

/** A car's tyre stints, oldest first. */
private fun stintsOf(value: Any?): List<JSONObject> = when (value) {
    is JSONArray -> (0 until value.length()).mapNotNull { value.optJSONObject(it) }
    is JSONObject -> value.keys().asSequence().mapNotNull { k -> k.toIntOrNull()?.let { it to value.optJSONObject(k) } }
        .sortedBy { it.first }.mapNotNull { it.second }.toList()
    else -> emptyList()
}

private fun compoundLetter(name: String): Char? = when (name.uppercase()) {
    "SOFT" -> 'S'
    "MEDIUM" -> 'M'
    "HARD" -> 'H'
    "INTERMEDIATE" -> 'I'
    "WET" -> 'W'
    else -> null
}

/** In qualifying: the gaps in the part now on (none yet without a lap in it), or for a car [knockedOut] earlier, in the last part it ran in. */
private fun qualifyingGaps(line: JSONObject, part: Int, knockedOut: Boolean): Pair<String, String> {
    val stats = line.opt("Stats")
    fun at(i: Int): Pair<String, String>? = elementAt(stats, i)?.let { s ->
        val gap = s.optString("TimeDiffToFastest")
        val ahead = s.optString("TimeDifftoPositionAhead").ifEmpty { s.optString("TimeDiffToPositionAhead") }
        (gap to ahead).takeIf { gap.isNotEmpty() }
    }
    if (stats == null) return "" to ""
    if (!knockedOut) return at(part - 1) ?: ("" to "")
    return (part - 1 downTo 0).firstNotNullOfOrNull(::at) ?: ("" to "")
}

private fun bestLap(line: JSONObject, part: Int?): String {
    if (part == null) return line.optJSONObject("BestLapTime")?.optString("Value").orEmpty()
    // Only the part now on, as the other cars' gaps are to the fastest of that part.
    return elementAt(line.opt("BestLapTimes"), part - 1)?.optString("Value").orEmpty()
}

/** "F47600" to 0xFFF47600. */
internal fun hexColour(hex: String): Long? = hex.removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16)?.let { it or 0xFF000000 }

/** "00:06:59" to 6 minutes 59 seconds. */
internal fun parseClock(text: String): Duration? {
    val parts = text.split(':').map { it.toLongOrNull() ?: return null }
    if (parts.size != 3) return null
    return Duration.ofHours(parts[0]).plusMinutes(parts[1]).plusSeconds(parts[2])
}

/** "1:32.274" or "59.987" to milliseconds; null when it is not a lap time (blank, or a gap). */
internal fun lapMillis(text: String): Long? {
    val t = text.trim()
    if (t.isEmpty() || t.startsWith("+")) return null
    val minutes = if (':' in t) t.substringBefore(':').toLongOrNull() ?: return null else 0L
    val seconds = (if (':' in t) t.substringAfter(':') else t).toDoubleOrNull() ?: return null
    return minutes * 60_000 + Math.round(seconds * 1000)
}

private val LAPPED = Regex("""^\+?(\d+)\s?L(?:APS?)?$""", RegexOption.IGNORE_CASE)

/** A gap as it reads best: "1L" is "+1 lap", "2L" is "+2 laps"; a time stays as it is. */
fun gapText(gap: String): String = LAPPED.matchEntire(gap.trim())?.let { m ->
    val laps = m.groupValues[1].toInt()
    "+$laps lap" + if (laps == 1) "" else "s"
} ?: gap

/** "08:00:00" or "-05:00:00" to that offset from UTC. */
internal fun offsetOf(text: String): ZoneOffset {
    val negative = text.startsWith("-")
    val parts = text.removePrefix("-").split(':').map { it.toIntOrNull() ?: 0 }
    val seconds = (parts.getOrElse(0) { 0 } * 3600 + parts.getOrElse(1) { 0 } * 60 + parts.getOrElse(2) { 0 }) * if (negative) -1 else 1
    return ZoneOffset.ofTotalSeconds(seconds)
}

/** How long before a session's planned start the widget connects. */
val LIVE_LEAD: Duration = Duration.ofMinutes(5)

/** How long after a session's planned end the widget stays connected at most; red flags run long, and the feed says when it is really over. */
val LIVE_OVERRUN: Duration = Duration.ofHours(3)

/** The session whose live window [now] is in, the latest if two overlap (a long first practice and the second). */
fun liveWindowSession(races: List<F1Race>, now: Instant): F1Session? =
    races.asSequence().flatMap { it.sessions }.lastOrNull { !now.isBefore(it.start.minus(LIVE_LEAD)) && now.isBefore(it.end.plus(LIVE_OVERRUN)) }

/** Whether [saved] is older than the last session to have ended, so its result is still to be fetched (the widget was not on screen during it). */
fun needsCatchUp(saved: LiveSession?, races: List<F1Race>, now: Instant): Boolean {
    if (saved?.start == null) return true
    val last = races.asSequence().flatMap { it.sessions }.lastOrNull { !it.end.isAfter(now) } ?: return false
    return saved.start.isBefore(last.start.minus(Duration.ofHours(1)))
}

/** How long before the next session the race-weekend widget turns from a session's top 3 back to its countdown. */
val TOP_THREE_UNTIL: Duration = Duration.ofHours(1)

/** How far a result's start may be from the calendar's time for that session and still be taken as its result. */
private val SAME_SESSION: Duration = Duration.ofMinutes(90)

/** The last session's top 3 for the race-weekend widget: [session] of [race], and the session after it, if any, of [nextRace]. */
data class SessionTop(val race: F1Race, val session: F1Session, val rows: List<LiveRow>, val nextRace: F1Race?, val next: F1Session?)

/**
 * The top 3 of the session that started last, from [result], for as long as the race-weekend widget
 * shows it: from the session's end until an hour before the next one, or after a race until a day
 * before the next weekend, as the podium does. Null while a session is on, and when [result] is not
 * that session's (an older one, while the newer result is still to come).
 */
fun sessionTop(races: List<F1Race>, result: LiveSession?, now: Instant): SessionTop? {
    val start = result?.start ?: return null
    if (!result.finished || result.rows.isEmpty()) return null
    val sessions = races.flatMap { race -> race.sessions.map { race to it } }
    val (race, session) = sessions.lastOrNull { !it.second.start.isAfter(now) } ?: return null
    // The result is this session's and finished: the session is over, whatever slot the calendar gave it.
    if (Duration.between(start, session.start).abs() > SAME_SESSION) return null
    val after = sessions.firstOrNull { it.second.start.isAfter(now) }
    if (after != null) {
        val lead = if (after.first == race) TOP_THREE_UNTIL else UPCOMING_LEAD
        if (!now.isBefore(after.second.start.minus(lead))) return null
    }
    return SessionTop(race, session, result.rows.take(3), after?.first, after?.second)
}

/** Whether [result] is the finished classification of the calendar's [session]: then it is over, whatever slot the calendar gave it. */
fun endedBy(result: LiveSession?, session: F1Session): Boolean {
    val start = result?.start ?: return false
    return result.finished && Duration.between(start, session.start).abs() <= SAME_SESSION
}

/** The weekend in [races] that [session] belongs to, by when it started; null if the calendar does not list it. */
fun raceOf(races: List<F1Race>, session: LiveSession): F1Race? {
    val start = session.start ?: return null
    return races.firstOrNull { race -> race.sessions.any { Duration.between(it.start, start).abs() <= SAME_SESSION } }
}

/** The session that ended last by [now], or null if none has. */
internal fun lastEnded(races: List<F1Race>, now: Instant): F1Session? = races.asSequence().flatMap { it.sessions }.lastOrNull { !it.end.isAfter(now) }

/** What the feed says about the calendar's session [session]: [live] is the feed's own view of it. */
data class FeedStatus(val session: F1Session, val phase: LivePhase, val live: LiveSession)

/**
 * The calendar session the feed is following now and where it stands, so a widget that knows only
 * the calendar can say "delayed" or "red flag", and stay live past the slot the calendar gave the
 * session. Null when the feed is following nothing, or something the calendar does not list.
 */
fun feedStatus(races: List<F1Race>, state: F1LiveState, now: Instant): FeedStatus? {
    val live = (state as? F1LiveState.Live)?.session ?: return null
    val start = live.start ?: return null
    // A connection lost and never back, past the session's window, says nothing about now.
    if (live.signalLost && liveWindowSession(races, now) == null) return null
    val session = races.asSequence().flatMap { it.sessions }.minByOrNull { Duration.between(it.start, start).abs() } ?: return null
    if (Duration.between(session.start, start).abs() > SAME_SESSION) return null
    return FeedStatus(session, live.phase(now), live)
}

/**
 * [view] as the feed sees the weekend: while it says a session is on, delayed or stopped, that
 * session is the live one whatever slot the calendar gave it (a delayed sprint outlives its hour).
 */
fun weekendViewWithFeed(view: WeekendView, races: List<F1Race>, fed: FeedStatus?): WeekendView {
    if (fed == null || fed.phase == LivePhase.PreStart) return view
    val race = races.firstOrNull { r -> r.sessions.any { it == fed.session } } ?: return view
    return WeekendView.Upcoming(race, fed.session, race.sessions.firstOrNull { it.start.isAfter(fed.session.start) }, fed)
}

/** The race control news worth showing at [now]: the latest, if it is fresh. */
fun LiveSession.freshEvent(now: Instant, within: Duration = EVENT_FRESH): LiveEvent? =
    events.lastOrNull()?.takeIf { !it.at.isAfter(now.plusSeconds(60)) && Duration.between(it.at, now) <= within }

/** How long a piece of news stays on a widget. */
val EVENT_FRESH: Duration = Duration.ofSeconds(90)

/**
 * What the feed has said lately, each state with when it came, so a widget held back to match the TV
 * can start from what the TV is showing rather than from what the feed says now. Kept for the longest
 * delay that can be set, and the state before that, which is still what showed at the far end of it.
 */
class LiveHistory(private val keepMs: Long = (MAX_BROADCAST_DELAY + 10) * 1000L) {
    private class Said(val seq: Long, val at: Long, val state: F1LiveState)

    private val said = ArrayDeque<Said>()
    private var next = 0L

    @Synchronized
    fun record(state: F1LiveState, at: Long) {
        said.addLast(Said(next++, at, state))
        while (said.size > 1 && said[1].at <= at - keepMs) said.removeFirst()
    }

    /** The last state to have come by [at], and its place in the history; null when none had. */
    @Synchronized
    internal fun lastBy(at: Long): Pair<Long, F1LiveState>? = said.lastOrNull { it.at <= at }?.let { it.seq to it.state }

    /** The oldest state kept. */
    @Synchronized
    internal fun oldest(): F1LiveState? = said.firstOrNull()?.state

    /** The first state after place [seq]: its place, when it came, and the state. */
    @Synchronized
    internal fun after(seq: Long): Triple<Long, Long, F1LiveState>? = said.firstOrNull { it.seq > seq }?.let { Triple(it.seq, it.at, it.state) }
}

/**
 * The states of [history] as a TV picture [delayMs] behind the feed shows them: first what the feed
 * said [delayMs] ago, then each later state [delayMs] after it came, in order. Nothing the feed says
 * shows before the TV has had time to show it, whenever the widget starts reading, so a flag never
 * comes on the widget first. Before anything that old is known (the app has only just started), what
 * the feed said before the session (the last result) stands in, or nothing; never a live state.
 * Collecting this keeps the feed itself running. With no delay, the flow itself.
 */
fun Flow<F1LiveState>.heldBack(delayMs: Long, history: LiveHistory, clock: () -> Long = System::currentTimeMillis): Flow<F1LiveState> =
    if (delayMs <= 0) this else channelFlow {
        // Every new state wakes the loop below; the states themselves are read from the history, where none is lost to conflation.
        val news = Channel<Unit>(Channel.CONFLATED)
        launch { collect { news.trySend(Unit) } }
        val start = history.lastBy(clock() - delayMs)
        var place = start?.first ?: -1L
        var shown = start?.second ?: history.oldest()?.takeIf { it !is F1LiveState.Live } ?: F1LiveState.Waiting
        send(shown)
        while (true) {
            val (seq, at, state) = history.after(place) ?: run {
                news.receive()
                null
            } ?: continue
            val wait = at + delayMs - clock()
            if (wait > 0) delay(wait)
            place = seq
            if (state !== shown) {
                shown = state
                send(state)
            }
        }
    }

/**
 * Live timing for the session on now, and the result of the last one. Connects only from just before
 * a session starts until the feed says it is over, then saves the classification, disconnects
 * completely and shows that result until the next session starts. While only the calendar-based
 * widgets are on screen it subscribes to the few topics they need; while the live widget is on screen
 * [updates]'s `detail` is true and it takes the rest. When the widget missed a session, its result is
 * fetched once afterwards: from the feed, which keeps it until the next session, or failing that from
 * OpenF1. Runs only while an F1 widget is on screen.
 */
class F1LiveRepository(
    private val prefs: AppPrefs,
    private val source: LiveTimingSource,
    private val http: Http,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** What one run of [updates] has seen of the feed, kept across reconnects so a dropped connection can show the last thing it said. */
    private class Seen {
        @Volatile var at: Instant? = null
        @Volatile var shown: LiveSession? = null
    }

    private val seen = Seen()

    private val troubleNow = MutableStateFlow<LiveTrouble?>(null)

    /** Why the last try to reach live timing failed; null once the feed says anything. */
    val trouble: StateFlow<LiveTrouble?> = troubleNow

    /**
     * The outline of the circuit of the session being followed, from MultiViewer by the feed's own
     * number for it, so it is had even while OpenF1 is closed during a session. Kept for as long as
     * the app runs, which is the weekend; tried again a while after a failure.
     */
    private class Outline {
        @Volatile var circuit: Int? = null
        @Volatile var track: F1Track? = null
        @Volatile var tried: Int? = null
        @Volatile var triedAt = Long.MIN_VALUE / 2
    }

    private val outline = Outline()

    private sealed interface Followed {
        /** The session is over (the classification as it stands, with no rows when only the few topics were followed), or null when the window closed first. */
        data class Over(val session: LiveSession?) : Followed
        /** The widgets on screen now want other topics than the ones subscribed. */
        data object Reconnect : Followed
    }

    fun updates(calendar: StateFlow<F1State>, detail: StateFlow<Boolean> = MutableStateFlow(true)): Flow<F1LiveState> = channelFlow {
        // The calendar says when sessions are; keep it fetched while this runs.
        launch { calendar.collect {} }
        var result = prefs.f1LiveResult?.let { runCatching { LiveSession.fromJson(it) }.getOrNull() }
        // The feed stops a few seconds after the last widget leaves and starts again when one returns:
        // a session on until then is still on, so what was last seen is what shows until the feed says more.
        val resumed = seen.shown?.takeIf { shown ->
            val races = when (val s = calendar.value) {
                is F1State.Ready -> s.data.races
                is F1State.Failed -> s.last?.races
                F1State.Loading -> null
            }
            val window = races?.let { liveWindowSession(it, Instant.ofEpochMilli(clock())) }
            window != null && sameSession(shown, window)
        }
        send(resumed?.let { F1LiveState.Live(it) } ?: result?.let { F1LiveState.Result(it) } ?: F1LiveState.Waiting)
        // When the result's outline was last looked for; it is looked for again a while after a miss.
        var outlineTriedAt = Long.MIN_VALUE / 2

        suspend fun keep(session: LiveSession) {
            // A finished result gives way only to a later finished one with its classification ("Finalised" after "Finished").
            if (!(session.key == result?.key && result?.finished == true) || session.finished && session.rows.isNotEmpty()) {
                outlineTriedAt = clock()
                result = withOutline(session)
                prefs.f1LiveResult = session.toJson()
            }
            send(F1LiveState.Result(result ?: session))
        }

        var done: Instant? = null
        var lastCatchUp = Long.MIN_VALUE / 2
        // A feed that keeps refusing is tried less and less often, up to every couple of minutes.
        var retry = RETRY_MS
        // A session missed whose result never turns up (cancelled, say) is given up on after a few tries.
        var missed: Instant? = null
        var missedTries = 0
        var gaveUpOn: Instant? = null
        // The classification at the flag is provisional: it is fetched once more a while later, penalties applied.
        var finalAt: Long? = null
        var finalKey: Int? = null
        while (true) {
            val now = Instant.ofEpochMilli(clock())
            val races = when (val s = calendar.value) {
                is F1State.Ready -> s.data.races
                is F1State.Failed -> s.last?.races
                F1State.Loading -> null
            }
            val window = races?.let { liveWindowSession(it, now) }
            if (races != null && window == null && seen.shown != null) {
                // The window closed with the connection still down: back to the last result, not a live state frozen in place.
                seen.shown = null
                send(result?.let { F1LiveState.Result(it) } ?: F1LiveState.Waiting)
            }
            if (races != null && window != null && window.start != done) {
                val heard = seen.at
                val outcome = runCatching { follow(races, window, detail, seen) }
                outcome.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                outcome.exceptionOrNull()?.let {
                    liveLog("connection lost: $it; trying again in ${retry / 1000} s")
                    troubleNow.value = if (it is java.net.UnknownHostException) LiveTrouble.NoDns else LiveTrouble.Unreachable
                }
                if (outcome.isFailure) {
                    // Dropped: say so over what was last seen, and try again.
                    seen.shown?.let { send(F1LiveState.Live(it.copy(signalAt = seen.at, signalLost = true))) }
                    if (seen.at != heard) retry = RETRY_MS
                    delay(retry)
                    retry = (retry * 2).coerceAtMost(MAX_RETRY_MS)
                    continue
                }
                retry = RETRY_MS
                when (val followed = outcome.getOrThrow()) {
                    Followed.Reconnect -> Unit
                    is Followed.Over -> {
                        seen.shown = null
                        val ended = followed.session
                        if (ended == null) {
                            // The window closed with no end from the feed: back to the last result.
                            send(result?.let { F1LiveState.Result(it) } ?: F1LiveState.Waiting)
                            done = window.start
                        } else {
                            if (ended.rows.isNotEmpty()) {
                                keep(ended)
                                if (ended.status != "Finalised") {
                                    finalAt = clock() + FINAL_AFTER_MS
                                    finalKey = ended.key
                                }
                            } else {
                                // Followed without the timing: the classification is fetched whole, at once.
                                send(result?.let { F1LiveState.Result(it) } ?: F1LiveState.Waiting)
                                lastCatchUp = Long.MIN_VALUE / 2
                            }
                            // The feed may still be showing the session before this one; look again shortly.
                            if (ended.start != null && Duration.between(ended.start, window.start).abs() < Duration.ofHours(3)) done = window.start
                            else delay(STALE_MS)
                        }
                    }
                }
                continue
            }
            // A result shown without its circuit's outline (it could not be had when the result came in) gets it once it can be.
            result?.takeIf { it.track == null && it.circuit != null && clock() - outlineTriedAt > OUTLINE_RETRY_MS }?.let { r ->
                outlineTriedAt = clock()
                val mapped = withOutline(r)
                if (mapped.track != null) {
                    result = mapped
                    prefs.f1LiveResult = mapped.toJson()
                    send(F1LiveState.Result(mapped))
                }
            }
            val last = races?.let { lastEnded(it, now)?.start }
            if ((races == null && result == null || races != null && needsCatchUp(result, races, now) && last != gaveUpOn) && clock() - lastCatchUp > CATCH_UP_MS) {
                lastCatchUp = clock()
                latestResult()?.let { keep(it) }
                if (races != null && last != null && needsCatchUp(result, races, now)) {
                    if (last != missed) {
                        missed = last
                        missedTries = 0
                    }
                    if (++missedTries >= CATCH_UP_TRIES) gaveUpOn = last
                }
            }
            val finalDue = finalAt
            if (finalDue != null && clock() >= finalDue) {
                finalAt = null
                latestResult()?.takeIf { it.key == finalKey }?.let { keep(it) }
            }
            // Looked at again in a minute, or as soon as the calendar changes: on starting it is still
            // loading for a moment, and a session on now should not wait a minute for it.
            val looked = calendar.value
            withTimeoutOrNull(CHECK_MS) { calendar.first { it !== looked } }
        }
    }.flowOn(io)

    /**
     * Follows the feed through the session of [window], putting the session on screen from before it
     * starts until the feed says it is over. The classification is built at most once a second, and
     * only after something shown has changed: the feed sends several messages a second, and a redraw
     * per message is work the eye cannot use. Throws when the connection fails. Leaving (cancelled,
     * or done) closes the connection.
     */
    private suspend fun ProducerScope<F1LiveState>.follow(races: List<F1Race>, window: F1Session, detail: StateFlow<Boolean>, seen: Seen): Followed {
        val full = detail.value
        val timing = LiveTiming()
        val began = clock()
        liveLog("following ${window.kind} of ${window.start}, ${if (full) "all" else "the few"} topics")
        val connection = source.open(if (full) LIVE_TOPICS else LITE_TOPICS)
        liveLog("connected in ${clock() - began} ms")
        var firstShown = true
        val poller = Executors.newSingleThreadExecutor()
        val changed = Channel<Unit>(Channel.CONFLATED)
        val builder = launch {
            for (ignored in changed) {
                timing.session()?.takeIf { !it.finished && sameSession(it, window) }?.let { session ->
                    val circuit = session.circuit
                    if (full && circuit != null && outline.circuit != circuit && (outline.tried != circuit || clock() - outline.triedAt > OUTLINE_RETRY_MS)) {
                        outline.tried = circuit
                        outline.triedAt = clock()
                        launch {
                            val season = (session.start ?: Instant.ofEpochMilli(clock())).atZone(ZoneOffset.UTC).year
                            fetchCircuit(http, circuit, season)?.let {
                                outline.track = it
                                outline.circuit = circuit
                                changed.trySend(Unit)
                            }
                        }
                    }
                    val shown = session.copy(signalAt = seen.at, track = outline.track?.takeIf { outline.circuit == circuit })
                    if (firstShown) {
                        firstShown = false
                        liveLog("first live session shown ${clock() - began} ms after starting to connect")
                    }
                    seen.shown = shown
                    send(F1LiveState.Live(shown))
                }
                delay(SHOW_EVERY_MS)
            }
        }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (liveWindowSession(races, Instant.ofEpochMilli(clock()))?.start != window.start) return Followed.Over(null)
                if (detail.value != full) return Followed.Reconnect
                val messages = connection.pollCancellable(poller)
                seen.at = Instant.ofEpochMilli(clock())
                troubleNow.value = null
                var news = false
                for (message in messages) if (timing.apply(message, seen.at ?: Instant.ofEpochMilli(clock()))) news = true
                if (!news) continue
                if (timing.finished()) return Followed.Over(timing.session())
                changed.trySend(Unit)
            }
        } finally {
            builder.cancel()
            connection.close()
            poller.shutdown()
        }
    }

    /** Whether [session] is the one [window] is about, rather than the one before it that the feed may still hold. */
    private fun sameSession(session: LiveSession, window: F1Session): Boolean =
        session.start != null && Duration.between(session.start, window.start).abs() <= SAME_SESSION

    /** A poll can wait a long time for data; on its own thread, so leaving closes the connection and cuts it short. */
    private suspend fun LiveConnection.pollCancellable(poller: ExecutorService): List<LiveMessage> =
        suspendCancellableCoroutine { continuation ->
            poller.execute {
                try {
                    continuation.resume(poll())
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
            continuation.invokeOnCancellation { close() }
        }

    /**
     * [session] with its circuit's outline: the one already fetched while it was followed live when it
     * is the same circuit, else fetched now. As it was when the outline cannot be had.
     */
    private fun withOutline(session: LiveSession): LiveSession {
        if (session.track != null) return session
        val circuit = session.circuit ?: return session
        outline.track?.takeIf { outline.circuit == circuit }?.let { return session.copy(track = it) }
        val season = (session.start ?: Instant.ofEpochMilli(clock())).atZone(ZoneOffset.UTC).year
        val fetched = runCatching { fetchCircuit(http, circuit, season) }.getOrNull() ?: return session
        outline.track = fetched
        outline.circuit = circuit
        return session.copy(track = fetched)
    }

    /** The last session's result: from the feed's snapshot between sessions, or else from OpenF1. */
    private fun latestResult(): LiveSession? =
        runCatching { snapshot() }.getOrNull()?.takeIf { it.finished && it.rows.isNotEmpty() }
            ?: runCatching { openF1Latest() }.getOrNull()

    private fun snapshot(): LiveSession? = source.open(LIVE_TOPICS).use { connection ->
        val timing = LiveTiming()
        repeat(3) {
            val messages = connection.poll()
            messages.forEach { timing.apply(it) }
            if (messages.any { it.full }) return timing.session()
        }
        null
    }

    private fun openF1Latest(): LiveSession? {
        fun get(path: String) = String(http.get("$OPENF1/$path"))
        val session = JSONArray(get("sessions?session_key=latest")).optJSONObject(0) ?: return null
        val key = session.getInt("session_key")
        val meeting = JSONArray(get("meetings?meeting_key=${session.getInt("meeting_key")}")).optJSONObject(0)?.optString("meeting_name").orEmpty()
        return parseOpenF1Result(session, meeting, get("session_result?session_key=$key"), get("drivers?session_key=$key"))
    }

    companion object {
        const val OPENF1 = "https://api.openf1.org/v1"
        const val CHECK_MS = 60_000L
        const val SHOW_EVERY_MS = 1_000L
        const val RETRY_MS = 15_000L
        const val MAX_RETRY_MS = 120_000L
        /** How many times a missed session's result is looked for before it is taken not to have happened. */
        const val CATCH_UP_TRIES = 3
        /** How long after the flag the final classification is fetched. */
        const val FINAL_AFTER_MS = 45 * 60_000L
        const val STALE_MS = 30_000L
        const val CATCH_UP_MS = 10 * 60_000L
        const val OUTLINE_RETRY_MS = 5 * 60_000L
    }
}

/** A finished session from OpenF1's session, results and drivers answers. Null when it has no results yet. */
internal fun parseOpenF1Result(session: JSONObject, meeting: String, results: String, drivers: String): LiveSession? {
    val people = JSONArray(drivers).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.associateBy { it.optInt("driver_number").toString() }
    val rows = JSONArray(results).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        .filter { it.optInt("position") > 0 }.sortedBy { it.optInt("position") }
    if (rows.isEmpty()) return null
    val race = session.optString("session_type") == "Race"

    /** A number, or the furthest part of qualifying reached ([q1, q2, q3]). */
    fun numberOf(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is JSONArray -> (value.length() - 1 downTo 0).firstNotNullOfOrNull { i -> (value.opt(i) as? Number)?.toDouble() }
        else -> null
    }
    val gaps = rows.map { numberOf(it.opt("gap_to_leader")) }
    val out = rows.mapIndexed { i, r ->
        val number = r.optInt("driver_number").toString()
        val person = people[number]
        val gapValue = gaps[i]
        val gap = when {
            i == 0 -> if (race) "Leader" else numberOf(r.opt("duration"))?.let(::lapTime).orEmpty()
            gapValue != null -> String.format(Locale.US, "+%.3f", gapValue)
            else -> (r.opt("gap_to_leader") as? String)?.replace("+", "")?.replace(Regex(" LAPS?"), "L").orEmpty()
        }
        val ahead = gaps.getOrNull(i - 1)
        val interval = when {
            i == 0 -> gap
            gapValue != null && ahead != null -> String.format(Locale.US, "+%.3f", gapValue - ahead)
            else -> gap
        }
        LiveRow(
            r.optInt("position"), number, person?.optString("name_acronym")?.takeIf { it.isNotBlank() } ?: number,
            person?.optString("team_colour")?.let(::hexColour), gap, interval,
            out = r.optBoolean("dnf") || r.optBoolean("dns") || r.optBoolean("dsq"),
        )
    }
    return LiveSession(
        key = session.getInt("session_key"),
        meeting = shortName(meeting),
        name = session.optString("session_name"),
        type = session.optString("session_type"),
        start = runCatching { OffsetDateTime.parse(session.getString("date_start")).toInstant() }.getOrNull(),
        status = "Finalised",
        finished = true,
        rows = out,
        // OpenF1 numbers circuits as F1's own feed does, which is what MultiViewer files outlines under.
        circuit = session.optInt("circuit_key").takeIf { it > 0 },
    )
}

/** 92.274 seconds to "1:32.274". */
internal fun lapTime(seconds: Double): String {
    val millis = Math.round(seconds * 1000)
    return String.format(Locale.US, "%d:%02d.%03d", millis / 60_000, millis / 1000 % 60, abs(millis % 1000))
}
