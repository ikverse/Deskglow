package com.ikverse.deskglow.widgets

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import com.ikverse.deskglow.data.Crossing
import com.ikverse.deskglow.data.EventKind
import com.ikverse.deskglow.data.F1Race
import com.ikverse.deskglow.data.F1Session
import com.ikverse.deskglow.data.F1Track
import com.ikverse.deskglow.data.LivePhase
import com.ikverse.deskglow.data.LiveTrouble
import com.ikverse.deskglow.data.LiveRow
import com.ikverse.deskglow.data.LiveSession
import com.ikverse.deskglow.data.countdownText
import com.ikverse.deskglow.data.gapText
import com.ikverse.deskglow.data.sectorOf
import com.ikverse.deskglow.data.timingPoints
import com.ikverse.deskglow.model.Settings
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/*
 * PitWall over a race weekend, live and between sessions, in one frame so nothing jumps as a session starts or
 * ends: the weekend's name and the clock along the top with the hero beside or under them (the lap, the time
 * left and the flag while a session runs; the next session and the time to it between sessions); a bar of the
 * weekend's sessions; the track, the same size and place throughout; the order (or the last result) in two
 * columns; and under the order, lined up with it, race control's latest or a couple of facts about the session.
 */

/** How the weekend's sessions read on the bar. */
private fun barName(kind: String, short: Boolean) = when (kind) {
    "Sprint Quali" -> if (short) "SQ" else "Sprint quali"
    "Qualifying" -> if (short) "Q" else "Qualifying"
    else -> kind
}

/** A session's full name, as the top line gives it. */
internal fun sessionName(kind: String) = when (kind) {
    "FP1" -> "Practice 1"
    "FP2" -> "Practice 2"
    "FP3" -> "Practice 3"
    "Sprint Quali" -> "Sprint qualifying"
    else -> kind
}

private fun dayTime(at: Instant, h24: Boolean): String =
    at.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(if (h24) "EEE HH:mm" else "EEE h:mm a", Locale.US))

/** The calendar's session of [race] that [session] is: the one that started nearest it. */
private fun sessionOf(race: F1Race?, session: LiveSession): F1Session? {
    val start = session.start ?: return null
    return race?.sessions?.minByOrNull { Duration.between(it.start, start).abs() }?.takeIf { Duration.between(it.start, start).abs() <= Duration.ofMinutes(90) }
}

/**
 * PitWall while a session runs ([live]), or between a weekend's sessions, when [session] is the last one's result
 * and [next] the session to come. [race] is the weekend, for the bar of its sessions.
 */
@Composable
internal fun PitWallWeekendFace(
    look: PitLook, session: LiveSession, live: Boolean, now: Instant, track: F1Track?, race: F1Race?, next: F1Session?,
    crossings: Map<String, List<Crossing>> = session.crossings,
) {
    val u = look.u
    val s = look.settings
    val followed = followedRow(session, look.driver, look.team)?.code.orEmpty()
    val phase = session.phase(now)
    val board = Board(mapSettings(look), session, live, phase, now, look.h24, look.driver, look.team, followed, null, null, track, crossings)
    val dimmed = if (session.signalLost && live) Modifier.alpha(0.55f) else Modifier
    // Live, the session after the weekend's name; between sessions the hero says what is next, so the name stands alone.
    val title = if (live) sessionOf(race, session)?.let { sessionName(it.kind) } ?: session.name else ""
    val current = if (live) sessionOf(race, session) else next
    val bar = race?.takeIf { s[PitWallWidget.WEEKEND_BAR] }
    val trackShare = when (s[PitWallWidget.TRACK_SIZE]) { "small" -> 0.75f; "large" -> 1.3f; else -> 1f }
    if (look.landscape) {
        Column(Modifier.fillMaxSize().then(dimmed)) {
            Row(Modifier.fillMaxWidth().height(pxToDp(u * 44f)), verticalAlignment = Alignment.CenterVertically) {
                WeekendTitle(race?.name ?: session.meeting, title, look, u * 20f)
                Spacer(Modifier.width(pxToDp(u * 22f)))
                Box(Modifier.weight(1f)) { Hero(board, look, next, now, inline = true) }
                Clock(look)
            }
            if (bar != null) WeekendBar(bar, current, live, look, short = false, nextAt = next?.takeIf { !live })
            Row(Modifier.fillMaxWidth().weight(1f).padding(top = pxToDp(u * 14f))) {
                MapBox(board, look, Modifier.fillMaxHeight().width(pxToDp(u * 230f * trackShare)))
                Spacer(Modifier.width(pxToDp(u * 24f)))
                Lower(board, look, next, Modifier.weight(1f).fillMaxHeight())
            }
        }
    } else {
        Column(Modifier.fillMaxSize().then(dimmed)) {
            Row(Modifier.fillMaxWidth().height(pxToDp(u * 40f)), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { WeekendTitle(race?.name ?: session.meeting, title, look, u * 18f) }
                Clock(look)
            }
            Spacer(Modifier.height(pxToDp(u * 8f)))
            Hero(board, look, next, now, inline = false)
            if (bar != null) WeekendBar(bar, current, live, look, short = true, nextAt = null)
            // Upright the order and what is under it take the height they need, and the track the rest; a smaller
            // track size leaves it more room at the sides.
            MapBox(board, look, Modifier.fillMaxWidth().weight(1f).padding(vertical = pxToDp(u * 12f), horizontal = pxToDp(u * 60f * (1.3f - trackShare).coerceAtLeast(0f))))
            Lower(board, look, next, Modifier.fillMaxWidth().height(pxToDp(lowerNeeds(board, look))))
        }
    }
}

