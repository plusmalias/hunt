package com.hunt.core.video

/**
 * Analog composite video timing (as sent by analog 5.8 GHz FPV transmitters). Digital FPV systems
 * (DJI, Walksnail, HDZero) are not composite video and cannot be shown this way.
 *
 * Line numbers follow the broadcast convention: [vsyncLine] is the line in which the first broad
 * (vertical sync) pulse starts, [firstActiveLine] the first line of picture in each field.
 */
enum class VideoStandard(
    val label: String,
    val lineUs: Double,
    val linesPerField: Double,
    val activeStartUs: Double,   // from the sync leading edge to the first picture sample
    val activeUs: Double,        // picture part of the line
    val firstActiveLine: Int,
    val activeLines: Int,        // picture lines per field
    val vsyncLine: Int,
    val fieldHz: Double,
) {
    PAL("PAL", 64.0, 312.5, 10.5, 52.0, 23, 288, 1, 50.0),
    NTSC("NTSC", 63.5556, 262.5, 9.4, 52.6, 21, 240, 4, 59.94);

    val frameHeight: Int get() = activeLines * 2
    val lineHz: Double get() = 1e6 / lineUs
}

enum class StdMode { AUTO, PAL, NTSC }
enum class Polarity { AUTO, NORMAL, INVERTED }
enum class Deinterlace { BOB, WEAVE }
