package com.ultracam.raw

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException

/**
 * Where all clips go. By itself Android lets an app put only pictures and videos there. For UCRAW files, for the sound of
 * a CinemaDNG clip and for the empty file that keeps its thousands of frames out of the gallery, the user has to approve
 * the folder once.
 */
object ClipFolder {
    const val PATH = "DCIM/UltraCam"
    private const val FILES = "com.android.externalstorage.documents"
    internal val tree: Uri = DocumentsContract.buildTreeDocumentUri(FILES, "primary:$PATH")

    /** Tells Android's folder picker where to open. */
    val place: Uri = DocumentsContract.buildDocumentUri(FILES, "primary:$PATH")

    fun approved(context: Context) = context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }

    /** Creates a file of any kind here, or in the folder of a [clip], which must exist. */
    fun create(context: Context, name: String, clip: String? = null): Uri {
        File(Environment.getExternalStorageDirectory(), PATH).mkdirs() // someone may have deleted it
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:$PATH" + if (clip == null) "" else "/$clip")
        // A more exact type could make Android add another extension.
        return DocumentsContract.createDocument(context.contentResolver, folder, "application/octet-stream", name)
            ?: throw IOException("Can't create $name")
    }

    /** Deletes the folder of a [clip]. Not with File, which Android doesn't let see the files that [create] made. */
    fun delete(context: Context, clip: String) {
        DocumentsContract.deleteDocument(context.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, "primary:$PATH/$clip"))
    }
}