/**
 * A session on by the calendar whose live timing has not come through yet: the weekend, the session and the
 * circuit, and that it is connecting, rather than the session before's result as if nothing were on.
 */
@Composable
internal fun PitWallConnectingFace(look: PitLook, meeting: String, session: String, track: F1Track?, trouble: LiveTrouble? = null) {
    val u = look.u
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { WeekendTitle(meeting, session, look, u * 18f) }
            Clock(look)
        }
        // A connection that keeps failing says why, so it does not look like a screen stuck connecting.
        val (headline, hint) = when (trouble) {
            null -> "Connecting to live timing…" to null
            LiveTrouble.NoDns -> "No network — can't look up live timing" to "Check DNS / VPN · retrying"
            LiveTrouble.Unreachable -> "Can't reach live timing" to "retrying"
        }
        Text(
            headline, color = look.colour, fontSize = pxToSp(u * 22f), fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.height(pxToDp(u * 36f)).wrapContentHeight(),
        )
        if (hint != null) Text(hint, color = Muted, fontSize = pxToSp(u * 14f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (track != null) {
            Box(Modifier.fillMaxWidth().weight(1f).padding(vertical = pxToDp(u * 12f))) {
                DrawnOutline(track, look.colour.copy(alpha = 0.28f), false, Modifier.fillMaxSize(), strokeShare = 0.03f)
            }
        }
    }
}

/** The time of day, top right on every PitWall screen, unless the clock is switched off. */
@Composable
internal fun Clock(look: PitLook, modifier: Modifier = Modifier) {
    val size = when (look.settings[PitWallWidget.CLOCK]) { "off" -> return; "small" -> 0.75f; else -> 1f }
    Text(
        look.clock, color = look.colour, fontSize = pxToSp(look.u * (if (look.landscape) 32f else 28f) * size), fontWeight = FontWeight.SemiBold,
        maxLines = 1, softWrap = false, modifier = modifier,
    )
}

/** "Qatar GP · Race": the place in white, "GP" in the accent colour (F1 red unless changed), the session after it in grey. */
@Composable
private fun WeekendTitle(meeting: String, session: String, look: PitLook, px: Float) {
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, fontSize = pxToSp(px))) {
                // The place in white, and "GP" after it in the accent colour; a name without it is all white.
                val name = meeting.removeSuffix(" GP")
                withStyle(SpanStyle(color = look.colour)) { append(name) }
                if (name != meeting) withStyle(SpanStyle(color = look.accent)) { append(" GP") }
            }
            if (session.isNotEmpty()) withStyle(SpanStyle(color = Muted, fontSize = pxToSp(px * 0.8f))) { append(if (meeting.isEmpty()) session else " · $session") }
        },
        maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false,
    )
}

/**
 * The hero: while a session runs, the lap ("Lap 34 / 57") or the time left ("Q2 · 6:59 left") large with the
 * flag in a pill; between sessions, the next session and the time to it (or its start time, as set). [inline]
 * on one line beside the title (on its side); upright, under it.
 */
