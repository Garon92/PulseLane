package cz.garon.pulselane

/** Shared colour, typography and spacing for the library, playfield and results. */
internal object AppLook {
    /** Colours as ARGB. */
    object Palette {
        /** Text and icons on the dark surfaces. */
        const val TEXT = 0xfff8f8ff.toInt()
        /** Secondary text: explanations, captions, off states. */
        const val TEXT_MUTED = 0xffbac0d9.toInt()
        /** The accent: small headings, switches and sliders when on. */
        const val MINT = 0xff79efe3.toInt()
        /** A panel's background, top left to bottom right, and its edge. */
        val PANEL_GRADIENT = intArrayOf(0xff20203a.toInt(), 0xff15162b.toInt(), 0xff0b0c19.toInt())
        const val PANEL_EDGE = 0x405e6995
        /** A card inside a panel and its edge. */
        const val CARD = 0xff25263f.toInt()
        const val CARD_EDGE = 0x24b6bce5
        /** A panel button's face; the primary action draws its own face and takes [BUTTON_TEXT_DARK]. */
        const val BUTTON = 0xff2b2c47.toInt()
        const val BUTTON_TEXT_DARK = 0xff151828.toInt()
        /** What cannot be undone. */
        const val DANGER = 0xff57233d.toInt()
        const val DANGER_TEXT = 0xffffdce1.toInt()
        /** The library's background and its cards, its softer secondary text, and the gold of records and stars. */
        const val BACKGROUND = 0xff0b0c19.toInt()
        const val LIBRARY_CARD = 0xff212239.toInt()
        const val TEXT_SOFT = 0xffbec2da.toInt()
        const val GOLD = 0xffffd36f.toInt()
        const val LIME = 0xffd4ff58.toInt()
        /** Easy, Normal, Hard and Extreme, and the stages one to five. */
        val LEVELS = intArrayOf(0xff73efce.toInt(), 0xff82d9ff.toInt(), 0xffffb56a.toInt(), 0xffff89ba.toInt())
        val STAGES = intArrayOf(0xff62ebf8.toInt(), 0xff86adff.toInt(), 0xffb69aff.toInt(), 0xffff89cd.toInt(), 0xffffba68.toInt())
        /** The pause: the dimmed game behind it, the card's gradient after the song's own hue and its edge, the stage bars'
         * empty part, and the buttons' face and the primary button's text. */
        const val PAUSE_SCRIM = 0xd0070716.toInt()
        const val PAUSE_CARD_MIDDLE = 0xff1d1e34.toInt()
        const val PAUSE_CARD_END = 0xff121324.toInt()
        const val PAUSE_EDGE = 0x557d87a5
        const val STAGE_TRACK = 0xff54576b.toInt()
        const val PAUSE_BUTTON = 0xff292b48.toInt()
        const val PAUSE_GOLD_TEXT = 0xff141526.toInt()
        /** The results: the score's and the maximum's shadows, the colour without a medal, an unearned star, a failure's
         * badge, the boxes of numbers and their edge, the new record's face and the buttons' face. */
        const val SCORE_SHADOW = 0xff111326.toInt()
        const val MAXIMUM_SHADOW = 0xff141021.toInt()
        const val NO_MEDAL = 0xff59e4ff.toInt()
        const val STAR_EMPTY = 0xff777997.toInt()
        const val FAILURE_TEXT = 0xffffa5af.toInt()
        const val RECAP_BOX = 0x9916172b.toInt()
        const val RECAP_BOX_EDGE = 0x26ffffff
        const val RECORD_FACE = 0x33ffdc93
        const val RECAP_BUTTON = 0xff22233a.toInt()
        /** A switch's track when on, and the track of anything off or not yet filled. */
        const val TRACK_ON = 0x9979efe3.toInt()
        const val TRACK_OFF = 0x55bdcfd3
    }

