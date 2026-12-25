package cokacremote.viewer

internal fun downloadName(contentDisposition: String?): String = contentDisposition.orEmpty()
