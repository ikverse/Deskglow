package com.ikverse.deskglow.widgets

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ikverse.deskglow.data.F1Data
import com.ikverse.deskglow.data.F1State
import com.ikverse.deskglow.data.LocalBroadcastDelay
import com.ikverse.deskglow.data.LocalF1Favourite
import com.ikverse.deskglow.data.LocalFeeds
import com.ikverse.deskglow.data.countdownText
import com.ikverse.deskglow.data.heldBack
import com.ikverse.deskglow.data.raceOf
import com.ikverse.deskglow.model.ColourKey
import com.ikverse.deskglow.model.FlagKey
import com.ikverse.deskglow.model.IntKey
import com.ikverse.deskglow.model.Orientation
import com.ikverse.deskglow.model.Settings
import com.ikverse.deskglow.model.TextKey
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** What every PitWall screen draws with: [u] is pixels to a canvas unit, so sizes are the same in the editor as on the display. */
internal class PitLook(
    val u: Float,
    val colourArgb: Int,
    val accentArgb: Int,
    /** False in the editor, whose samples stand still. */
    val animate: Boolean,
    val h24: Boolean,
    /** The favourite driver (a code) and team (an id), or empty when none is to be lit. */
    val driver: String,
    val team: String,
    val rows: Int,
    val landscape: Boolean,
    /** The time of day as the clock shows it. */
    val clock: String,
    /** PitWall has turned to this screen from another since it came up, so the screen may make an entrance. */
    val entered: Boolean,
    val settings: Settings,
) {
    val colour = Color(colourArgb)
    val accent = Color(accentArgb)
}

/**
 * Formula 1 on the whole screen, changing with the calendar: a session live on the circuit's map with
 * the order and race control; the weekend between its sessions; the race to come and the tables
 * between weekends; and between seasons, the season gone by and the days to the next.
 */
object PitWallWidget : WidgetType {
    val ACCENT = ColourKey("accent", 0xFFE10600.toInt())
    val HIGHLIGHT = FlagKey("highlight", true)

    // The track.
    /** "small", "medium" or "large": how much of the screen the map takes over a race weekend. */
    val TRACK_SIZE = TextKey("trackSize", "medium")
    /** Which cars are named on the map: "teams" (each team's leading car), "all", "top3", "leader" (my driver and the leader) or "none". */
    val CAR_NAMES = TextKey("carNames", "teams")
    /** "small", "medium" or "large": the cars on the map, as the live-session widget sizes them. */
    val CAR_SIZE = TextKey("carSize", "small")
    val TAILS = FlagKey("tails", true)
    val CORNERS = FlagKey("corners", false)
    /** Under a safety car, a VSC or a red flag, the whole track in the flag's colour; off, only yellow sectors light up. */
    val FLAG_TRACK = FlagKey("flagTrack", true)

    // The order.
    /** How many cars the order shows: "6", "10" or "14", split evenly into two columns. */
    val CARS = TextKey("cars", "10")
    /** In a race: "leader" for the gap to the leader, "ahead" for the gap to the car in front. */
    val GAP = TextKey("gap", "leader")
    /** "ring" (the compound), "laps" (and the laps on it) or "none". */
    val TYRES = TextKey("tyres", "ring")
    /** In a race, places gained since the grid beside each car. */
    val GAINED = FlagKey("gained", false)

    // The top line.
    /** "off", "small" or "large". */
    val CLOCK = TextKey("clock", "large")
    val WEEKEND_BAR = FlagKey("weekendBar", true)
    /** Between sessions the big figure is "countdown" (in 3 h 08 m) or "start" (20:00). */
    val COUNTDOWN = TextKey("countdown", "countdown")

    // Race control and the facts.
    /** How many lines of race control: "1", "2" or "3". */
    val RC_LINES = TextKey("rcLines", "2")
    /** "all", "flagsPenalties" or "flags". */
    val RC_FILTER = TextKey("rcFilter", "all")
    /** Between sessions, two facts about the last session under its result. */
    val FACTS = FlagKey("facts", true)

    /** How far everything is kept in from the edges, in canvas units, clear of a screen's rounded corners. */
    val PADDING = IntKey("padding", 16)
    /** The marshal sectors marked across the track. A sector under a yellow lights up either way. */
    val SECTOR_MARKS = FlagKey("sectorMarks", true)
    val SHOW_REVIEW = FlagKey("showReview", true)
    val SHOW_HONOUR = FlagKey("showHonour", true)
    val SHOW_CALENDAR = FlagKey("showCalendar", true)
    /** Which screen the editor shows: "auto" (whatever the calendar says), "live", "weekend", "between" or "offseason". The display always follows the calendar. */
    val PREVIEW = TextKey("preview", "auto")

    /** The least PitWall runs behind real life, in seconds, whatever the broadcast delay is set to. */
    const val MIN_DELAY_S = 15

    /** [MIN_DELAY_S], but for tests, whose clock does not run on in real time and so would never catch up with a held-back feed. */
    @Volatile
    internal var leastDelayS = MIN_DELAY_S