    /** The game field (GameView). */
    object Field {
        /** The ring, outer rails and touch feedback use the same stage colours as pause. */
        val STAGE_ACCENTS = Palette.STAGES
        /** A lane's surface from horizon to foreground. */
        val LANE_STRIPE = intArrayOf(0xff171834.toInt(), 0xff26284a.toInt(), 0xff1a1d37.toInt(), Palette.BACKGROUND)
        /** The grades' colours. */
        const val PERFECT_PLUS = 0xff73ffab.toInt()
        const val PERFECT = 0xffaeeeff.toInt()
        const val GREAT = 0xffffcb69.toInt()
        const val MISS = 0xffff8194.toInt()
        val MIST = intArrayOf(Palette.BACKGROUND, 0xff201c42.toInt(), 0x00201c42)
        val SKY = intArrayOf(Palette.BACKGROUND, 0xff24194c.toInt(), 0xff171938.toInt(), Palette.BACKGROUND)
        const val PLATE = 0xff515174.toInt()
        const val LANE_EDGE = 0x11a5beff
        const val LANE_CENTER = 0x0895acff
        /** Each note kind keeps its colour in all five stages. */
        val TILE = intArrayOf(0xffa4fff7.toInt(), 0xff3ce2f9.toInt(), 0xff409cff.toInt())
        val HOLD = intArrayOf(0xffffec99.toInt(), 0xffffbc54.toInt(), 0xffff8052.toInt())
        val ARROW = intArrayOf(0xffff98de.toInt(), 0xffdf46b3.toInt(), 0xffa039e9.toInt())
        const val HOLD_EDGE = 0xffffbd5e.toInt()
        const val HOLD_FILL = 0xffa94c51.toInt()
        const val HOLD_CORE = 0xffffe798.toInt()
        const val TILE_SHADOW = 0x98080a1a.toInt()
        const val TILE_RIM = 0xff64758b.toInt()
        const val NOTE_INSET = 0xad0c1433.toInt()
        const val HIGHLIGHT = 0x8cffffff.toInt()
    }

    /** The top bar (HudViews). */
    object Hud {
        const val RING_TRACK = 0xff383952.toInt()
        const val METER_TRACK = 0xff353650.toInt()
    }

    /** Buttons and screen backdrops (StageStyle). */
    object Buttons {
        /** The deep end of a screen's backdrop behind the song's own hue. */
        const val BACKDROP_END = 0xff0b0c19.toInt()
        val PRIMARY_FACE = intArrayOf(0xffe1ff80.toInt(), Palette.LIME, 0xffbcf539.toInt())
        const val OUTLINE = 0x35b9c1ef
        const val PRIMARY_RIPPLE = 0x33596215
        const val RIPPLE = 0x32ffffff
    }

    /** The song's sleeve and disc in the library's carousel (SleeveCarousel). */
    object Sleeve {
        /** The shadow under the disc or the sleeve. */
        const val SHADOW = 0x55000000
        /** The round disc's paper rim and face, and the dark halo and the track of the progress ring around it. */
        const val DISC_RIM = 0xffadadd3.toInt()
        const val DISC_FACE = 0xff111223.toInt()
        const val RING_HALO = 0xaa121724.toInt()
        const val RING_TRACK = 0xff485268.toInt()
        /** A stage's stop on the ring: its edge, and its dot until the ring reaches it (then white). */
        const val STOP_EDGE = 0xff293348.toInt()
        const val STOP_AHEAD = 0xff9da6be.toInt()
        /** The record behind a sleeve and its grooves, every fourth one brighter. */
        const val VINYL = 0xff111421.toInt()
        const val GROOVE_BRIGHT = 0xff575d69.toInt()
        const val GROOVE = 0xff303541.toInt()
        /** The initials, the round disc's dimming and the band behind its title, and the thin edge around it all. */
        const val INITIALS = 0xeef6eedc.toInt()
        const val DISC_DIM = 0x800b0c19.toInt()
        const val TITLE_BAND = 0x990b0c19.toInt()
        const val EDGE = 0x40ffffff
    }

    /** Adding music (ImportMenu): a text field's face, edge and hint, and the sources' touch ripple. */
    object Import {
        const val FIELD = 0xff0d0e20.toInt()
        const val FIELD_EDGE = 0x775e6298
        const val HINT = 0xffa0a6c4.toInt()
        const val RIPPLE = 0x3379efe3
    }

