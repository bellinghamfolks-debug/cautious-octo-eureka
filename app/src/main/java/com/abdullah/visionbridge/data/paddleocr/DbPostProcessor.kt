package com.abdullah.visionbridge.data.paddleocr

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Turns PP-OCR's differentiable-binarization probability map into text boxes.
 *
 * The detector outputs one float per pixel: the probability that the pixel is inside a text
 * region. Everything after that is ordinary connected-component work, which is why it lives here
 * in pure Kotlin instead of pulling OpenCV into the build for two operations.
 *
 * Two details matter for accuracy and are easy to get wrong:
 *
 *  * regions are grown outward before cropping, because DB deliberately shrinks its masks and a
 *    tight crop cuts the ascenders and descenders the recognizer needs;
 *  * a region's score is the mean probability inside it, not its peak, so a few bright pixels of
 *    noise cannot pass as a line of text.
 */
object DbPostProcessor {

    /** Pixels above this probability are considered text. */
    const val BINARY_THRESHOLD = 0.3f

    /** Regions whose mean probability falls below this are discarded as noise. */
    const val BOX_SCORE_THRESHOLD = 0.5f

    /** Regions thinner or shorter than this many pixels in the map cannot be a text line. */
    private const val MIN_REGION_SIDE = 3

    /** How far to grow each region, as a fraction of its shorter side. */
    private const val UNCLIP_RATIO = 0.4f

    /** Above this height-to-width ratio a region is a rule or a scrollbar, not a line of text. */
    private const val MAX_HEIGHT_TO_WIDTH_RATIO = 12

    /**
     * A region the detector found and this stage threw away, described well enough to argue with.
     *
     * Coordinates are fractions of the map rather than pixels, so a bundle read months later does
     * not need to know what resolution the frame was detected at to know where on the screen the
     * thing was.
     */
    data class RejectedRegion(
        val reason: String,
        val widthFraction: Float,
        val heightFraction: Float,
        val centreXFraction: Float,
        val centreYFraction: Float,
        val score: Float,
    )

    /**
     * What became of every region above the binary threshold.
     *
     * This exists because of a question a diagnostic bundle could not answer: a large, clear English
     * word was not read, and the timeline showed only that no box covered it. "The detector never
     * saw it" and "the detector saw it and this stage discarded it" need opposite repairs, and
     * nothing distinguished them, so the fix was guesswork. Four `continue` statements were silently
     * deciding the outcome; now each one is counted, and the biggest thing any of them dropped is
     * described.
     */
    data class Census(
        val regionsFound: Int,
        val accepted: Int,
        val rejectedTooSmall: Int,
        val rejectedTooTall: Int,
        val rejectedLowScore: Int,
        val rejectedDegenerate: Int,
        /** The largest region discarded, by map area. A big one is the case worth explaining. */
        val largestRejected: RejectedRegion?,
        /** Accepted heights in source pixels, which is what the resolution controller solves on. */
        val acceptedHeightP10: Int,
        val acceptedHeightMedian: Int,
        val acceptedHeightP90: Int,
    ) {
        fun fields(): Map<String, Any?> = mapOf(
            "regionsFound" to regionsFound,
            "accepted" to accepted,
            "rejectedTooSmall" to rejectedTooSmall,
            "rejectedTooTall" to rejectedTooTall,
            "rejectedLowScore" to rejectedLowScore,
            "rejectedDegenerate" to rejectedDegenerate,
            "largestRejectedReason" to largestRejected?.reason,
            "largestRejectedWidthFraction" to largestRejected?.widthFraction,
            "largestRejectedHeightFraction" to largestRejected?.heightFraction,
            "largestRejectedCentreX" to largestRejected?.centreXFraction,
            "largestRejectedCentreY" to largestRejected?.centreYFraction,
            "largestRejectedScore" to largestRejected?.score,
            "acceptedHeightP10" to acceptedHeightP10,
            "acceptedHeightMedian" to acceptedHeightMedian,
            "acceptedHeightP90" to acceptedHeightP90,
            "binaryThreshold" to BINARY_THRESHOLD,
            "boxScoreThreshold" to BOX_SCORE_THRESHOLD,
        )

        companion object {
            val EMPTY = Census(0, 0, 0, 0, 0, 0, null, 0, 0, 0)
        }
    }

    /**
     * [frame] is the page coordinate system the boxes are expressed in. The legacy extraction
     * returns upright boxes, so its frame is the image's own.
     */
    data class Detection(val boxes: List<TextBox>, val census: Census, val frame: PageFrame? = null)

