package com.kidslauncher.mdm.ui.minimalist

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.kidslauncher.mdm.R
import kotlin.math.max

/** Presentation-only preferences for the child home. No policy or launcher preference is stored here. */
internal class HomeAppearance(private val context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    var wallpaper: Int
        get() = preferences.getInt(WALLPAPER, 0)
        set(value) = preferences.edit().putInt(WALLPAPER, value).remove(PHOTO_URI).apply()
    var theme: Int
        get() = preferences.getInt(THEME, 0)
        set(value) = preferences.edit().putInt(THEME, value).apply()
    var accent: Int
        get() = preferences.getInt(ACCENT, 0).coerceIn(0, 3)
        set(value) = preferences.edit().putInt(ACCENT, value.coerceIn(0, 3)).apply()
    var columns: Int
        get() = preferences.getInt(COLUMNS, 0)
        set(value) = preferences.edit().putInt(COLUMNS, value.coerceIn(0, 5)).apply()
    var iconSize: Int
        get() = preferences.getInt(ICON_SIZE, 1).coerceIn(0, 2)
        set(value) = preferences.edit().putInt(ICON_SIZE, value.coerceIn(0, 2)).apply()

    fun iconSizePx() = context.resources.getDimensionPixelSize(when (iconSize) {
        0 -> R.dimen.home_product_icon_small
        2 -> R.dimen.home_product_icon_large
        else -> R.dimen.home_product_icon_medium
    })

    fun savePhoto(uri: Uri, focalPoint: Int) = preferences.edit()
        .putString(PHOTO_URI, uri.toString()).putInt(PHOTO_FOCAL_POINT, focalPoint.coerceIn(0, 2)).apply()
    fun clearPhoto() = preferences.edit().remove(PHOTO_URI).remove(PHOTO_FOCAL_POINT).apply()
    fun hasPhoto() = preferences.contains(PHOTO_URI)
    fun photoUri(): Uri? = preferences.getString(PHOTO_URI, null)?.let { runCatching { Uri.parse(it) }.getOrNull() }
    fun photoFocalPoint() = preferences.getInt(PHOTO_FOCAL_POINT, 1).coerceIn(0, 2)

    fun accentColor() = if (theme == 1) when (accent) {
        1 -> 0xff146445.toInt()
        2 -> 0xff69429d.toInt()
        3 -> 0xff99500e.toInt()
        else -> 0xff215ca8.toInt()
    } else when (accent) {
        1 -> 0xff42c88a.toInt()
        2 -> 0xffb388ff.toInt()
        3 -> 0xffffa15c.toInt()
        else -> 0xff78b7ff.toInt()
    }

    /** Applies lightweight chrome only. Photo decoding belongs on an IO dispatcher. */
    fun applyChrome(container: View, dock: LinearLayout, surface: View) {
        container.background = wallpaperDrawable()
        val accent = accentColor()
        val density = context.resources.displayMetrics.density
        (surface.background?.mutate() as? GradientDrawable)?.apply {
            setColor(if (theme == 1) 0xf7fafaff.toInt() else 0xf01c2335.toInt())
            setStroke(density.toInt().coerceAtLeast(1), if (theme == 1) 0x240d1834 else 0x33ffffff)
        }
        for (index in 0 until dock.childCount) (dock.getChildAt(index) as? TextView)?.let { button ->
            button.setTextColor(if (theme == 1) 0xff20283b.toInt() else Color.WHITE)
            button.compoundDrawablesRelative.filterNotNull().forEach { it.mutate().setTint(accent) }
            val mask = GradientDrawable().apply {
                cornerRadius = 23 * density
                setColor(Color.WHITE)
            }
            button.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((accent and 0xffffff) or 0x44000000),
                null, mask,
            )
        }
    }

    /** Must run off-main. Reads only the user-picked document and creates a bounded centre/side crop. */
    fun loadCroppedPhoto(uri: Uri, targetWidth: Int, targetHeight: Int, focalPoint: Int): BitmapDrawable? = runCatching {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // inJustDecodeBounds deliberately makes decodeStream return null. The stream itself and
        // the populated dimensions are what establish that the document is readable.
        val boundsStream = resolver.openInputStream(uri) ?: return@runCatching null
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val target = max(targetWidth, targetHeight).coerceIn(1080, 2560)
        val longestSide = max(bounds.outWidth, bounds.outHeight).toLong()
        var sample = 1
        // Long arithmetic and a finite bound avoid overflow on malformed image dimensions.
        while (sample < (1 shl 20) && longestSide / (sample * 2L) >= target) sample *= 2
        val bitmap = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return@runCatching null
        val ratio = targetWidth.toFloat().coerceAtLeast(1f) / targetHeight.coerceAtLeast(1)
        val requestedWidth: Int
        val requestedHeight: Int
        if (bitmap.width.toFloat() / bitmap.height > ratio) {
            requestedHeight = bitmap.height
            requestedWidth = (requestedHeight * ratio).toInt()
        } else {
            requestedWidth = bitmap.width
            requestedHeight = (requestedWidth / ratio).toInt()
        }
        val cropWidth = requestedWidth.coerceIn(1, bitmap.width)
        val cropHeight = requestedHeight.coerceIn(1, bitmap.height)
        val freeWidth = (bitmap.width - cropWidth).coerceAtLeast(0)
        val left = when (focalPoint.coerceIn(0, 2)) { 0 -> 0; 2 -> freeWidth; else -> freeWidth / 2 }
        val cropped = Bitmap.createBitmap(bitmap, left, (bitmap.height - cropHeight) / 2, cropWidth, cropHeight)
        if (cropped !== bitmap) bitmap.recycle()
        BitmapDrawable(context.resources, cropped).apply { gravity = Gravity.FILL }
    }.getOrNull()

    private fun wallpaperDrawable(): GradientDrawable? = when (wallpaper) {
        1 -> intArrayOf(0xff25475e.toInt(), 0xff142438.toInt())
        2 -> intArrayOf(0xff406551.toInt(), 0xff182e29.toInt())
        3 -> intArrayOf(0xff805478.toInt(), 0xff33233e.toInt())
        else -> null
    }?.let { GradientDrawable(GradientDrawable.Orientation.TL_BR, it) }

    companion object {
        const val PREFERENCES = "home_appearance"
        private const val WALLPAPER = "wallpaper"
        private const val THEME = "theme"
        private const val ACCENT = "accent"
        private const val COLUMNS = "columns"
        private const val ICON_SIZE = "icon_size"
        private const val PHOTO_URI = "photo_uri"
        private const val PHOTO_FOCAL_POINT = "photo_focal_point"
    }
}
