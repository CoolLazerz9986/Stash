// Path: tests/jvm/Crypt15Test.kt
// Checks Crypt15.kt on a plain JVM against files encrypted by Java's own AES-GCM. Needs only a JDK and Kotlin:
//   kotlinc android/app/src/main/java/app/stash/android/Crypt15.kt tests/jvm/Crypt15Test.kt -include-runtime -d /tmp/c15.jar
//   java -jar /tmp/c15.jar
// Not checked: a file cut off in the middle. Crypt15.decrypt does not reject one yet (found with this test).
package app.stash.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.DeflaterOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.system.exitProcess

/** Crypt15.kt throws this; the app declares it in StashApi.kt, which needs Android libraries and is not compiled here. */
class UploadCancelled : Exception("cancelled")

private var passed = 0
private var failed = 0

private fun check(name: String, ok: Boolean) {
    if (ok) passed++ else failed++
    println((if (ok) "PASS " else "FAIL ") + name)
}

private val random = Random(15)
private fun bytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

/** Builds a crypt15 file: size byte, optional 0x01, protobuf header with the IV, AES-GCM(zlib(plain)), tag, 16 MD5 bytes. */
private fun make(plain: ByteArray, root: ByteArray, marker: Boolean): ByteArray {
    val iv = bytes(16)
    val inner = byteArrayOf(0x0A, 16) + iv                       // field 1, 16 bytes
    val header = byteArrayOf(0x08, 1, 0x1A, inner.size.toByte()) + inner // field 1 (a number), field 3 (c15_iv)
    val zipped = ByteArrayOutputStream().also { b -> DeflaterOutputStream(b).use { it.write(plain) } }.toByteArray()
    val gcm = Cipher.getInstance("AES/GCM/NoPadding")
    gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(Crypt15.deriveKey(root), "AES"), GCMParameterSpec(128, iv))
    val sealed = gcm.doFinal(zipped)                             // ciphertext followed by the tag
    val start = if (marker) byteArrayOf(header.size.toByte(), 1) else byteArrayOf(header.size.toByte())
    return start + header + sealed + ByteArray(16)
}

private fun open(file: ByteArray, key: ByteArray, cancelled: () -> Boolean = { false }): ByteArray {
    val out = ByteArrayOutputStream()
    Crypt15.decrypt(ByteArrayInputStream(file), file.size.toLong(), key, out, cancelled)
    return out.toByteArray()
}

private inline fun <reified T : Throwable> throws(block: () -> Unit): Boolean =
    try { block(); false } catch (e: Throwable) { e is T }

fun main() {
    val key = bytes(32)
    val hex = key.joinToString("") { "%02x".format(it) }
    check("parseKey reads 64 hex digits", Crypt15.parseKey(hex)?.contentEquals(key) == true)
    check("parseKey accepts upper case, spaces and dashes", Crypt15.parseKey(hex.uppercase().chunked(4).joinToString(" - "))?.contentEquals(key) == true)
    check("parseKey rejects a short key", Crypt15.parseKey(hex.dropLast(1)) == null)
    check("parseKey rejects non-hex", Crypt15.parseKey("g" + hex.drop(1)) == null)
    for (size in intArrayOf(0, 1, 1000, 65_536, 300_000)) { // random bytes do not shrink: the big one spans several 64 KB pieces
        val plain = bytes(size)
        check("round trip, $size bytes", open(make(plain, key, true), key).contentEquals(plain))
    }
    val plain = bytes(200_000)
    val file = make(plain, key, false)
    check("round trip without the 0x01 byte", open(file, key).contentEquals(plain))
    check("wrong key is refused", throws<WrongKeyException> { open(file, bytes(32)) })
    check("empty file is refused", throws<WrongKeyException> { open(ByteArray(0), key) })
    check("cancel stops the work", throws<UploadCancelled> { open(file, key) { true } })
    println("RESULT: $passed passed, $failed failed")
    if (failed > 0) exitProcess(1)
}