    /**
     * How far a region is grown before it is cut out: area x ratio / perimeter on each side. DB's own ratio is
     * 1.5, and far less cuts the first and last letters of a word off. On closely set print 1.5 reached into the lines
     * above and below, and the reader read two lines as one: on labels and signs with known print it
     * read 75 words of a hundred with 1.5, 84 with this, 78 with 1.0.
     */
    const val UNCLIP_RATIO_DB = 1.12f

    /** Regions whose own axis is used for their crop must be at least this elongated. */
    private const val OWN_AXIS_ELONGATION = 3f

    /** Regions that vote on the page angle must be at least this elongated. */
    private const val ANGLE_VOTE_ELONGATION = 2.2f

    /**
     * A region whose own axis is this far from the page angle is not part of the page's lines: a
     * label turned in the hand, a word set at an angle. It is cropped along its own axis when it is
     * a line at all ([ANGLE_VOTE_ELONGATION]) and read as a unit of its own.
     */
    const val MAX_OWN_AXIS_DEVIATION = 0.26

    /** Regions at least this many map pixels and this round may be two lines that touch. */
    private const val SPLIT_MIN_PIXELS = 200
    private const val SPLIT_MAX_RADIUS = 8
    private const val SPLIT_MIN_SHARE = 0.08f

    private class Region(val xs: FloatArray, val ys: FloatArray, val score: Float) {
        var angle = 0.0
        var elongation = 0f
    }

    /**
     * The live camera reader's extraction: every region as an oriented rectangle, the page angle
     * they agree on, and boxes in page coordinates for ordering. Each box's [TextBox.baseline]
     * holds the source-image corners of its own straight crop.
     */
    fun extractOriented(
        probability: FloatArray,
        mapWidth: Int,
        mapHeight: Int,
        scaleX: Float,
        scaleY: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): Detection {
        val upright = PageFrame.upright(sourceWidth, sourceHeight)
        if (mapWidth <= 0 || mapHeight <= 0) return Detection(emptyList(), Census.EMPTY, upright)
        require(probability.size >= mapWidth * mapHeight) {
            "probability map smaller than its declared size"
        }
        val visited = BooleanArray(mapWidth * mapHeight)
        val stack = ArrayDeque<Int>()
        val pixels = IntArray(mapWidth * mapHeight)
        val regions = mutableListOf<Region>()
        var regionsFound = 0
        var tooSmall = 0
        var tooTall = 0
        var lowScore = 0
        var largestRejected: RejectedRegion? = null
        var largestRejectedArea = 0
        fun reject(reason: String, minX: Int, minY: Int, width: Int, height: Int, score: Float) {
            if (width * height <= largestRejectedArea) return
            largestRejectedArea = width * height
            largestRejected = RejectedRegion(reason, width.toFloat() / mapWidth, height.toFloat() / mapHeight,
                (minX + width / 2f) / mapWidth, (minY + height / 2f) / mapHeight, score)
        }
        for (start in 0 until mapWidth * mapHeight) {
            if (visited[start] || probability[start] < BINARY_THRESHOLD) continue
            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            var sum = 0.0
            var count = 0
            stack.addLast(start)
            visited[start] = true
            while (stack.isNotEmpty()) {
                val index = stack.removeLast()
                val x = index % mapWidth
                val y = index / mapWidth
                minX = min(minX, x); maxX = max(maxX, x)
                minY = min(minY, y); maxY = max(maxY, y)
                sum += probability[index]
                pixels[count++] = index
                if (x > 0) push(stack, visited, probability, index - 1)
                if (x < mapWidth - 1) push(stack, visited, probability, index + 1)
                if (y > 0) push(stack, visited, probability, index - mapWidth)
                if (y < mapHeight - 1) push(stack, visited, probability, index + mapWidth)
            }
            regionsFound++
            val width = maxX - minX + 1
            val height = maxY - minY + 1
            val score = (sum / count).toFloat()
            if (width < MIN_REGION_SIDE || height < MIN_REGION_SIDE) {
                tooSmall++; reject("below_minimum_side", minX, minY, width, height, score); continue
            }
            if (height > width * MAX_HEIGHT_TO_WIDTH_RATIO) {
                tooTall++; reject("taller_than_wide_limit", minX, minY, width, height, score); continue
            }
            if (score < BOX_SCORE_THRESHOLD) {
                lowScore++; reject("mean_probability_below_threshold", minX, minY, width, height, score); continue
            }
            for (part in splitTouchingLines(pixels.copyOf(count), mapWidth, minX, minY, width, height)) {
                val xs = FloatArray(part.size) { (part[it] % mapWidth + .5f) * scaleX }
                val ys = FloatArray(part.size) { (part[it] / mapWidth + .5f) * scaleY }
                val partScore = if (part.size == count) score else (part.sumOf { probability[it].toDouble() } / part.size).toFloat()
                regions += Region(xs, ys, partScore).also(::measureAxis)
            }
        }

        val angle = pageAngle(regions)
        val frame = PageFrame(angle.toFloat(), sourceWidth / 2f, sourceHeight / 2f)
        val boxes = regions.map { region -> orientedBox(region, angle, frame, scaleX, scaleY) }
        val heights = boxes.map { it.bottom - it.top }.sorted()
        return Detection(
            boxes = boxes,
            census = Census(regionsFound, boxes.size, tooSmall, tooTall, lowScore, 0, largestRejected,
                heights.percentile(.10), heights.percentile(.50), heights.percentile(.90)),
            frame = frame,
        )
    }