    /** The chart preview in the library (ChartPreviewView). */
    object Preview {
        /** Notes in the left, middle and right lane. */
        val NOTES = intArrayOf(0xff8fffe3.toInt(), 0xffaba3ff.toInt(), 0xffffa0cb.toInt())
        /** The background top left to bottom right, the middle lane and the outer lanes, and a note's highlight. */
        val BACKGROUND = intArrayOf(0xff1b2037.toInt(), 0xff0e1324.toInt())
        const val LANE_MIDDLE = 0xff20263e.toInt()
        const val LANE = 0xff171e33.toInt()
        const val NOTE_SHINE = 0x77ffffff
    }

    /** The game screen around the field (GameActivity): the overlay while loading, during the countdown and over results. */
    object Overlay {
        const val LOADING = 0xe60b0c19.toInt()
        const val COUNTDOWN = 0x350b0c19
        const val SOLID = 0xf20b0c19.toInt()
    }

    /** Medals: bronze, silver, gold and platinum; diamonds take the mint and finishing without a medal the text colour. */
    object Medals {
        const val BRONZE = 0xffdcab85.toInt()
        const val SILVER = 0xffc8d5e7.toInt()
        const val GOLD = 0xffffd78b.toInt()
        const val PLATINUM = 0xffaabaff.toInt()
    }

    /** The library (MainActivity): the levels' pill, the demo button's face, the running import's card and edge, and a level's
     * unlit stars when it is chosen and when it is not. */
    object Library {
        const val LEVEL_FACE = 0xff1e1f36.toInt()
        const val DEMO_BUTTON = 0xff212239.toInt()
        const val IMPORT_CARD = 0xef18192d.toInt()
        const val IMPORT_EDGE = 0x24ffffff
        const val STAR_UNLIT_CHOSEN = 0x80141021.toInt()
        const val STAR_UNLIT = 0x99cad0f0.toInt()
    }

    /**
     * Text sizes in sp, every size a screen uses: small headings (11), notes (12), small text (13), body (14), lead text such as
     * settings, fields and messages (15), headings of cards and main buttons (16), a song's title in the pause (17), the pause
     * icon (18), the play button (20), the settings icon (23), the library's arrows (24), panel titles (26, the game's error 27),
     * the score (30) and the countdown (76). Text drawn on the game field scales with the field and stays in GameView.
     */
    object Type {
        const val KICKER = 11
        const val NOTE = 12
        const val SMALL = 13
        const val BODY = 14
        const val LEAD = 15
        const val HEADING = 16
        const val SONG = 17
        const val ICON_SMALL = 18
        const val PLAY = 20
        const val ICON = 23
        const val ARROW = 24
        const val TITLE = 26
        const val TITLE_LARGE = 27
        const val SCORE = 30
        const val COUNTDOWN = 76
    }

    /** Distances in dp. */
    object Space {
        const val PANEL_PADDING = 20
        const val PANEL_BOTTOM = 20
        const val PANEL_RADIUS = 24
        const val PANEL_MAX_WIDTH = 440
        /** The panel keeps this much of the screen free on its sides together. */
        const val PANEL_SIDES = 24
        const val CARD_RADIUS = 16
        /** A card's padding: more on the left, where its text starts, than on the right. */
        const val CARD_LEFT = 18
        const val CARD_RIGHT = 14
        const val CARD_VERTICAL = 12
        /** The least height or width of anything the thumb touches. */
        const val TOUCH = 48
        /** Between a switch's text and the switch. */
        const val SWITCH_GAP = 12
        /** Between a caption and its control, and between a control and its note. */
        const val CAPTION_GAP = 6
        const val NOTE_GAP = 2
        const val BUTTON_HEIGHT = 52
        const val BUTTON_GAP = 14
        const val SECTION_GAP = 12
        const val TEXT_GAP = 10
        const val BODY_GAP = 8
        const val LINE_GAP = 3
        const val EDGE = 1
    }

    /** How much a panel dims the screen behind it. */
    const val PANEL_DIM = .72f
}
