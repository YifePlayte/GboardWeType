package io.github.yifeplayte.weboard.hook.utils.cloud

import java.math.BigInteger
import java.util.Base64

/**
 * Minimal secp128r1 ECDH used by the WeChat IME cloud identity.
 *
 * The identity stores a PKCS#8 EC private key and the server's uncompressed
 * public point. The shared secret is the x coordinate of `d * Q`, written as
 * uppercase hex (32 ASCII characters), matching the official client.
 */
object Secp128r1 {
    private val P = BigInteger("FFFFFFFDFFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val A = BigInteger("FFFFFFFDFFFFFFFFFFFFFFFFFFFFFFFC", 16)
    private val B = BigInteger("E87579C11079F43DD824993C2CEE5ED3", 16)
    private val GX = BigInteger("161FF7528B899B2D0C28607CA52C5B86", 16)
    private val GY = BigInteger("CF5AC8395BAFEB13C02DA292DDED7A83", 16)
    private val N = BigInteger("FFFFFFFE0000000075A30D1B9038A115", 16)
    private val G = Point(GX, GY)

    data class KeyPair(val privatePem: String, val publicKeyHex: String)

    fun generateKeyPair(): KeyPair {
        var scalar: BigInteger
        do {
            scalar = BigInteger(128, java.security.SecureRandom()).mod(N)
        } while (scalar.signum() == 0)
        val point = multiply(G, scalar) ?: error("invalid key pair")
        val public = byteArrayOf(4) + fixed(point.x) + fixed(point.y)
        return KeyPair(encodePkcs8(scalar, public), public.toHexUpper())
    }

    fun publicKeyHex(privatePem: String): String {
        val scalar = parsePrivateScalar(privatePem)
        val point = multiply(G, scalar) ?: error("invalid private key")
        return (byteArrayOf(4) + fixed(point.x) + fixed(point.y)).toHexUpper()
    }

    private fun fixed(value: BigInteger): ByteArray {
        val hex = value.toString(16).padStart(32, '0')
        return ByteArray(16) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    private fun encodePkcs8(scalar: BigInteger, publicPoint: ByteArray): String {
        val der = hexBytes(
            "3054" +
                "020100" +
                "3010" +
                "06072A8648CE3D0201" +
                "06052B8104001C" +
                "043D" +
                "303B" +
                "020101" +
                "0410" + scalar.toString(16).padStart(32, '0') +
                "A124" +
                "032200" +
                publicPoint.toHexUpper()
        )
        val base64 = java.util.Base64.getEncoder().encodeToString(der)
        val wrapped = base64.chunked(64).joinToString("\n")
        return "-----BEGIN PRIVATE KEY-----\n$wrapped\n-----END PRIVATE KEY-----\n"
    }

    private fun ByteArray.toHexUpper(): String = joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private fun hexBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "odd hex length" }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    fun deriveSharedKey(privatePem: String, serverKeyHex: String): ByteArray {
        val scalar = parsePrivateScalar(privatePem)
        require(scalar.signum() > 0 && scalar < N) { "invalid private scalar" }
        val point = parsePoint(serverKeyHex)
        val shared = multiply(point, scalar) ?: error("ECDH produced infinity")
        val hex = shared.x.toString(16).uppercase().padStart(32, '0')
        return hex.toByteArray(Charsets.US_ASCII)
    }

    private fun parsePrivateScalar(pem: String): BigInteger {
        val base64 = pem.lineSequence()
            .filterNot { it.startsWith("-----") }
            .joinToString("")
        val der = Base64.getDecoder().decode(base64)
        val pkcs8 = Der(der).readTlv().second
        val body = Der(pkcs8)
        body.readTlv() // version
        body.readTlv() // algorithm
        val ecPrivateKey = body.readTlv().second
        val ecSequence = Der(ecPrivateKey).readTlv().second
        val ec = Der(ecSequence)
        ec.readTlv() // version
        val scalar = ec.readTlv().second
        require(scalar.size == 16) { "unexpected secp128r1 scalar size ${scalar.size}" }
        return BigInteger(1, scalar)
    }

    private fun parsePoint(hex: String): Point {
        val bytes = hexToBytes(hex)
        require(bytes.size == 33 && bytes[0] == 4.toByte()) { "unexpected server point" }
        val x = BigInteger(1, bytes.copyOfRange(1, 17))
        val y = BigInteger(1, bytes.copyOfRange(17, 33))
        require(x < P && y < P) { "server point out of range" }
        require(y * y % P == (x * x * x + A * x + B) % P) { "server point not on curve" }
        return Point(x, y)
    }

    private fun multiply(point: Point, scalar: BigInteger): Point? {
        var result: Point? = null
        var addend: Point? = point
        var value = scalar
        while (value.signum() > 0) {
            if (value.testBit(0)) result = add(result, addend)
            addend = add(addend, addend)
            value = value.shiftRight(1)
        }
        return result
    }

    private fun add(left: Point?, right: Point?): Point? {
        if (left == null) return right
        if (right == null) return left
        if (left.x == right.x) {
            if ((left.y + right.y) % P == BigInteger.ZERO) return null
            val lambda = ((left.x * left.x * BigInteger.valueOf(3) + A) *
                (left.y.shiftLeft(1).modInverse(P))).mod(P)
            val x = (lambda * lambda - left.x.shiftLeft(1)).mod(P)
            val y = (lambda * (left.x - x) - left.y).mod(P)
            return Point(x, y)
        }
        val lambda = ((right.y - left.y) * (right.x - left.x).modInverse(P)).mod(P)
        val x = (lambda * lambda - left.x - right.x).mod(P)
        val y = (lambda * (left.x - x) - left.y).mod(P)
        return Point(x, y)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "odd hex length" }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private data class Point(val x: BigInteger, val y: BigInteger)

    private class Der(private val bytes: ByteArray) {
        private var position = 0

        fun readTlv(): Pair<Int, ByteArray> {
            val tag = bytes[position++].toInt() and 0xFF
            var length = bytes[position++].toInt() and 0xFF
            if (length and 0x80 != 0) {
                val count = length and 0x7F
                length = 0
                repeat(count) {
                    length = (length shl 8) or (bytes[position++].toInt() and 0xFF)
                }
            }
            require(length >= 0 && position + length <= bytes.size) { "truncated DER" }
            val value = bytes.copyOfRange(position, position + length)
            position += length
            return tag to value
        }
    }
}
