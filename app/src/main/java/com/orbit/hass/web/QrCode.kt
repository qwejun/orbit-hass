package com.orbit.hass.web

/**
 * Minimal pure-Kotlin QR Code encoder (byte mode, EC level M, versions 1..10).
 *
 * The algorithm mirrors the well-known Nayuki reference implementation and was verified
 * matrix-for-matrix against the Python `qrcode` library for the URL shapes Orbit shows.
 * Enough capacity for "http://192.168.100.200:8785/?k=9999" (V3) up to 213 bytes (V10).
 */
object QrCode {

    private val ECC_PER_BLOCK = intArrayOf(0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
    private val NUM_BLOCKS = intArrayOf(0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)
    private val TOTAL_CODEWORDS = intArrayOf(0, 26, 44, 70, 100, 134, 172, 196, 242, 292, 346)
    private val ALIGN_POS = arrayOf(
        intArrayOf(),
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50)
    )

    fun encode(text: String): Array<BooleanArray> {
        val data = text.toByteArray(Charsets.UTF_8)
        val version = pickVersion(data.size)
        val dataWords = TOTAL_CODEWORDS[version] - NUM_BLOCKS[version] * ECC_PER_BLOCK[version]

        // Build bit stream: mode 0100, char count, bytes, terminator, pad bytes.
        val bits = ArrayList<Int>(dataWords * 8)
        fun append(value: Int, n: Int) {
            for (i in n - 1 downTo 0) bits.add((value shr i) and 1)
        }
        append(4, 4)
        append(data.size, if (version <= 9) 8 else 16)
        for (b in data) append(b.toInt() and 0xFF, 8)
        val capBits = dataWords * 8
        repeat(minOf(4, capBits - bits.size)) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)
        val pad = intArrayOf(0xEC, 0x11)
        var pi = 0
        while (bits.size < capBits) {
            append(pad[pi % 2], 8)
            pi++
        }
        val codewords = IntArray(bits.size / 8)
        for (i in codewords.indices) {
            var v = 0
            for (j in 0 until 8) v = (v shl 1) or bits[i * 8 + j]
            codewords[i] = v
        }

        val allCodewords = addEccAndInterleave(codewords, version)
        val qr = Matrix(version)
        qr.drawFunctionPatterns()
        qr.drawCodewords(allCodewords)