@Composable
private fun Hero(b: Board, look: PitLook, next: F1Session?, now: Instant, inline: Boolean) {
    val u = look.u
    if (b.live) {
        val progress = if (b.started) sessionProgress(b.session, now) else ""
        val (lead, rest) = when {
            " left" in progress -> progress.substringBefore(" left") to "left"
            '/' in progress -> progress.substringBefore('/') to "/ " + progress.substringAfter('/')
            else -> progress to ""
        }
        Row(Modifier.fillMaxWidth().height(pxToDp(u * 44f)), verticalAlignment = Alignment.CenterVertically) {
            if (lead.isNotEmpty()) {
                // The lap rolls over as it changes; a clock counting down each second just ticks, as rolling it would
                // redraw the screen for a quarter of every second, between the frames the cars on the map need.
                RollingText(lead, look.colour, u * 34f, look.animate && b.session.isRace, weight = FontWeight.SemiBold)
                if (rest.isNotEmpty()) {
                    Spacer(Modifier.width(pxToDp(u * 8f)))
                    Text(rest, color = Muted, fontSize = pxToSp(u * 18f), maxLines = 1, softWrap = false)
                }
                Spacer(Modifier.width(pxToDp(u * 16f)))
            }
            StatusPill(b.status.label, b.status.shade, u * 15f, look.animate)
        }
        return
    }
    val countdownFirst = look.settings[PitWallWidget.COUNTDOWN] != "start"
    if (next == null) {
        Row(Modifier.fillMaxWidth().height(pxToDp(u * 44f)), verticalAlignment = Alignment.CenterVertically) {
            Text("${sessionName(b.session.name)} · result", color = look.colour, fontSize = pxToSp(u * 24f), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(pxToDp(u * 14f)))
            StatusPill(b.status.label, b.status.shade, u * 14f, look.animate)
        }
        return
    }
    val name = sessionName(next.kind)
    val big = if (countdownFirst) "in ${countdownText(now, next.start)}" else timeText(next.start, look.h24)
    val small = if (countdownFirst) startText(next.start, now, look.h24) else "in ${countdownText(now, next.start)}"
    if (inline) {
        Row(Modifier.fillMaxWidth().height(pxToDp(u * 44f)), verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = look.colour, fontSize = pxToSp(u * 24f), fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            Spacer(Modifier.width(pxToDp(u * 16f)))
            RollingText(big, look.colour, u * 36f, look.animate, weight = FontWeight.SemiBold)
            Spacer(Modifier.width(pxToDp(u * 14f)))
            Text(small, color = Muted, fontSize = pxToSp(u * 16f), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Text(name, color = look.colour, fontSize = pxToSp(u * 22f), fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false, modifier = Modifier.weight(1f))
                Text(small, color = Muted, fontSize = pxToSp(u * 15f), maxLines = 1, softWrap = false)
            }
            RollingText(big, look.colour, u * 36f, look.animate, weight = FontWeight.SemiBold, modifier = Modifier.height(pxToDp(u * 46f)).wrapContentHeight())
        }
    }
}

/** "today 20:00", or a day name when it is not today. */
private fun startText(at: Instant, now: Instant, h24: Boolean): String {
    val zone = ZoneId.systemDefault()
    return if (at.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate()) "today ${timeText(at, h24)}" else dayTime(at, h24)
}

/**
 * The weekend's sessions as a bar: those run in grey, [current] in the accent colour ("live" while it runs), those
 * to come dark. On its side the race's day and time sit at the end until the race is on.
 */
@Composable
private fun WeekendBar(race: F1Race, current: F1Session?, live: Boolean, look: PitLook, short: Boolean, nextAt: F1Session?) {
    val u = look.u
    val index = race.sessions.indexOf(current).let { if (it < 0) race.sessions.indexOfLast { s -> s.end.isBefore(Instant.now()) } + 1 else it }
    Row(Modifier.fillMaxWidth().padding(top = pxToDp(u * 10f))) {
        race.sessions.forEachIndexed { i, session ->
            if (i > 0) Spacer(Modifier.width(pxToDp(u * 6f)))
            val shade = when {
                i < index -> Color(0xFF5F5E5A)
                i == index -> look.accent
                else -> WidgetPalette.Track
            }
            val last = i == race.sessions.lastIndex
            var label = barName(session.kind, short)
            if (i == index && live) label += " · live"
            else if (last && !short && nextAt != null && i != index) label += " · ${dayTime(session.start, look.h24)}"
            Column(Modifier.weight(1f), horizontalAlignment = if (last) Alignment.End else Alignment.Start) {
                Box(Modifier.fillMaxWidth().height(pxToDp(u * 4f)).background(shade, RoundedCornerShape(pxToDp(u * 2f))))
                Text(
                    label, color = if (i == index) look.accent else Muted, fontSize = pxToSp(u * 12f), maxLines = 1, softWrap = false,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = pxToDp(u * 3f)),
                )
            }
        }
    }
}

