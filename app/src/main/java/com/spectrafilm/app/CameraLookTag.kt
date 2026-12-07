/*
 * Spektrafilm for Android — the look a RAW was shot with. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * The camera writes the look picked in the viewfinder into the DNG's own ImageDescription,
 * so the photo carries it wherever it is opened from (the camera's thumbnail, the Library,
 * the system gallery). The editor applies it the first time the photo opens without a recipe.
 */
package com.spectrafilm.app

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object CameraLookTag {
    private const val PREFIX = "Spektrafilm look: "

    fun describe(lookId: String): String = PREFIX + lookId

    /** The look id in an ImageDescription, or null when it is not one of ours. */
    fun parse(description: String?): String? =
        description?.trim()?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.takeIf { it.isNotBlank() }

    /** Whether [uri] is a RAW from the Spektrafilm camera (every one is marked, look or not). */
    suspend fun isCameraShot(ctx: Context, uri: Uri?): Boolean = withContext(Dispatchers.IO) {
        if (uri == null) return@withContext false
        runCatching {
            ctx.contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)?.trim()?.startsWith("Spektrafilm") == true
            } ?: false
        }.getOrDefault(false)
    }

    /** The built-in look [uri] was shot with in the Spektrafilm camera, if any. */
    suspend fun read(ctx: Context, uri: Uri?): BuiltInPreset? = withContext(Dispatchers.IO) {
        if (uri == null) return@withContext null
        runCatching {
            val id = ctx.contentResolver.openInputStream(uri)?.use {
                parse(ExifInterface(it).getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION))
            } ?: return@runCatching null
            BuiltInPresets.load(ctx).firstOrNull { it.id == id }
        }.getOrNull()
    }
}
