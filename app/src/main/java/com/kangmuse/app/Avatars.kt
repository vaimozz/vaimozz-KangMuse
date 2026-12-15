package com.kangmuse.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.view.View
import android.widget.TextView
import com.google.android.material.imageview.ShapeableImageView
import com.kangmuse.app.data.Account
import java.io.File
import java.io.FileOutputStream

/** Optional profile photo per account, stored privately as a small square JPEG. */
object Avatars {
    private const val SIZE = 256
    private val cache = LruCache<String, Bitmap>(24)

    private fun file(context: Context, id: String) = File(context.filesDir, "avatars/$id.jpg")

    fun load(context: Context, id: String): Bitmap? {
        val f = file(context, id)
        if (!f.exists()) return null
        val key = "$id:${f.lastModified()}"
        cache.get(key)?.let { return it }
        return BitmapFactory.decodeFile(f.path)?.also { cache.put(key, it) }
    }

    fun save(context: Context, id: String, uri: Uri): Boolean = try {
        val src: Bitmap = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
                val s = info.size
                val scale = (SIZE * 2f / minOf(s.width, s.height)).coerceAtMost(1f)
                d.setTargetSize((s.width * scale).toInt().coerceAtLeast(1), (s.height * scale).toInt().coerceAtLeast(1))
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
        }
        val side = minOf(src.width, src.height)
        val square = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
        val out = Bitmap.createScaledBitmap(square, SIZE, SIZE, true)
        val f = file(context, id).apply { parentFile?.mkdirs() }
        FileOutputStream(f).use { out.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        true
    } catch (e: Exception) {
        false
    }

    fun delete(context: Context, id: String) {
        file(context, id).delete()
    }

    fun has(context: Context, id: String) = file(context, id).exists()

    /** Binds a view inflated from view_avatar.xml. */
    fun bind(root: View, account: Account) {
        val img = root.findViewById<ShapeableImageView>(R.id.avatar_img)
        val text = root.findViewById<TextView>(R.id.avatar_text)
        val bmp = load(root.context, account.id)
        root.backgroundTintList = ColorStateList.valueOf(Ui.avatarColor(account.id))
        if (bmp != null) {
            img.setImageBitmap(bmp)
            img.visibility = View.VISIBLE
            text.visibility = View.GONE
        } else {
            img.setImageDrawable(null)
            img.visibility = View.GONE
            text.visibility = View.VISIBLE
            text.text = Ui.initials(account.name)
        }
    }
}
