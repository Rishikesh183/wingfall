package app.wingfall

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast

// X also registers a direct message handler for ACTION_SEND. Only the public
// composer is appropriate for a post draft. Never fall back to another handler.
private fun Context.openComposer(copy: String, photo: Uri? = null) {
    require(validAnswerText(copy) && copy.length <= 280)
    val share = Intent(Intent.ACTION_SEND)
        .setClassName("com.twitter.android", "com.twitter.composer.ComposerActivity")
        .putExtra(Intent.EXTRA_TEXT, copy)
        .setType("text/plain")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (photo != null) {
        require(photo.scheme == "content")
        val mime = requireNotNull(contentResolver.getType(photo))
        require(mime.startsWith("image/"))
        share.type = mime
        share.putExtra(Intent.EXTRA_STREAM, photo)
        share.clipData = ClipData.newUri(contentResolver, "Photo", photo)
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(share)
}

internal fun Context.reviewPost(copy: String, withPhoto: Boolean) {
    if (!withPhoto) return openComposer(copy)
    startActivity(Intent(this, PostPhotoPicker::class.java)
        .putExtra(Intent.EXTRA_TEXT, copy).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

// The user picks a single image. No gallery permission, background scan, or
// model access to either the picker or the selected media.
class PostPhotoPicker : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null) return
        val picker = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES)
            else Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        try {
            startActivityForResult(picker.setType("image/*"), 1)
        } catch (_: RuntimeException) {
            failed()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val photo = data?.data
        try {
            if (requestCode == 1 && resultCode == RESULT_OK && photo != null) {
                openComposer(requireNotNull(intent.getStringExtra(Intent.EXTRA_TEXT)), photo)
            }
        } catch (_: RuntimeException) {
            failed()
        } finally {
            finish()
        }
    }

    private fun failed() = Toast.makeText(this, R.string.post_open_failed, Toast.LENGTH_LONG).show()
}