    private fun measureAxis(region: Region) {
        val n = region.xs.size
        var mx = 0.0
        var my = 0.0
        for (i in 0 until n) { mx += region.xs[i]; my += region.ys[i] }
        mx /= n; my /= n
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (i in 0 until n) {
            val dx = region.xs[i] - mx
            val dy = region.ys[i] - my
            xx += dx * dx; yy += dy * dy; xy += dx * dy
        }
        region.angle = atan2(2 * xy, xx - yy) / 2
        val (u, v) = extents(region, region.angle, 0f, 0f)
        region.elongation = (u.second - u.first) / (v.second - v.first).coerceAtLeast(1e-3f)
    }

    /**
     * Length-weighted median axis of the regions that look like lines; 0 when none do.
     *
     * Axes are undirected, so a line at -85 degrees and one at +88 are three degrees apart, not 173.
     * The median is taken around the weighted mean of the doubled angles, which handles that wrap
     * and lets a label turned in the hand set the page at any angle. The cream tin in the build-79
     * bundle was held at 40 to 85 degrees; capped at 34, the page stayed upright and "NIVEA" was
     * cropped as a square around a diagonal word, which nothing could read.
     */
    internal fun pageAngleOf(angles: List<Pair<Double, Float>>): Double {
        if (angles.isEmpty()) return 0.0
        var sin = 0.0
        var cos = 0.0
        for ((angle, weight) in angles) {
            sin += weight * kotlin.math.sin(2 * angle)
            cos += weight * kotlin.math.cos(2 * angle)
        }
        val mean = 0.5 * atan2(sin, cos)
        val votes = angles.map { (angle, weight) -> mean + axialDifference(angle, mean) to weight }.sortedBy { it.first }
        val half = votes.sumOf { it.second.toDouble() } / 2
        var running = 0.0
        for ((angle, weight) in votes) {
            running += weight
            if (running >= half) return angle
        }
        return votes.last().first
    }

    /** [a] minus [b] for undirected axes, in (-pi/2, pi/2]. */
    internal fun axialDifference(a: Double, b: Double): Double {
        val d = (a - b + Math.PI / 2).mod(Math.PI) - Math.PI / 2
        return if (d <= -Math.PI / 2) d + Math.PI else d
    }

