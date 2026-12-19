package com.example.rpgmvdecrypter

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

class MainActivity : AppCompatActivity() {

    private lateinit var logView: TextView
    private lateinit var keyEdit: EditText
    private var srcUri: Uri? = null
    private var zipFile: File? = null
    private var running = false

    // ---------- 目录模式 ----------

    private val pickDir = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) { }
        srcUri = uri
        log("已选择目录：${uri.lastPathSegment ?: uri}")
        lifecycleScope.launch {
            val key = withContext(Dispatchers.IO) { readKeyFromTree(uri) }
            if (key != null) {
                keyEdit.setText(key)
                log("已从 System.json 自动读取 encryptionKey")
            } else {
                log("未找到 System.json，请手动填写 encryptionKey")
            }
        }
    }

    // ---------- zip 模式 ----------

    private val pickZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        if (running) { log("正在处理中，请稍候…"); return@registerForActivityResult }
        log("已选择 zip：${uri.lastPathSegment ?: uri}")
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                try { copyToCache(uri) } catch (e: Exception) { log("读取 zip 失败：${e.message}"); null }
            }
            if (f == null) return@launch
            zipFile = f
            if (keyEdit.text.isBlank()) {
                val k = withContext(Dispatchers.IO) { readKeyFromZip(f) }
                if (k != null) { keyEdit.setText(k); log("已从 zip 内 System.json 读取 encryptionKey") }
            }
            if (keyEdit.text.toString().trim().length != 32) {
                log("请填写 32 位 encryptionKey 后再选一次 zip")
                return@launch
            }
            createZipDoc.launch("decrypted.zip")
        }
    }

    private val createZipDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { outUri ->
        if (outUri == null) return@registerForActivityResult
        val zf = zipFile ?: return@registerForActivityResult
        if (running) return@registerForActivityResult
        running = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { doDecryptZip(zf, outUri) }
            } catch (e: Exception) {
                log("出错：${e.message}")
            } finally {
                running = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        logView = findViewById(R.id.tvLog)
        keyEdit = findViewById(R.id.editKey)

        findViewById<Button>(R.id.btnPickSrc).setOnClickListener { pickDir.launch(null) }
        findViewById<Button>(R.id.btnDecrypt).setOnClickListener { startDecrypt() }
        findViewById<Button>(R.id.btnPickZip).setOnClickListener { pickZip.launch(arrayOf("*/*")) }
    }

    private fun log(msg: String) {
        runOnUiThread {
            logView.append("$msg\n")
            val sv = logView.parent as? ScrollView
            sv?.post { sv.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun startDecrypt() {
        if (running) return
        if (srcUri == null) { log("请先选择游戏目录"); return }
        running = true
        lifecycleScope.launch {
            try { doDecrypt() }
            catch (e: Exception) { log("出错：${e.message}") }
            finally { running = false }
        }
    }

    private suspend fun doDecrypt() = withContext(Dispatchers.IO) {
        val uri = srcUri!!
        val root = DocumentFile.fromTreeUri(this@MainActivity, uri)
            ?: run { log("无法打开目录"); return@withContext }

        val keyHex = keyEdit.text.toString().trim().ifEmpty { readKeyFromTree(uri) ?: "" }
        val key = try { RpgmvDecrypter.hexToKey(keyHex) }
                  catch (e: Exception) { log(e.message ?: "密钥错误"); return@withContext }

        val files = ArrayList<DocumentFile>()
        collect(root, files)
        log("共找到 ${files.size} 个加密文件")
        if (files.isEmpty()) return@withContext

        val outDir = root.findFile("decrypted")?.takeIf { it.isDirectory }
            ?: root.createDirectory("decrypted")
        if (outDir == null) { log("无法创建输出目录 decrypted/"); return@withContext }

        var ok = 0; var err = 0
        for (f in files) {
            val name = f.name ?: continue
            try {
                val outName = RpgmvDecrypter.decryptedName(name)
                val outDoc = outDir.createFile("application/octet-stream", outName)
                    ?: throw IOException("无法创建 $outName")
                contentResolver.openInputStream(f.uri)!!.use { ins ->
                    contentResolver.openOutputStream(outDoc.uri, "wt")!!.use { outs ->
                        RpgmvDecrypter.decrypt(ins, outs, key)
                    }
                }
                ok++
            } catch (e: Exception) {
                err++
                log("失败：$name -> ${e.message}")
            }
            if ((ok + err) % 20 == 0) log("进度：${ok + err}/${files.size}")
        }
        log("完成：成功 $ok，失败 $err → 输出在 decrypted/ 目录")
    }

    private fun doDecryptZip(zip: File, outUri: Uri) {
        val key = RpgmvDecrypter.hexToKey(keyEdit.text.toString().trim())
        var count = 0
        contentResolver.openOutputStream(outUri, "wt")!!.use { outs ->
            count = RpgmvDecrypter.decryptZipFile(zip, outs, key)
        }
        log("zip 解密完成：共 $count 个文件（已保存到所选位置）")
    }

    private fun copyToCache(uri: Uri): File {
        val f = File(cacheDir, "input.zip")
        contentResolver.openInputStream(uri)!!.use { ins ->
            f.outputStream().use { outs -> ins.copyTo(outs) }
        }
        return f
    }

    private fun readKeyFromZip(zip: File): String? {
        try {
            ZipFile(zip).use { zf ->
                val e = zf.entries().asSequence().firstOrNull {
                    !it.isDirectory && it.name.substringAfterLast('/').equals("System.json", ignoreCase = true)
                } ?: return null
                val text = zf.getInputStream(e).bufferedReader().use { it.readText() }
                val key = JSONObject(text).optString("encryptionKey", "")
                if (key.length == 32) return key
            }
        } catch (_: Exception) { }
        return null
    }

    private fun collect(dir: DocumentFile, out: MutableList<DocumentFile>) {
        for (f in dir.listFiles()) {
            if (f.isDirectory) collect(f, out)
            else if (f.name?.let { RpgmvDecrypter.isEncryptedName(it) } == true) out.add(f)
        }
    }

    private fun readKeyFromTree(uri: Uri): String? {
        val root = DocumentFile.fromTreeUri(this, uri) ?: return null
        return searchSystemJson(root)
    }

    private fun searchSystemJson(dir: DocumentFile): String? {
        for (f in dir.listFiles()) {
            if (f.isDirectory) {
                val r = searchSystemJson(f)
                if (r != null) return r
            } else if (f.name?.equals("System.json", ignoreCase = true) == true) {
                try {
                    val text = contentResolver.openInputStream(f.uri)
                        ?.bufferedReader()?.use { it.readText() } ?: continue
                    val key = JSONObject(text).optString("encryptionKey", "")
                    if (key.length == 32) return key
                } catch (_: Exception) { }
            }
        }
        return null
    }
}
