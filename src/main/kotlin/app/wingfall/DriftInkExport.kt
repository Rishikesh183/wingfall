package app.wingfall

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Environment
import android.provider.MediaStore.Images.Media
import android.provider.MediaStore
import androidx.core.graphics.createBitmap
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val PICTURE_SIZE = 2_000

/** Written without a long number, since those are left out when a label is shared with a model. */
private val nameStamp = DateTimeFormatter.ofPattern("d MMM, H'h'mm", Locale.ENGLISH)

internal fun drawingName(time: LocalDateTime) = "Wingfall drawing ${time.format(nameStamp)}.png"

/** The part of a sheet of paper that is drawn on. */
internal fun RectF.inkPage() = RectF(this).apply { inset(width() * 0.08f, height() * 0.08f) }

/** Paper that is a little darker towards one corner. */
internal fun RectF.inkPaper() =
    LinearGradient(left, top, right, bottom, 0xFFFDFEFC.toInt(), 0xFFEEF6F3.toInt(), Shader.TileMode.CLAMP)

/** The drawing alone, painted again in full size. Nothing of the screen is in it. */
internal fun InkDrawing.writePng(output: OutputStream): Boolean {
    val image = createBitmap(PICTURE_SIZE, PICTURE_SIZE)
    val paper = RectF(0f, 0f, PICTURE_SIZE.toFloat(), PICTURE_SIZE.toFloat())
    val canvas = Canvas(image)
    canvas.drawPaint(Paint().apply { shader = paper.inkPaper() })
    val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    val page = paper.inkPage()
    strokes.forEach { InkLine(it, page).paint(canvas, brush, 1f) }
    image.setHasAlpha(false)
    return image.compress(Bitmap.CompressFormat.PNG, 100, output).also { image.recycle() }
}

/** Puts the drawing in the gallery. Other apps get to see it only once it is complete. Not for the main thread. */
internal fun Context.saveDrawing(drawing: InkDrawing): Boolean {
    fun values(vararg entries: Pair<String, String>, pending: Int) = ContentValues().apply {
        entries.forEach { (name, value) -> put(name, value) }
        put(Media.IS_PENDING, pending)
    }
    val gallery = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val details = values(
        Media.DISPLAY_NAME to drawingName(LocalDateTime.now()),
        Media.MIME_TYPE to "image/png",
        Media.RELATIVE_PATH to "${Environment.DIRECTORY_PICTURES}/Wingfall", pending = 1)
    // Storage can be full or gone at any point, and that shows up as all kinds of exceptions.
    val picture = runCatching { contentResolver.insert(gallery, details) }.getOrNull() ?: return false
    val saved = runCatching {
        contentResolver.openOutputStream(picture)?.use(drawing::writePng) == true &&
            contentResolver.update(picture, values(pending = 0), null, null) == 1
    }.getOrDefault(false)
    if (!saved) runCatching { contentResolver.delete(picture, null, null) }
    return saved
}