    /**
     * Splits a region that is two lines touching — "NIVEA" over "Creme" on the tin, joined by the
     * swash of the C — into its lines. The region is eroded until it falls apart into substantial
     * cores, and each core is grown back by the same radius inside the region, so the thin bridge
     * belongs to neither. A region that is already a line, or that never splits, is returned whole.
     */
    private fun splitTouchingLines(region: IntArray, mapWidth: Int, minX: Int, minY: Int, width: Int, height: Int): List<IntArray> {
        if (region.size < SPLIT_MIN_PIXELS) return listOf(region)
        // Map-pixel elongation; a line is already elongated and needs no split.
        var mx = 0.0; var my = 0.0
        for (index in region) { mx += index % mapWidth; my += index / mapWidth }
        mx /= region.size; my /= region.size
        var xx = 0.0; var yy = 0.0; var xy = 0.0
        for (index in region) {
            val dx = index % mapWidth - mx
            val dy = index / mapWidth - my
            xx += dx * dx; yy += dy * dy; xy += dx * dy
        }
        val angle = atan2(2 * xy, xx - yy) / 2
        val c = cos(angle); val sn = sin(angle)
        var u0 = Double.MAX_VALUE; var u1 = -Double.MAX_VALUE; var v0 = Double.MAX_VALUE; var v1 = -Double.MAX_VALUE
        for (index in region) {
            val x = (index % mapWidth).toDouble(); val y = (index / mapWidth).toDouble()
            val u = x * c + y * sn; val v = y * c - x * sn
            u0 = min(u0, u); u1 = max(u1, u); v0 = min(v0, v); v1 = max(v1, v)
        }
        if ((u1 - u0 + 1) >= ANGLE_VOTE_ELONGATION * (v1 - v0 + 1)) return listOf(region)

        // Local mask and its distance to the background (two-pass chamfer, 1 / 1.4).
        val inside = BooleanArray(width * height)
        for (index in region) inside[(index / mapWidth - minY) * width + (index % mapWidth - minX)] = true
        val far = 1e6f
        val distance = FloatArray(width * height) { if (inside[it]) far else 0f }
        for (y in 0 until height) for (x in 0 until width) {
            val i = y * width + x
            if (!inside[i]) continue
            var d = distance[i]
            d = min(d, if (x > 0) distance[i - 1] + 1f else 1f)
            d = min(d, if (y > 0) distance[i - width] + 1f else 1f)
            d = min(d, if (x > 0 && y > 0) distance[i - width - 1] + 1.4f else 1.4f)
            d = min(d, if (x < width - 1 && y > 0) distance[i - width + 1] + 1.4f else 1.4f)
            distance[i] = d
        }
        for (y in height - 1 downTo 0) for (x in width - 1 downTo 0) {
            val i = y * width + x
            if (!inside[i]) continue
            var d = distance[i]
            d = min(d, if (x < width - 1) distance[i + 1] + 1f else 1f)
            d = min(d, if (y < height - 1) distance[i + width] + 1f else 1f)
            d = min(d, if (x < width - 1 && y < height - 1) distance[i + width + 1] + 1.4f else 1.4f)
            d = min(d, if (x > 0 && y < height - 1) distance[i + width - 1] + 1.4f else 1.4f)
            distance[i] = d
        }

        val minShare = max(20, (region.size * SPLIT_MIN_SHARE).toInt())
        for (radius in 1..SPLIT_MAX_RADIUS) {
            val label = IntArray(width * height)
            val sizes = mutableListOf(0)
            val queue = ArrayDeque<Int>()
            for (start in label.indices) {
                if (label[start] != 0 || distance[start] <= radius) continue
                val id = sizes.size
                var size = 0
                label[start] = id
                queue.addLast(start)
                while (queue.isNotEmpty()) {
                    val i = queue.removeFirst()
                    size++
                    val x = i % width; val y = i / width
                    if (x > 0 && label[i - 1] == 0 && distance[i - 1] > radius) { label[i - 1] = id; queue.addLast(i - 1) }
                    if (x < width - 1 && label[i + 1] == 0 && distance[i + 1] > radius) { label[i + 1] = id; queue.addLast(i + 1) }
                    if (y > 0 && label[i - width] == 0 && distance[i - width] > radius) { label[i - width] = id; queue.addLast(i - width) }
                    if (y < height - 1 && label[i + width] == 0 && distance[i + width] > radius) { label[i + width] = id; queue.addLast(i + width) }
                }
                sizes += size
            }
            val cores = (1 until sizes.size).filter { sizes[it] >= minShare }
            if (cores.size < 2) continue
            // Grow each core back by the erosion radius, inside the region; first to arrive owns it.
            val owner = IntArray(width * height)
            val steps = IntArray(width * height)
            for (i in label.indices) if (label[i] in cores) { owner[i] = label[i]; queue.addLast(i) }
            while (queue.isNotEmpty()) {
                val i = queue.removeFirst()
                if (steps[i] >= radius) continue
                val x = i % width; val y = i / width
                for (j in intArrayOf(if (x > 0) i - 1 else -1, if (x < width - 1) i + 1 else -1,
                        if (y > 0) i - width else -1, if (y < height - 1) i + width else -1)) {
                    if (j < 0 || !inside[j] || owner[j] != 0) continue
                    owner[j] = owner[i]
                    steps[j] = steps[i] + 1
                    queue.addLast(j)
                }
            }
            return cores.map { id ->
                val part = mutableListOf<Int>()
                for (i in owner.indices) if (owner[i] == id) part += (i / width + minY) * mapWidth + (i % width + minX)
                part.toIntArray()
            }
        }
        return listOf(region)
    }

