package com.briqt.moke.terminal.sftp

import java.io.IOException

/** The file or its parent could not be verified as private to this account. */
class UnsafeAttachmentDirectory(val path: String, cause: Throwable? = null) : IOException("Unsafe attachment directory", cause)