    override val id = "f1pitwall"
    override val label = "F1 PitWall"
    override val blurb = "The whole screen: live sessions on the track map, the next race, the season"
    override val width = Orientation.Landscape.width
    override val height = Orientation.Landscape.height
    override val fullCanvas = true
    override val smallText = false
    override val mainGrows = false
    override val defaults: Settings = Common.base()

    override fun fields(settings: Settings) = buildList {
        add(ChoiceField("Preview in the editor", PREVIEW, listOf("auto" to "Automatic", "live" to "Live session", "weekend" to "Race weekend", "between" to "Between races", "offseason" to "Off-season")))
        add(ToggleField("Highlight my driver and team", HIGHLIGHT))
        add(ChoiceField("Track size", TRACK_SIZE, listOf("small" to "Small", "medium" to "Medium", "large" to "Large")))
        add(ChoiceField("Car names", CAR_NAMES, listOf("teams" to "Each team's leading car", "all" to "Everyone", "top3" to "Top 3", "leader" to "My driver and the leader", "none" to "None")))
        add(ChoiceField("Car size", CAR_SIZE, listOf("small" to "Small", "medium" to "Medium", "large" to "Large")))
        add(ShowField("On the track", listOf(TAILS to "Car tails", CORNERS to "Corner numbers", SECTOR_MARKS to "Sector marks", FLAG_TRACK to "Whole track in flag colour")))
        add(ChoiceField("Cars in the order", CARS, listOf("6" to "6", "10" to "10", "14" to "14")))
        add(ChoiceField("Gap in a race", GAP, listOf("leader" to "To the leader", "ahead" to "To the car ahead")))
        add(ChoiceField("Tyres", TYRES, listOf("ring" to "Compound", "laps" to "Compound and laps on it", "none" to "None")))
        add(ToggleField("Places gained in a race", GAINED))
        add(ChoiceField("Clock", CLOCK, listOf("large" to "Large", "small" to "Small", "off" to "Off")))
        add(ToggleField("Weekend bar", WEEKEND_BAR))
        add(ChoiceField("Between sessions show", COUNTDOWN, listOf("countdown" to "The countdown", "start" to "The start time")))
        add(ChoiceField("Race control lines", RC_LINES, listOf("1" to "1", "2" to "2", "3" to "3")))
        add(ChoiceField("Race control shows", RC_FILTER, listOf("all" to "Everything", "flagsPenalties" to "Flags and penalties", "flags" to "Flags only")))
        add(ToggleField("Facts between sessions", FACTS))
        add(ShowField("Off-season", listOf(SHOW_REVIEW to "Season in review", SHOW_HONOUR to "Past champions", SHOW_CALENDAR to "Next calendar")))
        add(SliderField("Edge padding", PADDING, 0..40))
        add(Common.timeFormatField())
        add(ColourField("Accent colour", ACCENT))
        add(Common.colourField)
        add(Common.brightnessField)
    }

    override fun note(settings: Settings) =
        "Fills the screen, so it has a screen to itself. Live timing from Formula 1's own live-timing feed, which is unofficial and may stop working; " +
            "PitWall runs at least $MIN_DELAY_S seconds behind real life, or the broadcast delay set on the Home screen if that is longer, " +
            "so each car on the map is played back between two of the timing's mini-sectors it is known to have passed: close, but not to the metre. " +
            "Calendar, results and past seasons from Jolpica; track outlines from MultiViewer. " +
            "The favourite driver and team, and the broadcast delay, are set under F1 on the Home screen. Not affiliated with Formula 1."