/** The track map's choices, which it reads as the live-session widget's settings. */
private fun mapSettings(look: PitLook): Settings = Settings()
    .with(Common.COLOUR, look.colourArgb)
    .with(F1LiveWidget.ACCENT, look.accentArgb)
    .with(F1LiveWidget.TRACK_LABELS, look.settings[PitWallWidget.CAR_NAMES])
    .with(F1LiveWidget.TRACK_HIGHLIGHT, "driver")
    .with(F1LiveWidget.START_LINE, true)
    .with(F1LiveWidget.CORNERS, look.settings[PitWallWidget.CORNERS])
    .with(F1LiveWidget.TRACK_TAILS, look.settings[PitWallWidget.TAILS])
    .with(F1LiveWidget.CAR_SIZE, look.settings[PitWallWidget.CAR_SIZE])
    // The flag's colour is drawn under the map's line by FlagTrack, which runs it round the circuit as it comes out.
    .with(F1LiveWidget.TRACK_FLAG, false)
    .with(F1LiveWidget.NAMES, "code")

/** The map, as drawn (not turned, so it is the same between sessions and live), over the flag's colour on the circuit. */
@Composable
private fun MapBox(b: Board, look: PitLook, modifier: Modifier) {
    val u = look.u
    Box(modifier) {
        // A plain ring stands in only while a live session's outline is on its way, so the cars can still be seen going round.
        val track = b.track ?: F1Track.ring().takeIf { b.live }
        if (track == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No circuit map", color = Muted, fontSize = pxToSp(u * 12f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            return@Box
        }
        // With the sectors known, a yellow lights only the sectors it is out in; without them, the whole track as before.
        val yellows = if (b.live && track.sectors.isNotEmpty()) b.session.sectorFlags else emptyMap()
        val sectorYellow = yellows.isNotEmpty() && b.phase == LivePhase.Running
        val whole = look.settings[PitWallWidget.FLAG_TRACK]
        FlagTrack(
            track, b.status.shade.takeIf { b.live && b.status.filled && !sectorYellow && whole }, look.colour.copy(alpha = 0.85f),
            sectors = track.sectors, lit = yellows, marks = look.settings[PitWallWidget.SECTOR_MARKS],
            pulse = b.phase == LivePhase.Red || b.phase == LivePhase.SafetyCar, finish = b.session.finished, enter = look.entered,
            animate = look.animate,
            // Drawn into a layer of its own, redrawn only as a flag changes, not on every frame the cars move.
            modifier = Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
        )
        TrackMap(b, track, Modifier.fillMaxSize(), u * 18f)
    }
}

/** How many race control lines and of which kinds, as set. */
private fun raceControlShown(look: PitLook, b: Board) = b.session.events.reversed().distinctBy { it.at to it.text }.filter { e ->
    when (look.settings[PitWallWidget.RC_FILTER]) {
        "flags" -> e.kind == EventKind.Flag || e.kind == EventKind.Red
        "flagsPenalties" -> e.kind == EventKind.Flag || e.kind == EventKind.Red || e.kind == EventKind.Penalty
        else -> true
    }
}.take(look.settings[PitWallWidget.RC_LINES].toIntOrNull()?.coerceIn(1, 3) ?: 2)

/** The order's rows in each of its two columns, as set. */
private fun perColumn(look: PitLook) = ((look.settings[PitWallWidget.CARS].toIntOrNull()?.coerceIn(4, 20) ?: 10) + 1) / 2

/** The height of what goes under the order: race control's lines while live, the facts between sessions. */
private fun underOrder(b: Board, look: PitLook): Float {
    val u = look.u
    return when {
        b.live -> u * (22f + 26f * raceControlShown(look, b).size.coerceAtLeast(1))
        look.settings[PitWallWidget.FACTS] && factsOf(b.session).isNotEmpty() -> u * 56f
        else -> 0f
    }
}

/** All the height [Lower] takes at its fullest: the heading, the rows and what goes under them. */
private fun lowerNeeds(b: Board, look: PitLook): Float {
    val u = look.u
    val under = underOrder(b, look)
    return u * 22f + perColumn(look) * u * 34f + (if (under > 0f) u * 18f else 0f) + under
}

/**
 * Beside or under the track: the order (or the last result) in two columns, and under it, lined up with it, race
 * control's latest while a session runs or two facts about the session between sessions.
 */