    private fun pageAngle(regions: List<Region>): Double = pageAngleOf(
        regions.filter { it.xs.size >= 20 && it.elongation >= ANGLE_VOTE_ELONGATION }.map { region ->
            val (u, _) = extents(region, region.angle, 0f, 0f)
            region.angle to (u.second - u.first)
        },
    )

    private fun extents(region: Region, angle: Double, cx: Float, cy: Float): Pair<Pair<Float, Float>, Pair<Float, Float>> {
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        var u0 = Float.POSITIVE_INFINITY
        var u1 = Float.NEGATIVE_INFINITY
        var v0 = Float.POSITIVE_INFINITY
        var v1 = Float.NEGATIVE_INFINITY
        for (i in region.xs.indices) {
            val dx = region.xs[i] - cx
            val dy = region.ys[i] - cy
            val u = dx * c + dy * s + cx
            val v = dy * c - dx * s + cy
            u0 = min(u0, u); u1 = max(u1, u); v0 = min(v0, v); v1 = max(v1, v)
        }
        return (u0 to u1) to (v0 to v1)
    }

    private fun orientedBox(region: Region, pageAngle: Double, frame: PageFrame, scaleX: Float, scaleY: Float): TextBox {
        val deviation = axialDifference(region.angle, pageAngle)
        // Near the page angle a region's own axis is trusted only when it is clearly a line; far
        // from it, any line-shaped region is a word turned on its own and must be cut along itself.
        val own = region.xs.size >= 20 && if (abs(deviation) < MAX_OWN_AXIS_DEVIATION) {
            region.elongation >= OWN_AXIS_ELONGATION
        } else {
            region.elongation >= ANGLE_VOTE_ELONGATION
        }
        val axis = if (own) pageAngle + deviation else pageAngle
        val axisFrame = PageFrame(axis.toFloat(), frame.centerX, frame.centerY)
        val (u, v) = extents(region, axis, frame.centerX, frame.centerY)
        val u0 = u.first - scaleX / 2
        val u1 = u.second + scaleX / 2
        val v0 = v.first - scaleY / 2
        val v1 = v.second + scaleY / 2
        val w = u1 - u0
        val h = v1 - v0
        val grow = w * h * UNCLIP_RATIO_DB / (2 * (w + h))
        val corners = axisFrame.corners(u0 - grow, v0 - grow, u1 + grow, v1 + grow)
        // Same rectangle, placed in page coordinates for ordering.
        val sx = axisFrame.toSourceX((u0 + u1) / 2, (v0 + v1) / 2)
        val sy = axisFrame.toSourceY((u0 + u1) / 2, (v0 + v1) / 2)
        val pu = frame.toPageU(sx, sy)
        val pv = frame.toPageV(sx, sy)
        val halfW = w / 2 + grow
        val halfH = h / 2 + grow
        return TextLayout.roundBox(pu - halfW, pv - halfH, pu + halfW, pv + halfH, region.score, corners)
    }

    /** The boxes alone, for callers that do not report on what was discarded. */
    fun extractBoxes(
        probability: FloatArray,
        mapWidth: Int,
        mapHeight: Int,
        scaleX: Float,
        scaleY: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): List<TextBox> =
        extract(probability, mapWidth, mapHeight, scaleX, scaleY, sourceWidth, sourceHeight).boxes

