package com.local.lockwall

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    companion object {
        private const val REQ_VIDEO = 101
        private const val REQ_PHOTO = 102
        const val VIDEO_FILENAME = "lock_video.mp4"
        const val PHOTO_FILENAME = "home_photo.img"
    }

    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(64, 64, 64, 64)
        }

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 48)
        }

        val btnVideo = makeButton("1. Escolher Vídeo (Bloqueio)") {
            pickMedia("video/*", REQ_VIDEO)
        }

        val btnPhoto = makeButton("2. Escolher Foto (Tela Inicial)") {
            pickMedia("image/*", REQ_PHOTO)
        }

        val btnApply = makeButton("3. Aplicar Papel de Parede") {
            val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    ComponentName(this@MainActivity, LockVideoWallpaperService::class.java)
                )
            }
            startActivity(intent)
        }

        root.addView(statusText)
        root.addView(btnVideo)
        root.addView(btnPhoto)
        root.addView(btnApply)
        setContentView(root)

        updateStatus()
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 16, 0, 16) }
            setOnClickListener { onClick() }
        }
    }

    private fun pickMedia(mime: String, reqCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
        }
        startActivityForResult(intent, reqCode)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return

        val targetName = when (requestCode) {
            REQ_VIDEO -> VIDEO_FILENAME
            REQ_PHOTO -> PHOTO_FILENAME
            else -> return
        }

        Toast.makeText(this, "Salvando arquivo...", Toast.LENGTH_SHORT).show()
        copyToInternal(uri, targetName)
    }

    private fun copyToInternal(uri: Uri, targetName: String) {
        Thread {
            try {
                val temp = File(filesDir, "$targetName.tmp")
                val dest = File(filesDir, targetName)
                contentResolver.openInputStream(uri)?.use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                if (dest.exists()) dest.delete()
                temp.renameTo(dest)

                runOnUiThread {
                    updateStatus()
                    Toast.makeText(this, "Salvo!", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Erro: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun updateStatus() {
        val hasVideo = File(filesDir, VIDEO_FILENAME).exists()
        val hasPhoto = File(filesDir, PHOTO_FILENAME).exists()
        statusText.text = buildString {
            append("Vídeo (bloqueio): ${if (hasVideo) "OK" else "não selecionado"}\n")
            append("Foto (inicial): ${if (hasPhoto) "OK" else "não selecionada"}")
        }
    }
}
