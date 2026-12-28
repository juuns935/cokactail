package cokacremote.host

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

private const val NAME = "CokacRemote.crt"

/**
 * The certificate for other devices, as a file for the app that the user picks to send it with.
 * Android lets in only who was handed the address. There is nothing secret in it.
 */
class CertificateFile : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri) = TYPE

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val bytes = Identity.root?.encoded ?: throw FileNotFoundException()
        val file = File(context!!.cacheDir, NAME).apply { writeBytes(bytes) }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, arguments: Array<String>?, order: String?): MatrixCursor {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) NAME else if (it == OpenableColumns.SIZE) Identity.root?.encoded?.size else null })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, arguments: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, arguments: Array<String>?) = 0

    internal companion object {
        /** The form in which Windows, Apple's devices and Android all take a certificate to install. */
        const val TYPE = "application/x-x509-ca-cert"

        /** Has the user pick an app, or a device close by, to send the certificate with. */
        fun send(context: Context) = context.startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType(TYPE)
                    .putExtra(Intent.EXTRA_STREAM, Uri.parse("content://${context.packageName}.certificate/$NAME"))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                null,
            ),
        )
    }
}
