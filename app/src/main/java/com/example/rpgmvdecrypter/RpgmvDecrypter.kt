package com.example.rpgmvdecrypter

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object RpgmvDecrypter {

    /** RPG Maker MV / MZ 加密文件固定的 16 字节头 */
    private val HEADER = byteArrayOf(
        0x52, 0x50, 0x47, 0x4D, 0x56, 0x00, 0x00, 0x00,
        0x03, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    /** 加密扩展名 -> 解密后的扩展名（图片 + 音频 + 视频，MV 与 MZ 全覆盖） */
    val EXT_MAP = mapOf(
        ".rpgmvp" to ".png",
        ".rpgmvo" to ".ogg",
        ".rpgmvm" to ".m4a",
        ".rpgmvv" to ".webm",
        ".png_" to ".png",
        ".ogg_" to ".ogg",
        ".m4a_" to ".m4a",
        ".webm_" to ".webm"
    )

    fun isEncryptedName(name: String): Boolean =
        EXT_MAP.keys.any { name.endsWith(it, ignoreCase = true) }

    fun decryptedName(name: String): String {
        for ((k, v) in EXT_MAP) {
            if (name.endsWith(k, ignoreCase = true)) return name.dropLast(k.length) + v
        }
        return name
    }

    /** System.json 里的 32 位十六进制 encryptionKey -> 16 字节 key */
    fun hexToKey(hex: String): ByteArray {
        val s = hex.trim().lowercase().removePrefix("0x")
        require(s.length == 32) { "encryptionKey 必须是 32 位十六进制字符串" }
        return ByteArray(16) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /** 解密一个流：跳过 16 字节头，之后每字节与 key 循环异或 */
    fun decrypt(input: InputStream, output: OutputStream, key: ByteArray) {
        val header = ByteArray(16)
        var got = 0
        while (got < 16) {
            val n = input.read(header, got, 16 - got)
            if (n < 0) throw IOException("文件过短，不是有效的加密文件")
            got += n
        }
        if (!header.contentEquals(HEADER)) throw IOException("文件头不是 RPGMV，可能未加密")

        val buf = ByteArray(64 * 1024)
        var pos = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            for (i in 0 until n) {
                buf[i] = (buf[i].toInt() xor key[(pos % key.size).toInt()].toInt()).toByte()
                pos++
            }
            output.write(buf, 0, n)
        }
        output.flush()
    }

    /** 直接解密整个 zip：把包内所有加密资源解开，写成新的 zip 流，返回解密文件数 */
    fun decryptZipFile(srcZip: File, out: OutputStream, key: ByteArray): Int {
        var count = 0
        ZipFile(srcZip).use { zf ->
            ZipOutputStream(out).use { zos ->
                for (e in zf.entries()) {
                    if (e.isDirectory) continue
                    if (!isEncryptedName(e.name)) continue
                    zos.putNextEntry(ZipEntry(decryptedName(e.name)))
                    zf.getInputStream(e).use { ins -> decrypt(ins, zos, key) }
                    zos.closeEntry()
                    count++
                }
            }
        }
        return count
    }
}