    @Composable
    override fun Content(settings: Settings) {
        val feeds = LocalFeeds.current
        val editing = LocalEditing.current
        // Held back to line up with the TV; the clock is set back with it, so countdowns and cars on the map match what is shown.
        val delaySeconds by LocalBroadcastDelay.current.collectAsStateWithLifecycle()
        // Never less than MIN_DELAY_S behind real life, as a stream is: the next timing point of nearly every car is
        // then already in when the map draws it, so the cars are played back between known points, not guessed on.
        val delayMs = if (editing) 0L else maxOf(delaySeconds, leastDelayS) * 1000L
        val held = remember(feeds.f1Live, delayMs) { feeds.f1Live.heldBack(delayMs, feeds.f1History) }
        val liveState by held.collectAsStateWithLifecycle(feeds.f1Live.value)
        val latest by feeds.f1Live.collectAsStateWithLifecycle()
        val trouble by feeds.f1LiveTrouble.collectAsStateWithLifecycle()
        val lag = Duration.ofMillis(delayMs)
        val calendar by feeds.f1.collectAsStateWithLifecycle()
        val seasons by feeds.f1Seasons.collectAsStateWithLifecycle()
        val minute by feeds.minute.collectAsStateWithLifecycle()
        val app by LocalF1Favourite.current.collectAsStateWithLifecycle()
        val zone = ZoneId.systemDefault()
        val h24 = Common.use24Hour(settings)
        val data: F1Data? = when (val c = calendar) {
            is F1State.Ready -> c.data
            is F1State.Failed -> c.last
            F1State.Loading -> null
        }
        val byMinute = minute.atZone(zone).toInstant() - lag
        val real = PitWallScene(pitWallMode(data, liveState, byMinute, seasons?.next.orEmpty()), data, seasons)
        // The editor can show any screen, made up, whatever the calendar says; and has a made-up session when there is nothing at all to show.
        val scene = if (!editing) real else PitWallSample.of(settings[PREVIEW]) ?: real.takeIf { it.mode != PitWallMode.Empty } ?: PitWallSample.live
        val mode = scene.mode
        // Seconds only where something on screen moves by the second: cars on the map, or a countdown in its last hour.
        val soon: Instant? = when (mode) {
            is PitWallMode.Weekend -> mode.next?.start
            is PitWallMode.Between -> mode.next.sessions.firstOrNull { it.start.isAfter(byMinute) }?.start
            else -> null
        }
        val counting = scene.sampleAt == null && when (mode) {
            is PitWallMode.Live -> mode.session.running
            else -> soon != null && Duration.between(byMinute, soon) < Duration.ofHours(1)
        }
        val now = scene.sampleAt ?: if (counting) {
            val second by feeds.second.collectAsStateWithLifecycle()
            second.atZone(zone).toInstant() - lag
        } else byMinute

        val kind = kindOf(scene)
        val first = remember { kind }
        val switched = remember { booleanArrayOf(false) }
        if (kind != first) switched[0] = true
        // The last scene of each kind, so the screen fading out goes on showing what it showed.
        val scenes = remember { HashMap<String, PitWallScene>() }
        scenes[kind] = scene
        val sizes = LocalTextSizes.current

        BoxWithConstraints(Modifier.fillMaxSize()) {
            val w = constraints.maxWidth.toFloat()
            val h = constraints.maxHeight.toFloat()
            val landscape = w >= h
            val unit = w / (if (landscape) Orientation.Landscape.width else Orientation.Portrait.width)
            val look = PitLook(
                unit * sizes.main, settings[Common.COLOUR], settings[ACCENT], !editing, h24,
                if (settings[HIGHLIGHT]) app.driver else "", if (settings[HIGHLIGHT]) app.team else "",
                settings[CARS].toIntOrNull() ?: 10, landscape, timeText(minute.atZone(zone).toInstant(), h24), switched[0], settings,
            )
            // One screen fades into the next. The live session and its weekend are one screen: the cars leave, the map stays.
            AnimatedContent(kind, Modifier.fillMaxSize(), transitionSpec = { pitFade(look.animate, 500) }, label = "PitWall screen") { shownKind ->
                val shown = scenes[shownKind] ?: scene
                Box(Modifier.fillMaxSize().padding(pxToDp(unit * settings[PADDING].coerceIn(0, 40)))) {
                    val sample = shown.sampleAt != null
                    when (val m = shown.mode) {
                        is PitWallMode.Live -> {
                            val ahead = (latest as? com.ikverse.deskglow.data.F1LiveState.Live)?.session?.takeIf { it.key == m.session.key }?.crossings
                            val race = shown.data?.let { raceOf(it.races, m.session) }
                            PitWallWeekendFace(look, m.session, true, now, trackFor(m.session, shown.data, live = true, sample), race, null, ahead ?: m.session.crossings)
                        }
                        is PitWallMode.Weekend -> {
                            val result = m.result
                            val on = m.on
                            if (on != null) {
                                PitWallConnectingFace(look, m.race.name, sessionName(on.kind), shown.data?.track?.takeIf { it.isFor(m.race) }, trouble)
                                return@Box
                            }
                            if (result != null) PitWallWeekendFace(look, result, false, now, trackFor(result, shown.data, live = false, sample), m.race, m.next)
                            else if (shown.data != null) PitWallBetweenFace(look, m.race, shown.data, null, now, shown.data.track)
                        }
                        is PitWallMode.Between -> if (shown.data != null) PitWallBetweenFace(look, m.next, shown.data, m.last, now, shown.data.track)
                        is PitWallMode.OffSeason ->
                            PitWallOffSeasonFace(look, m.season, m.first, shown.seasons, shown.data, now, now.epochSecond / 60)
                        PitWallMode.Empty -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Waiting for the F1 calendar", color = Muted, fontSize = pxToSp(unit * 13f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }

    /** Which of PitWall's screens [scene] is drawn as; a change of this is what fades over. */
    private fun kindOf(scene: PitWallScene): String = when (val m = scene.mode) {
        is PitWallMode.Live -> "track"
        is PitWallMode.Weekend -> if (m.result != null) "track" else "between"
        is PitWallMode.Between -> "between"
        is PitWallMode.OffSeason -> "offseason"
        PitWallMode.Empty -> "empty"
    }

    /**
     * The map's outline: the one fetched for this session, else the calendar's for this weekend (for a
     * result, only while that is still this result's circuit), else the sample's for a made-up scene.
     */
    private fun trackFor(session: com.ikverse.deskglow.data.LiveSession, data: F1Data?, live: Boolean, sample: Boolean) =
        session.track
            ?: data?.let { d -> d.track?.takeIf { t -> live || raceOf(d.races, session)?.let(t::isFor) == true } }
            ?: F1LiveSample.track.takeIf { sample }
}
