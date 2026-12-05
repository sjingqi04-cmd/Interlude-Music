package com.metrolist.music.eq.data

/**
 * Built-in EQ presets.
 *
 * These are ordinary parametric curves, not device corrections: they are meant to be
 * picked by ear. They are exposed separately from saved profiles so they never get
 * persisted, deleted, or mixed into the user's own imported list.
 */
object EQPresets {

    private const val Q = 1.0

    private fun pk(freq: Double, gain: Double, q: Double = Q) =
        ParametricEQBand(frequency = freq, gain = gain, q = q, filterType = FilterType.PK)

    private fun lowShelf(freq: Double, gain: Double) =
        ParametricEQBand(frequency = freq, gain = gain, q = 0.7, filterType = FilterType.LSC)

    private fun highShelf(freq: Double, gain: Double) =
        ParametricEQBand(frequency = freq, gain = gain, q = 0.7, filterType = FilterType.HSC)

    /**
     * Preamp is applied before the bands, so each preset carries its own headroom to
     * avoid clipping when several bands boost at once.
     */
    private fun preset(
        id: String,
        name: String,
        preamp: Double,
        bands: List<ParametricEQBand>,
    ) = SavedEQProfile(
        id = "preset_$id",
        name = name,
        deviceModel = "",
        bands = bands,
        preamp = preamp,
        source = "preset",
        rig = "",
        isCustom = false,
        isActive = false,
        addedTimestamp = 0L,
    )

    /** Flat response: useful as a neutral reference point. */
    val Flat = preset(
        id = "flat",
        name = "Flat",
        preamp = 0.0,
        bands = emptyList(),
    )

    /** Lifts the low end for small speakers and earbuds that lack weight. */
    val BassBoost = preset(
        id = "bass_boost",
        name = "Bass Boost",
        preamp = -4.0,
        bands = listOf(
            lowShelf(80.0, 6.0),
            pk(160.0, 3.0),
            pk(250.0, 1.5),
        ),
    )

    /** Adds sparkle and air without touching the low end. */
    val TrebleBoost = preset(
        id = "treble_boost",
        name = "Treble Boost",
        preamp = -3.0,
        bands = listOf(
            pk(4000.0, 2.0),
            pk(8000.0, 4.0),
            highShelf(12000.0, 4.0),
        ),
    )

    /** Bass and treble up, mids down: the classic "V" many listeners prefer. */
    val VShape = preset(
        id = "v_shape",
        name = "V-Shape",
        preamp = -4.0,
        bands = listOf(
            lowShelf(90.0, 5.0),
            pk(400.0, -2.0),
            pk(1000.0, -3.0),
            pk(2500.0, -1.0),
            pk(6000.0, 3.0),
            highShelf(10000.0, 4.0),
        ),
    )

    /** Pulls vocals and lead instruments forward. */
    val Vocal = preset(
        id = "vocal",
        name = "Vocal",
        preamp = -2.0,
        bands = listOf(
            pk(200.0, -1.5),
            pk(1000.0, 2.0),
            pk(2500.0, 3.5),
            pk(5000.0, 2.0),
            highShelf(10000.0, 1.0),
        ),
    )

    /** Wide, enveloping low end plus gentle highs for live recordings. */
    val Concert = preset(
        id = "concert",
        name = "Concert",
        preamp = -3.0,
        bands = listOf(
            lowShelf(100.0, 4.0),
            pk(300.0, 1.5),
            pk(1200.0, -1.0),
            pk(3500.0, 2.0),
            highShelf(11000.0, 3.0),
        ),
    )

    /** Emphasises kick and bass transients for electronic and hip-hop. */
    val Electronic = preset(
        id = "electronic",
        name = "Electronic",
        preamp = -4.0,
        bands = listOf(
            lowShelf(60.0, 6.5),
            pk(120.0, 3.0),
            pk(500.0, -2.0),
            pk(3000.0, 2.5),
            highShelf(9000.0, 4.0),
        ),
    )

    /** Balanced lift across the spectrum for relaxed, long listening. */
    val Acoustic = preset(
        id = "acoustic",
        name = "Acoustic",
        preamp = -2.0,
        bands = listOf(
            lowShelf(110.0, 2.5),
            pk(350.0, 1.0),
            pk(1500.0, 1.5),
            pk(4000.0, 2.0),
            highShelf(11000.0, 2.5),
        ),
    )

    /** Thick low end and warm mids, restrained highs. */
    val Warm = preset(
        id = "warm",
        name = "Warm",
        preamp = -3.0,
        bands = listOf(
            lowShelf(100.0, 4.0),
            pk(300.0, 2.0),
            pk(1200.0, 0.5),
            pk(5000.0, -1.5),
            highShelf(12000.0, -2.0),
        ),
    )

    /** Rolls off both extremes to reduce fatigue on bright or bass-heavy tracks. */
    val LateNight = preset(
        id = "late_night",
        name = "Late Night",
        preamp = -1.0,
        bands = listOf(
            lowShelf(70.0, -2.0),
            pk(250.0, -1.5),
            pk(1500.0, 1.0),
            pk(6000.0, -2.0),
            highShelf(14000.0, -3.0),
        ),
    )

    /** All presets in display order. */
    val all: List<SavedEQProfile> = listOf(
        Flat,
        BassBoost,
        TrebleBoost,
        VShape,
        Vocal,
        Acoustic,
        Electronic,
        Concert,
        Warm,
        LateNight,
    )

    fun byId(id: String): SavedEQProfile? = all.firstOrNull { it.id == id }
}