@Composable
private fun Lower(b: Board, look: PitLook, next: F1Session?, modifier: Modifier) {
    val u = look.u
    val s = look.settings
    val events = if (b.live) raceControlShown(look, b) else emptyList()
    val facts = if (!b.live && s[PitWallWidget.FACTS]) factsOf(b.session) else emptyList()
    val lowerHeight = underOrder(b, look)
    BoxWithConstraints(modifier) {
        val perColumn = perColumn(look)
        val label = u * 22f
        val gap = if (lowerHeight > 0f) u * 14f else 0f
        val row = min(u * 34f, (constraints.maxHeight - label - lowerHeight - gap) / perColumn).coerceAtLeast(u * 14f)
        Column(Modifier.fillMaxSize()) {
            val heading = when {
                !b.live -> "${sessionName(b.session.name)} · result"
                b.session.type == "Practice" -> "Fastest laps"
                else -> "Order"
            }
            Text(heading, color = Muted, fontSize = pxToSp(u * 14f), maxLines = 1, modifier = Modifier.height(pxToDp(label)))
            val shown = b.session.rows.take(perColumn * 2)
            val tyres = s[PitWallWidget.TYRES] != "none" && shown.any { it.tyre != null }
            Row(Modifier.fillMaxWidth()) {
                listOf(shown.take(perColumn), shown.drop(perColumn)).forEachIndexed { c, rows ->
                    if (c == 1) Spacer(Modifier.width(pxToDp(u * 18f)))
                    Column(Modifier.weight(1f)) {
                        rows.forEach { r -> key(r.number.ifEmpty { r.code }) { OrderRow(r, b, look, row, tyres) } }
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            if (b.live) RaceControl(b, look, events)
            else if (facts.isNotEmpty()) {
                Row(Modifier.fillMaxWidth()) {
                    facts.forEachIndexed { i, (what, value) ->
                        if (i == 1) Spacer(Modifier.width(pxToDp(u * 18f)))
                        Column(Modifier.weight(1f)) {
                            Text(what, color = Muted, fontSize = pxToSp(u * 14f), maxLines = 1)
                            Text(value, color = look.colour, fontSize = pxToSp(u * 21f), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Two facts about a finished session: after practice the fastest lap and who ran most; after qualifying the
 * pole and the gap from first to second; after a race or sprint the fastest lap and who gained most places.
 */
internal fun factsOf(session: LiveSession): List<Pair<String, String>> {
    val rows = session.rows
    return when (session.type) {
        "Qualifying" -> listOfNotNull(
            rows.firstOrNull()?.let { "Pole" to "${it.code} ${it.bestLap}".trim() },
            rows.getOrNull(1)?.gap?.takeIf { it.isNotEmpty() }?.let { "First to second" to gapText(it) },
        )
        "Race" -> listOfNotNull(
            rows.firstOrNull { it.fastest }?.let { "Fastest lap" to "${it.code} ${it.bestLap}".trim() },
            rows.mapNotNull { r -> r.gained?.takeIf { it > 0 }?.let { r to it } }.maxByOrNull { it.second }?.let { (r, n) -> "Most places gained" to "${r.code} ▲$n" },
        )
        else -> listOfNotNull(
            rows.filter { it.bestMs != null }.minByOrNull { it.bestMs!! }?.let { "Fastest lap" to "${it.code} ${it.bestLap}" },
            rows.filter { (it.laps ?: 0) > 0 }.maxByOrNull { it.laps!! }?.let { "Most laps" to "${it.code} · ${it.laps}" },
        )
    }
}

@Composable
private fun OrderRow(r: LiveRow, b: Board, look: PitLook, row: Float, tyres: Boolean) {
    val px = row * 0.56f
    val s = look.settings
    val me = b.followed.isNotEmpty() && r.code == b.followed
    val gone = r.out || r.knockedOut
    // What stands where the gap does: 2 out, 1 in the pits, 0 the gap itself. Only a change of kind fades over; the gap just ticks.
    val kind = if (r.out) 2 else if (r.inPit && b.live) 1 else 0
    val race = b.session.isRace
    val gap = if (race && s[PitWallWidget.GAP] == "ahead" && r.position > 1) r.interval else r.gap
    // In qualifying, a dashed line under the last car going through to the next part.
    val cut = b.live && b.session.cutoff == r.position
    val cutColour = Loss
    Row(
        Modifier.fillMaxWidth().height(pxToDp(row)).then(rowPulse(r.position, r.fastest && race && b.live, look.animate))
            .then(
                if (cut) Modifier.drawBehind {
                    drawLine(cutColour, Offset(0f, size.height - 1f), Offset(size.width, size.height - 1f), strokeWidth = (row * 0.05f).coerceAtLeast(1.5f), pathEffect = PathEffect.dashPathEffect(floatArrayOf(row * 0.18f, row * 0.14f)))
                } else Modifier,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "${r.position}", color = Muted, fontSize = pxToSp(px * 0.85f), maxLines = 1, softWrap = false, textAlign = TextAlign.End,
            modifier = Modifier.width(pxToDp(px * 1.5f)),
        )
        Spacer(Modifier.width(pxToDp(px * 0.5f)))
        TeamBar(r.teamColour, gone, px * 0.22f, px)
        Spacer(Modifier.width(pxToDp(px * 0.5f)))
        Text(
            r.code, color = (if (me) look.accent else look.colour).let { if (gone) it.copy(alpha = 0.5f) else it }, fontSize = pxToSp(px),
            fontWeight = if (me) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, softWrap = false,
        )
        val gained = r.gained
        if (race && s[PitWallWidget.GAINED] && b.started && gained != null && gained != 0) {
            Spacer(Modifier.width(pxToDp(px * 0.3f)))
            Text((if (gained > 0) "▲" else "▼") + abs(gained), color = if (gained > 0) Gain else Loss, fontSize = pxToSp(px * 0.62f), maxLines = 1, softWrap = false)
        }
        Spacer(Modifier.weight(1f))
        AnimatedContent(kind, transitionSpec = { pitFade(look.animate, 250) }, label = "gap") { k ->
            Text(
                when (k) { 2 -> "OUT"; 1 -> "PIT"; else -> gapText(gap) }, color = if (k == 1) Amber else Muted, fontSize = pxToSp(px * 0.85f),
                maxLines = 1, softWrap = false,
            )
        }
        if (tyres) {
            Spacer(Modifier.width(pxToDp(px * 0.5f)))
            Box(Modifier.width(pxToDp(px * 1.2f)), contentAlignment = Alignment.Center) {
                // A new set fades in over the old one.
                AnimatedContent(r.tyre, transitionSpec = { pitFade(look.animate, 300) }, label = "tyre") { t -> if (t != null) TyreMark(t, false, px * 0.8f) }
            }
            if (s[PitWallWidget.TYRES] == "laps") {
                Text(
                    r.tyreLaps?.toString().orEmpty(), color = Muted, fontSize = pxToSp(px * 0.62f), maxLines = 1, softWrap = false,
                    textAlign = TextAlign.End, modifier = Modifier.width(pxToDp(px * 1.1f)),
                )
            }
        }
    }
}

private val SECTOR_IN = Regex("""sector (\d+)""")

/** Race control's latest, newest first, drivers by their codes, as many lines and of the kinds set. */
@Composable
private fun RaceControl(b: Board, look: PitLook, events: List<com.ikverse.deskglow.data.LiveEvent>) {
    val u = look.u
    val track = b.track
    // A yellow race control gave no cause for: the car stopped in that sector, if one is.
    val points = remember(b.crossings, track) {
        val of = b.crossings.values.firstNotNullOfOrNull { it.lastOrNull()?.of } ?: 0
        if (of > 1) timingPoints(b.crossings, of, track) else null
    }
    fun withCause(text: String): String {
        if ('[' in text || track == null || points == null) return text
        val sector = SECTOR_IN.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return text
        val stopped = b.session.rows.firstOrNull { r -> r.out && !r.retired && b.crossings[r.number]?.let { sectorOf(track, it, points) } == sector }
        return stopped?.let { "$text · [${it.code}]" } ?: text
    }
    Column(Modifier.fillMaxWidth()) {
        Text("Race control", color = Muted, fontSize = pxToSp(u * 14f), maxLines = 1, modifier = Modifier.height(pxToDp(u * 22f)))
        if (events.isEmpty()) Text("Nothing yet", color = Muted, fontSize = pxToSp(u * 17f), maxLines = 1, modifier = Modifier.height(pxToDp(u * 26f)))
        events.forEachIndexed { i, e ->
            key(e.at.toEpochMilli(), e.text) {
                Text(
                    namedNews(withCause(e.text), "code", b.session.rows), color = if (i == 0) look.colour else Muted, fontSize = pxToSp(u * 17f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().height(pxToDp(u * 26f)),
                )
            }
        }
    }
}