    /**
     * @param probability row-major probability map of size [mapWidth] x [mapHeight].
     * @param scaleX maps map coordinates back to source-image pixels.
     */
    fun extract(
        probability: FloatArray,
        mapWidth: Int,
        mapHeight: Int,
        scaleX: Float,
        scaleY: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ): Detection {
        if (mapWidth <= 0 || mapHeight <= 0) return Detection(emptyList(), Census.EMPTY)
        require(probability.size >= mapWidth * mapHeight) {
            "probability map smaller than its declared size"
        }

        val visited = BooleanArray(mapWidth * mapHeight)
        val boxes = mutableListOf<TextBox>()
        val stack = ArrayDeque<Int>()

        var regionsFound = 0
        var tooSmall = 0
        var tooTall = 0
        var lowScore = 0
        var degenerate = 0
        var largestRejected: RejectedRegion? = null
        var largestRejectedArea = 0

        fun reject(
            reason: String,
            minX: Int,
            minY: Int,
            width: Int,
            height: Int,
            score: Float,
        ) {
            val area = width * height
            if (area <= largestRejectedArea) return
            largestRejectedArea = area
            largestRejected = RejectedRegion(
                reason = reason,
                widthFraction = width.toFloat() / mapWidth,
                heightFraction = height.toFloat() / mapHeight,
                centreXFraction = (minX + width / 2f) / mapWidth,
                centreYFraction = (minY + height / 2f) / mapHeight,
                score = score,
            )
        }

        for (start in 0 until mapWidth * mapHeight) {
            if (visited[start] || probability[start] < BINARY_THRESHOLD) continue

            // Iterative flood fill: a full-screen paragraph can be tens of thousands of pixels and
            // recursion would overflow the stack on exactly the dense pages this app exists for.
            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            var sum = 0.0
            var count = 0

            stack.addLast(start)
            visited[start] = true
            while (stack.isNotEmpty()) {
                val index = stack.removeLast()
                val x = index % mapWidth
                val y = index / mapWidth
                minX = min(minX, x); maxX = max(maxX, x)
                minY = min(minY, y); maxY = max(maxY, y)
                sum += probability[index]
                count++

                if (x > 0) push(stack, visited, probability, index - 1)
                if (x < mapWidth - 1) push(stack, visited, probability, index + 1)
                if (y > 0) push(stack, visited, probability, index - mapWidth)
                if (y < mapHeight - 1) push(stack, visited, probability, index + mapWidth)
            }

            val regionWidth = maxX - minX + 1
            val regionHeight = maxY - minY + 1
            regionsFound++
            val score = (sum / count).toFloat()
            if (regionWidth < MIN_REGION_SIDE || regionHeight < MIN_REGION_SIDE) {
                tooSmall++
                reject("below_minimum_side", minX, minY, regionWidth, regionHeight, score)
                continue
            }
            // A scrollbar, a table rule or a window divider is a text-like blob to a detector, and
            // because it spans the whole screen it lands on every row at once and drags unrelated
            // rows together. No glyph is this much taller than it is wide — a bare Arabic alif is
            // about five to one — so the bar is well clear of anything real.
            if (regionHeight > regionWidth * MAX_HEIGHT_TO_WIDTH_RATIO) {
                tooTall++
                reject("taller_than_wide_limit", minX, minY, regionWidth, regionHeight, score)
                continue
            }

            if (score < BOX_SCORE_THRESHOLD) {
                lowScore++
                reject("mean_probability_below_threshold", minX, minY, regionWidth, regionHeight, score)
                continue
            }

            val grow = (min(regionWidth, regionHeight) * UNCLIP_RATIO).roundToInt()
            val left = ((minX - grow) * scaleX).roundToInt().coerceIn(0, sourceWidth)
            val top = ((minY - grow) * scaleY).roundToInt().coerceIn(0, sourceHeight)
            val right = ((maxX + 1 + grow) * scaleX).roundToInt().coerceIn(0, sourceWidth)
            val bottom = ((maxY + 1 + grow) * scaleY).roundToInt().coerceIn(0, sourceHeight)
            if (right - left < 2 || bottom - top < 2) {
                degenerate++
                reject("empty_after_scaling", minX, minY, regionWidth, regionHeight, score)
                continue
            }

            boxes += TextBox(left, top, right, bottom, score)
        }

        val heights = boxes.map { it.bottom - it.top }.sorted()
        return Detection(
            boxes = boxes,
            census = Census(
                regionsFound = regionsFound,
                accepted = boxes.size,
                rejectedTooSmall = tooSmall,
                rejectedTooTall = tooTall,
                rejectedLowScore = lowScore,
                rejectedDegenerate = degenerate,
                largestRejected = largestRejected,
                acceptedHeightP10 = heights.percentile(0.10),
                acceptedHeightMedian = heights.percentile(0.50),
                acceptedHeightP90 = heights.percentile(0.90),
            ),
        )
    }

    private fun List<Int>.percentile(fraction: Double): Int {
        if (isEmpty()) return 0
        val index = ((size - 1) * fraction).roundToInt().coerceIn(0, size - 1)
        return this[index]
    }

    private fun push(
        stack: ArrayDeque<Int>,
        visited: BooleanArray,
        probability: FloatArray,
        index: Int,
    ) {
        if (!visited[index] && probability[index] >= BINARY_THRESHOLD) {
            visited[index] = true
            stack.addLast(index)
        }
    }
}