        var bestMask = 0
        var bestScore = Int.MAX_VALUE
        for (mask in 0 until 8) {
            qr.applyMask(mask)
            qr.drawFormatBits(mask)
            val score = qr.penaltyScore()
            if (score < bestScore) {
                bestScore = score
                bestMask = mask
            }
            qr.applyMask(mask)
        }
        qr.applyMask(bestMask)
        qr.drawFormatBits(bestMask)
        return qr.modules
    }

    private fun pickVersion(byteLen: Int): Int {
        for (v in 1..10) {
            val dataWords = TOTAL_CODEWORDS[v] - NUM_BLOCKS[v] * ECC_PER_BLOCK[v]
            val countBits = if (v <= 9) 8 else 16
            val capBytes = (dataWords * 8 - 4 - countBits) / 8
            if (byteLen <= capBytes) return v
        }
        throw IllegalArgumentException("text too long for QR v1-10")
    }

    private fun gfMul(x0: Int, y0: Int): Int {
        var x = x0
        var y = y0
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z shr 7) * 0x11D)
            z = z xor (((y shr i) and 1) * x)
        }
        return z
    }

    private fun rsDivisor(degree: Int): IntArray {
        val result = IntArray(degree)
        result[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (j in 0 until degree) {
                result[j] = gfMul(result[j], root)
                if (j + 1 < degree) result[j] = result[j] xor result[j + 1]
            }
            root = gfMul(root, 0x02)
        }
        return result
    }

    private fun rsRemainder(data: IntArray, divisor: IntArray): IntArray {
        val result = IntArray(divisor.size)
        for (b in data) {
            val factor = b xor result[0]
            System.arraycopy(result, 1, result, 0, result.size - 1)
            result[result.size - 1] = 0
            for (i in divisor.indices) result[i] = result[i] xor gfMul(divisor[i], factor)
        }
        return result
    }

    private fun addEccAndInterleave(data: IntArray, version: Int): IntArray {
        val numBlocks = NUM_BLOCKS[version]
        val eccLen = ECC_PER_BLOCK[version]
        val rawCodewords = TOTAL_CODEWORDS[version]
        val numShortBlocks = numBlocks - rawCodewords % numBlocks
        val shortBlockLen = rawCodewords / numBlocks
        val div = rsDivisor(eccLen)
        val blocks = Array(numBlocks) { IntArray(shortBlockLen + 1) }
        var k = 0
        for (i in 0 until numBlocks) {
            val dataLen = shortBlockLen - eccLen + (if (i < numShortBlocks) 0 else 1)
            val dat = data.copyOfRange(k, k + dataLen)
            k += dataLen
            val block = blocks[i]
            System.arraycopy(dat, 0, block, 0, dataLen)
            val ecc = rsRemainder(dat, div)
            System.arraycopy(ecc, 0, block, shortBlockLen + 1 - eccLen, eccLen)
        }
        val result = IntArray(rawCodewords)
        var idx = 0
        for (i in blocks[0].indices) {
            for (j in 0 until numBlocks) {
                if (i != shortBlockLen - eccLen || j >= numShortBlocks) {
                    result[idx++] = blocks[j][i]
                }
            }
        }
        return result
    }

    private class Matrix(val version: Int) {
        val size = version * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        private val isFunction = Array(size) { BooleanArray(size) }

        fun setFunction(x: Int, y: Int, dark: Boolean) {
            modules[y][x] = dark
            isFunction[y][x] = true
        }

        private fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    val xx = cx + dx
                    val yy = cy + dy
                    if (xx in 0 until size && yy in 0 until size) {
                        setFunction(xx, yy, dist != 2 && dist != 4)
                    }
                }
            }
        }

        private fun drawAlign(cx: Int, cy: Int) {
            for (dy in -2..2) {
                for (dx in -2..2) {
                    setFunction(cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
                }
            }
        }

        fun drawFunctionPatterns() {
            for (i in 0 until size) {
                setFunction(6, i, i % 2 == 0)
                setFunction(i, 6, i % 2 == 0)
            }
            drawFinder(3, 3)
            drawFinder(size - 4, 3)
            drawFinder(3, size - 4)
            val pos = ALIGN_POS[version]
            for (i in pos.indices) {
                for (j in pos.indices) {
                    if ((i == 0 && j == 0) || (i == 0 && j == pos.size - 1) || (i == pos.size - 1 && j == 0)) continue
                    drawAlign(pos[i], pos[j])
                }
            }
            drawFormatBits(0)
            drawVersionBits()
        }

        fun drawFormatBits(mask: Int) {
            // EC level M -> format bits 00
            val data = mask
            var rem = data
            repeat(10) { rem = (rem shl 1) xor ((rem shr 9) * 0x537) }
            val bits = ((data shl 10) or rem) xor 0x5412
            for (i in 0..5) setFunction(8, i, ((bits shr i) and 1) != 0)
            setFunction(8, 7, ((bits shr 6) and 1) != 0)
            setFunction(8, 8, ((bits shr 7) and 1) != 0)
            setFunction(7, 8, ((bits shr 8) and 1) != 0)
            for (i in 9..14) setFunction(14 - i, 8, ((bits shr i) and 1) != 0)
            for (i in 0..7) setFunction(size - 1 - i, 8, ((bits shr i) and 1) != 0)
            for (i in 8..14) setFunction(8, size - 15 + i, ((bits shr i) and 1) != 0)
            setFunction(8, size - 8, true)
        }

        private fun drawVersionBits() {
            if (version < 7) return
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem shr 11) * 0x1F25) }
            val bits = (version shl 12) or rem
            for (i in 0 until 18) {
                val bit = ((bits shr i) and 1) != 0
                val a = size - 11 + i % 3
                val b = i / 3
                setFunction(a, b, bit)
                setFunction(b, a, bit)
            }
        }

        fun drawCodewords(data: IntArray) {
            var i = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (vert in 0 until size) {
                    for (j in 0 until 2) {
                        val x = right - j
                        val upward = ((right + 1) and 2) == 0
                        val y = if (upward) size - 1 - vert else vert
                        if (!isFunction[y][x] && i < data.size * 8) {
                            modules[y][x] = ((data[i shr 3] shr (7 - (i and 7))) and 1) != 0
                            i++
                        }
                    }
                }
                right -= 2
            }
        }

        fun applyMask(mask: Int) {
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val invert = when (mask) {
                        0 -> (x + y) % 2 == 0
                        1 -> y % 2 == 0
                        2 -> x % 3 == 0
                        3 -> (x + y) % 3 == 0
                        4 -> (x / 3 + y / 2) % 2 == 0
                        5 -> (x * y) % 2 + (x * y) % 3 == 0
                        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                        else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                    }
                    if (invert && !isFunction[y][x]) modules[y][x] = !modules[y][x]
                }
            }
        }

        fun penaltyScore(): Int {
            var result = 0
            // Rule 1: runs of five or more same-colour modules
            for (y in 0 until size) {
                var run = 1
                for (x in 1 until size) {
                    if (modules[y][x] == modules[y][x - 1]) run++ else {
                        if (run >= 5) result += run - 2
                        run = 1
                    }
                }
                if (run >= 5) result += run - 2
            }
            for (x in 0 until size) {
                var run = 1
                for (y in 1 until size) {
                    if (modules[y][x] == modules[y - 1][x]) run++ else {
                        if (run >= 5) result += run - 2
                        run = 1
                    }
                }
                if (run >= 5) result += run - 2
            }
            // Rule 2: 2x2 blocks
            for (y in 0 until size - 1) {
                for (x in 0 until size - 1) {
                    val c = modules[y][x]
                    if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) result += 3
                }
            }
            // Rule 3: finder-like pattern with 4 light modules on one side
            val pattern = booleanArrayOf(true, false, true, true, true, false, true)
            fun countFinder(row: BooleanArray): Int {
                var cnt = 0
                for (i in 0..row.size - 7) {
                    var match = true
                    for (k in 0..6) {
                        if (row[i + k] != pattern[k]) {
                            match = false
                            break
                        }
                    }
                    if (!match) continue
                    var before = i >= 4
                    if (before) for (k in 1..4) if (row[i - k]) before = false
                    var after = i + 11 <= row.size
                    if (after) for (k in 0..3) if (row[i + 7 + k]) after = false
                    if (before || after) cnt++
                }
                return cnt
            }
            for (y in 0 until size) result += 40 * countFinder(modules[y])
            for (x in 0 until size) {
                val col = BooleanArray(size) { y -> modules[y][x] }
                result += 40 * countFinder(col)
            }
            // Rule 4: dark/light balance
            var dark = 0
            for (y in 0 until size) for (x in 0 until size) if (modules[y][x]) dark++
            val total = size * size
            val k = (kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1
            result += k * 10
            return result
        }
    }
}
